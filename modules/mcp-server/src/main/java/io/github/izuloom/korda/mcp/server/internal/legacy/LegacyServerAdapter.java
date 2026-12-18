package io.github.izuloom.korda.mcp.server.internal.legacy;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.server.Message;
import io.github.izuloom.korda.mcp.server.PromptDef;
import io.github.izuloom.korda.mcp.server.ResourceDef;
import io.github.izuloom.korda.mcp.server.internal.Dispatch;
import io.github.izuloom.korda.mcp.server.internal.Registry;
import io.github.izuloom.korda.mcp.server.internal.ServerChecks;
import io.github.izuloom.korda.mcp.server.internal.ServerPreflightMapper;
import io.github.izuloom.korda.mcp.server.internal.modern.ModernServerAdapter;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.McpAsyncServerExchange;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import io.modelcontextprotocol.spec.McpStreamableServerTransportProvider;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import reactor.core.publisher.Mono;

/**
 * Legacy ({@code 2025-11-25}) MCP SDK server wiring connecting {@link Registry} and
 * {@link Dispatch} to {@link McpAsyncServer} with request-local {@code addToolFilter}, handler-level
 * reauthorization, dynamic registration synchronization, and sanitized wire error projection.
 */
@SuppressWarnings("deprecation")
public final class LegacyServerAdapter {
    /** Supported legacy protocol version. */
    public static final String PROTOCOL_VERSION = "2025-11-25";

    /** Prevents instantiation of this static factory class. */
    private LegacyServerAdapter() {
        throw new UnsupportedOperationException("LegacyServerAdapter cannot be instantiated");
    }

    /**
     * Builds a legacy {@link McpAsyncServer} over a single-session {@link McpServerTransportProvider}
     * (stdio) bound to {@code fixedIdentity}.
     *
     * @param provider stdio transport provider
     * @param registry owning copy-on-write catalog
     * @param mapper preflight-wrapped JSON mapper
     * @param fixedIdentity fixed authenticated stdio identity
     * @return configured legacy {@link McpAsyncServer}
     */
    public static McpAsyncServer buildStdio(
            McpServerTransportProvider provider,
            Registry registry,
            ServerPreflightMapper mapper,
            Identity fixedIdentity) {
        return configureAndBuild(McpServer.async(provider), registry, mapper, fixedIdentity, true);
    }

    /**
     * Builds a legacy {@link McpAsyncServer} over a streamable HTTP
     * {@link McpStreamableServerTransportProvider} resolving identity per request from
     * {@link McpTransportContext}.
     *
     * @param provider streamable HTTP transport provider
     * @param registry owning copy-on-write catalog
     * @param mapper preflight-wrapped JSON mapper
     * @return configured legacy {@link McpAsyncServer}
     */
    public static McpAsyncServer buildHttp(
            McpStreamableServerTransportProvider provider,
            Registry registry,
            ServerPreflightMapper mapper) {
        return configureAndBuild(McpServer.async(provider), registry, mapper, null, false);
    }

    /** Configures capabilities, tool filters, handlers, and dynamic change sync on {@code spec}. */
    private static McpAsyncServer configureAndBuild(
            McpServer.AsyncSpecification<?> spec,
            Registry registry,
            ServerPreflightMapper mapper,
            Identity fixedIdentity,
            boolean includeResourcesAndPrompts) {
        Registry.Snapshot snap = registry.snapshot();
        McpSchema.ServerCapabilities.Builder capsBuilder = McpSchema.ServerCapabilities.builder()
                .tools(false);
        if (includeResourcesAndPrompts) {
            capsBuilder.resources(false, false).prompts(false);
        }

        spec.serverInfo("korda-mcp-server", "0.1.0")
                .capabilities(capsBuilder.build())
                .jsonMapper(mapper)
                .jsonSchemaValidator(mapper.validator())
                .validateToolInputs(true)
                .addToolFilter((transportCtx, sdkTool) -> {
                    Identity id = resolveIdentity(transportCtx, fixedIdentity);
                    if (id == null || sdkTool == null || sdkTool.name() == null) {
                        return Mono.just(false);
                    }
                    Registry.ToolEntry entry = registry.snapshot().tools().get(sdkTool.name());
                    if (entry == null) {
                        return Mono.just(false);
                    }
                    try {
                        return Mono.just(registry.directory().resolve(id, entry.definition().key()).isPresent());
                    } catch (RuntimeException e) {
                        return Mono.just(false);
                    }
                });

        List<McpServerFeatures.AsyncToolSpecification> toolSpecs = new ArrayList<>();
        for (Registry.ToolEntry entry : snap.tools().values().stream()
                .sorted((a, b) -> ServerChecks.compareUnsignedUtf8(
                        a.definition().key().name(), b.definition().key().name()))
                .toList()) {
            toolSpecs.add(toToolSpec(entry, registry, mapper, fixedIdentity));
        }
        spec.tools(toolSpecs);

        if (includeResourcesAndPrompts) {
            List<McpServerFeatures.AsyncResourceSpecification> resSpecs = new ArrayList<>();
            for (Registry.ResourceEntry entry : snap.resources().values()) {
                resSpecs.add(toResourceSpec(entry, registry, fixedIdentity));
            }
            spec.resources(resSpecs);

            List<McpServerFeatures.AsyncPromptSpecification> promptSpecs = new ArrayList<>();
            for (Registry.PromptEntry entry : snap.prompts().values()) {
                promptSpecs.add(toPromptSpec(entry, registry, fixedIdentity));
            }
            spec.prompts(promptSpecs);
        }

        McpAsyncServer server = spec.build();
        registry.setChangeListener(new Registry.ChangeListener() {
            /** Synchronizes newly added tool into the running legacy SDK server. */
            @Override
            public void onToolAdded(Registry.ToolEntry entry) {
                server.addTool(toToolSpec(entry, registry, mapper, fixedIdentity)).subscribe();
            }

            /** Synchronizes removed tool from the running legacy SDK server. */
            @Override
            public void onToolRemoved(Registry.ToolEntry entry) {
                server.removeTool(entry.definition().key().name()).subscribe();
            }

            /** Synchronizes newly added resource into a partition-isolated legacy stdio server. */
            @Override
            public void onResourceAdded(Registry.ResourceEntry entry) {
                if (includeResourcesAndPrompts) {
                    server.addResource(toResourceSpec(entry, registry, fixedIdentity)).subscribe();
                }
            }

            /** Synchronizes removed resource from a partition-isolated legacy stdio server. */
            @Override
            public void onResourceRemoved(Registry.ResourceEntry entry) {
                if (includeResourcesAndPrompts) {
                    server.removeResource(entry.definition().uri().toString()).subscribe();
                }
            }

            /** Synchronizes newly added prompt into a partition-isolated legacy stdio server. */
            @Override
            public void onPromptAdded(Registry.PromptEntry entry) {
                if (includeResourcesAndPrompts) {
                    server.addPrompt(toPromptSpec(entry, registry, fixedIdentity)).subscribe();
                }
            }

            /** Synchronizes removed prompt from a partition-isolated legacy stdio server. */
            @Override
            public void onPromptRemoved(Registry.PromptEntry entry) {
                if (includeResourcesAndPrompts) {
                    server.removePrompt(entry.definition().name()).subscribe();
                }
            }
        });
        return server;
    }

    /** Builds a guarded legacy SDK tool specification invoking {@link Dispatch#invokeTool}. */
    private static McpServerFeatures.AsyncToolSpecification toToolSpec(
            Registry.ToolEntry entry,
            Registry registry,
            ServerPreflightMapper mapper,
            Identity fixedIdentity) {
        ToolDef def = entry.definition();
        McpSchema.Tool.Builder builder = McpSchema.Tool.builder(def.key().name(), mapper, def.inputSchemaJson())
                .description(def.description());
        if (def.outputSchemaJson().isPresent()) {
            builder.outputSchema(mapper, def.outputSchemaJson().get());
        }
        if (def.readOnlyHint()) {
            builder.annotations(McpSchema.ToolAnnotations.builder().readOnlyHint(true).build());
        }
        McpSchema.Tool sdkTool = builder.build();
        return new McpServerFeatures.AsyncToolSpecification(sdkTool, (exchange, callReq) -> {
            Identity id = resolveIdentity(exchange != null ? exchange.transportContext() : null, fixedIdentity);
            if (id == null) {
                return Mono.error(McpError.builder(-32602).message("Invalid params").build());
            }
            String rawArgs = resolveRawArguments(callReq, mapper);
            return Mono.fromCompletionStage(() -> registry.dispatch().invokeTool(id, def.key().name(), rawArgs))
                    .flatMap(outcome -> projectToolOutcome(outcome, mapper));
        });
    }

    /** Builds a guarded legacy SDK resource specification invoking {@link Dispatch#readResource}. */
    private static McpServerFeatures.AsyncResourceSpecification toResourceSpec(
            Registry.ResourceEntry entry, Registry registry, Identity fixedIdentity) {
        ResourceDef def = entry.definition();
        McpSchema.Resource sdkRes = McpSchema.Resource.builder(def.uri().toString(), def.name())
                .mimeType(def.mediaType())
                .build();
        return new McpServerFeatures.AsyncResourceSpecification(sdkRes, (exchange, readReq) -> {
            Identity id = resolveIdentity(exchange != null ? exchange.transportContext() : null, fixedIdentity);
            if (id == null) {
                return Mono.error(McpError.builder(-32602).message("Invalid params").build());
            }
            return Mono.fromCompletionStage(() -> registry.dispatch().readResource(id, readReq.uri()))
                    .map(text -> new McpSchema.ReadResourceResult(List.of(
                            new McpSchema.TextResourceContents(readReq.uri(), "text/plain", text))))
                    .onErrorMap(err -> McpError.builder(-32602).message("Invalid params").build());
        });
    }

    /** Builds a guarded legacy SDK prompt specification invoking {@link Dispatch#getPrompt}. */
    private static McpServerFeatures.AsyncPromptSpecification toPromptSpec(
            Registry.PromptEntry entry, Registry registry, Identity fixedIdentity) {
        PromptDef def = entry.definition();
        List<McpSchema.PromptArgument> args = def.requiredArguments().stream()
                .sorted(ServerChecks::compareUnsignedUtf8)
                .map(arg -> new McpSchema.PromptArgument(arg, "", true))
                .toList();
        McpSchema.Prompt sdkPrompt = new McpSchema.Prompt(def.name(), def.description(), args);
        return new McpServerFeatures.AsyncPromptSpecification(sdkPrompt, (exchange, getReq) -> {
            Identity id = resolveIdentity(exchange != null ? exchange.transportContext() : null, fixedIdentity);
            if (id == null) {
                return Mono.error(McpError.builder(-32602).message("Invalid params").build());
            }
            Map<String, String> stringArgs = new LinkedHashMap<>();
            if (getReq.arguments() != null) {
                for (Map.Entry<String, Object> e : getReq.arguments().entrySet()) {
                    if (e.getKey() == null || !(e.getValue() instanceof String s)) {
                        return Mono.error(McpError.builder(-32602).message("Invalid params").build());
                    }
                    stringArgs.put(e.getKey(), s);
                }
            }
            return Mono.fromCompletionStage(() -> registry.dispatch().getPrompt(id, def.name(), stringArgs))
                    .map(messages -> toSdkPromptResult(def.description(), messages))
                    .onErrorMap(err -> McpError.builder(-32602).message("Invalid params").build());
        });
    }

    /** Resolves caller identity from transport context or fixed stdio identity. */
    private static Identity resolveIdentity(McpTransportContext ctx, Identity fixedIdentity) {
        if (fixedIdentity != null) {
            return fixedIdentity;
        }
        if (ctx == null) {
            return null;
        }
        Object val = ctx.get(ModernServerAdapter.IDENTITY_CONTEXT_KEY);
        return val instanceof Identity id ? id : null;
    }

    /** Retrieves the exact raw UTF-8 argument span captured during ingress preflight. */
    private static String resolveRawArguments(
            McpSchema.CallToolRequest req, ServerPreflightMapper mapper) {
        Optional<String> captured = mapper.consumeRawArgumentsSpan(null, req.name());
        if (captured.isPresent()) {
            return captured.get();
        }
        if (req.arguments() == null || req.arguments().isEmpty()) {
            return "{}";
        }
        try {
            return mapper.writeValueAsString(req.arguments());
        } catch (IOException e) {
            return "{}";
        }
    }

    /** Projects a {@link Dispatch.ToolDispatchOutcome} to a legacy SDK CallToolResult or sanitized McpError. */
    private static Mono<McpSchema.CallToolResult> projectToolOutcome(
            Dispatch.ToolDispatchOutcome outcome, ServerPreflightMapper mapper) {
        return switch (outcome.kind()) {
            case PROTOCOL_ERROR -> Mono.error(McpError.builder(outcome.jsonRpcErrorCode())
                    .message(outcome.safeCode())
                    .build());
            case BOUNDED_TOOL_ERROR -> Mono.just(McpSchema.CallToolResult.builder()
                    .addTextContent(outcome.safeCode())
                    .isError(true)
                    .build());
            case TOOL_RESULT -> {
                try {
                    yield Mono.just(toSdkCallResult(outcome.result(), mapper));
                } catch (IOException e) {
                    yield Mono.error(McpError.builder(-32603).message("Internal error").build());
                }
            }
        };
    }

    /** Converts Korda prompt messages into legacy SDK {@link McpSchema.GetPromptResult}. */
    private static McpSchema.GetPromptResult toSdkPromptResult(String description, List<Message> messages) {
        List<McpSchema.PromptMessage> sdkMessages = new ArrayList<>(messages.size());
        for (Message m : messages) {
            McpSchema.Role role = "user".equals(m.role()) ? McpSchema.Role.USER : McpSchema.Role.ASSISTANT;
            sdkMessages.add(new McpSchema.PromptMessage(role, new McpSchema.TextContent(m.text())));
        }
        return new McpSchema.GetPromptResult(description, List.copyOf(sdkMessages));
    }

    /** Converts a validated Korda {@link ToolResult} into a legacy SDK {@link McpSchema.CallToolResult}. */
    @SuppressWarnings("unchecked")
    private static McpSchema.CallToolResult toSdkCallResult(ToolResult result, ServerPreflightMapper mapper)
            throws IOException {
        List<McpSchema.Content> content = new ArrayList<>(result.content().size());
        for (Block block : result.content()) {
            Map<String, Object> parsed = mapper.readValue(block.json(), Map.class);
            if ("text".equals(block.type())) {
                content.add(new McpSchema.TextContent(String.valueOf(parsed.get("text"))));
            } else if ("resource_link".equals(block.type())) {
                McpSchema.ResourceLink.Builder rl = McpSchema.ResourceLink.builder()
                        .name(String.valueOf(parsed.get("name")))
                        .uri(String.valueOf(parsed.get("uri")));
                if (parsed.get("mimeType") != null) {
                    rl.mimeType(String.valueOf(parsed.get("mimeType")));
                }
                content.add(rl.build());
            }
        }
        McpSchema.CallToolResult.Builder builder = McpSchema.CallToolResult.builder()
                .content(List.copyOf(content))
                .isError(result.outcome() == Outcome.TOOL_ERROR);
        if (result.structuredJson().isPresent()) {
            builder.structuredContent(mapper.readValue(result.structuredJson().get(), Map.class));
        }
        return builder.build();
    }
}
