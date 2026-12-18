package io.github.izuloom.korda.mcp.server.internal.modern;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.server.Message;
import io.github.izuloom.korda.mcp.server.PromptDef;
import io.github.izuloom.korda.mcp.server.ResourceDef;
import io.github.izuloom.korda.mcp.server.internal.Dispatch;
import io.github.izuloom.korda.mcp.server.internal.Registry;
import io.github.izuloom.korda.mcp.server.internal.ServerChecks;
import io.github.izuloom.korda.mcp.server.internal.ServerPreflightMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.feature.McpAsyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpAsyncPromptRepository;
import io.modelcontextprotocol.modern.server.feature.McpAsyncResource;
import io.modelcontextprotocol.modern.server.feature.McpAsyncResourceRepository;
import io.modelcontextprotocol.modern.server.feature.McpAsyncTool;
import io.modelcontextprotocol.modern.server.feature.McpAsyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.PromptsFeature;
import io.modelcontextprotocol.modern.server.feature.PromptsPage;
import io.modelcontextprotocol.modern.server.feature.ResourcesFeature;
import io.modelcontextprotocol.modern.server.feature.ResourcesPage;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import reactor.core.publisher.Mono;

/**
 * Modern ({@code 2026-07-28}) MCP SDK server wiring connecting {@link Registry},
 * {@code DirectoryPage}, and {@link Dispatch} to {@link McpServer}, {@link ToolsFeature},
 * {@link ResourcesFeature}, and {@link PromptsFeature} with private zero-TTL responses and
 * sanitized final error projection.
 */
public final class ModernServerAdapter {
    /** Internal transport-context attribute key carrying the host-verified {@link Identity}. */
    public static final String IDENTITY_CONTEXT_KEY = "korda.mcp.identity";

    /** Supported modern protocol revision. */
    public static final String PROTOCOL_VERSION = "2026-07-28";

    /** Prevents instantiation of this static factory class. */
    private ModernServerAdapter() {
        throw new UnsupportedOperationException("ModernServerAdapter cannot be instantiated");
    }

    /**
     * Builds a configured modern SDK {@link McpServer} serving tools, resources, and prompts from
     * {@code registry} with either a fixed stdio {@code fixedIdentity} or per-request HTTP
     * {@link McpTransportContext} identity resolution.
     *
     * @param registry owning copy-on-write catalog
     * @param mapper preflight-wrapped JSON mapper with raw argument span capture
     * @param fixedIdentity fixed identity for stdio, or {@code null} for per-request HTTP context
     * @return configured modern {@link McpServer}
     */
    public static McpServer build(
            Registry registry, ServerPreflightMapper mapper, Identity fixedIdentity) {
        McpAsyncToolRepository toolRepo = new McpAsyncToolRepository() {
            /** Lists one identity-filtered page of tools with private cache scope and zero TTL. */
            @Override
            public Mono<ToolsPage> list(McpRequestContext ctx, String cursor) {
                return Mono.defer(() -> {
                    Identity identity = resolveIdentity(ctx, fixedIdentity);
                    if (identity == null) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                    try {
                        Page<ToolDef> page = registry.directory().listFor(identity, Optional.ofNullable(cursor));
                        List<McpSchema.Tool> sdkTools = new ArrayList<>(page.items().size());
                        for (ToolDef def : page.items()) {
                            sdkTools.add(toSdkTool(def, mapper));
                        }
                        return Mono.just(new ToolsPage(
                                List.copyOf(sdkTools),
                                page.next().orElse(null),
                                0L,
                                McpSchema.CacheScope.PRIVATE));
                    } catch (McpFailure failure) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                });
            }

            /** Finds one visible tool by exact alias and binds its guarded dispatch handler. */
            @Override
            public Mono<McpAsyncTool> find(McpRequestContext ctx, String name) {
                return Mono.defer(() -> {
                    Identity identity = resolveIdentity(ctx, fixedIdentity);
                    if (identity == null || name == null) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                    Registry.ToolEntry entry = registry.snapshot().tools().get(name);
                    if (entry == null) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                    Optional<ToolDef> resolved = registry.directory().resolve(identity, entry.definition().key());
                    if (resolved.isEmpty()) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                    McpSchema.Tool sdkTool = toSdkTool(resolved.get(), mapper);
                    McpAsyncTool asyncTool = McpAsyncTool.of(sdkTool, (callCtx, callReq) -> {
                        String rawArgs = resolveRawArguments(callCtx, callReq, mapper);
                        return Mono.fromCompletionStage(() -> registry.dispatch().invokeTool(identity, name, rawArgs))
                                .flatMap(outcome -> projectToolOutcome(outcome, mapper));
                    });
                    return Mono.just(asyncTool);
                });
            }
        };

        McpAsyncResourceRepository resourceRepo = new McpAsyncResourceRepository() {
            /** Lists one identity-filtered page of resources with private cache scope and zero TTL. */
            @Override
            public Mono<ResourcesPage> list(McpRequestContext ctx, String cursor) {
                return Mono.defer(() -> {
                    Identity identity = resolveIdentity(ctx, fixedIdentity);
                    if (identity == null) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                    try {
                        Page<ResourceDef> page = registry.directory().listResources(identity, Optional.ofNullable(cursor));
                        List<McpSchema.Resource> sdkResources = new ArrayList<>(page.items().size());
                        for (ResourceDef def : page.items()) {
                            sdkResources.add(McpSchema.Resource.builder(def.uri().toString(), def.name())
                                    .mimeType(def.mediaType())
                                    .build());
                        }
                        return Mono.just(new ResourcesPage(
                                List.copyOf(sdkResources),
                                page.next().orElse(null),
                                0L,
                                McpSchema.CacheScope.PRIVATE));
                    } catch (McpFailure failure) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                });
            }

            /** Finds one registered resource and executes an authorized read. */
            @Override
            public Mono<McpAsyncResource> find(McpRequestContext ctx, String uri) {
                return Mono.defer(() -> {
                    Identity identity = resolveIdentity(ctx, fixedIdentity);
                    if (identity == null || uri == null) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                    Registry.ResourceEntry entry = registry.snapshot().resources().get(uri);
                    if (entry == null) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                    return Mono.just(McpAsyncResource.of((readCtx, readReq) ->
                            Mono.fromCompletionStage(() -> registry.dispatch().readResource(identity, readReq.uri()))
                                    .map(text -> McpAsyncResponse.<McpSchema.ReadResourceOutcome>result(
                                            McpSchema.ReadResourceResult.builder(List.of(
                                                    McpSchema.TextResourceContents.builder(readReq.uri(), text)
                                                            .mimeType("text/plain")
                                                            .build()))
                                                    .ttlMs(0L)
                                                    .cacheScope(McpSchema.CacheScope.PRIVATE)
                                                    .build()))
                                    .onErrorMap(err -> McpException.invalidParams("Invalid params"))));
                });
            }
        };

        McpAsyncPromptRepository promptRepo = new McpAsyncPromptRepository() {
            /** Lists one identity-filtered page of prompts with private cache scope and zero TTL. */
            @Override
            public Mono<PromptsPage> list(McpRequestContext ctx, String cursor) {
                return Mono.defer(() -> {
                    Identity identity = resolveIdentity(ctx, fixedIdentity);
                    if (identity == null) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                    try {
                        Page<PromptDef> page = registry.directory().listPrompts(identity, Optional.ofNullable(cursor));
                        List<McpSchema.Prompt> sdkPrompts = new ArrayList<>(page.items().size());
                        for (PromptDef def : page.items()) {
                            sdkPrompts.add(toSdkPrompt(def));
                        }
                        return Mono.just(new PromptsPage(
                                List.copyOf(sdkPrompts),
                                page.next().orElse(null),
                                0L,
                                McpSchema.CacheScope.PRIVATE));
                    } catch (McpFailure failure) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                });
            }

            /** Finds one registered prompt and executes an authorized get with exact arguments. */
            @Override
            public Mono<McpAsyncPrompt> find(McpRequestContext ctx, String name) {
                return Mono.defer(() -> {
                    Identity identity = resolveIdentity(ctx, fixedIdentity);
                    if (identity == null || name == null) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                    Registry.PromptEntry entry = registry.snapshot().prompts().get(name);
                    if (entry == null) {
                        return Mono.error(McpException.invalidParams("Invalid params"));
                    }
                    McpSchema.Prompt sdkPrompt = toSdkPrompt(entry.definition());
                    return Mono.just(McpAsyncPrompt.of(sdkPrompt, (getCtx, getReq) -> {
                        Map<String, String> args = getReq.arguments() != null ? getReq.arguments() : Map.of();
                        return Mono.fromCompletionStage(() -> registry.dispatch().getPrompt(identity, name, args))
                                .map(messages -> McpAsyncResponse.<McpSchema.GetPromptOutcome>result(
                                        toSdkPromptResult(entry.definition().description(), messages)))
                                .onErrorMap(err -> McpException.invalidParams("Invalid params"));
                    }));
                });
            }
        };

        return McpServer.builder()
                .serverInfo(McpSchema.Implementation.builder("korda-mcp-server", "0.1.0").build())
                .supportedVersions(List.of(PROTOCOL_VERSION))
                .jsonMapper(mapper)
                .discoverCache(0L, McpSchema.CacheScope.PRIVATE)
                .feature(ToolsFeature.ofAsync(toolRepo, mapper, mapper.validator(), 0L, McpSchema.CacheScope.PRIVATE))
                .feature(ResourcesFeature.ofAsync(resourceRepo, mapper, 0L, McpSchema.CacheScope.PRIVATE))
                .feature(PromptsFeature.ofAsync(promptRepo, mapper, 0L, McpSchema.CacheScope.PRIVATE))
                .build();
    }

    /** Resolves the authenticated identity from transport context or fixed stdio identity. */
    private static Identity resolveIdentity(McpRequestContext ctx, Identity fixedIdentity) {
        if (fixedIdentity != null) {
            return fixedIdentity;
        }
        McpTransportContext tc = ctx != null ? ctx.transportContext() : null;
        if (tc == null) {
            return null;
        }
        Object val = tc.get(IDENTITY_CONTEXT_KEY);
        return val instanceof Identity id ? id : null;
    }

    /** Retrieves the exact raw UTF-8 argument JSON span captured during ingress preflight. */
    private static String resolveRawArguments(
            McpRequestContext ctx, McpSchema.CallToolRequest req, ServerPreflightMapper mapper) {
        Optional<String> captured = mapper.consumeRawArgumentsSpan(
                ctx != null ? ctx.requestId() : null, req.name());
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

    /** Projects a {@link Dispatch.ToolDispatchOutcome} to a modern SDK response or sanitized error. */
    private static Mono<McpAsyncResponse<McpSchema.CallToolOutcome>> projectToolOutcome(
            Dispatch.ToolDispatchOutcome outcome, ServerPreflightMapper mapper) {
        return switch (outcome.kind()) {
            case PROTOCOL_ERROR -> Mono.error(new McpException(outcome.jsonRpcErrorCode(), outcome.safeCode()));
            case BOUNDED_TOOL_ERROR -> Mono.just(McpAsyncResponse.result(
                    McpSchema.CallToolResult.builder()
                            .content(List.of(McpSchema.TextContent.builder(outcome.safeCode()).build()))
                            .isError(true)
                            .build()));
            case TOOL_RESULT -> {
                try {
                    yield Mono.just(McpAsyncResponse.result(toSdkCallResult(outcome.result(), mapper)));
                } catch (IOException e) {
                    yield Mono.error(new McpException(-32603, "Internal error"));
                }
            }
        };
    }

    /** Converts a Korda {@link ToolDef} into a modern SDK {@link McpSchema.Tool}. */
    private static McpSchema.Tool toSdkTool(ToolDef def, ServerPreflightMapper mapper) {
        McpSchema.Tool.Builder builder = McpSchema.Tool.builder(def.key().name(), mapper, def.inputSchemaJson())
                .description(def.description());
        if (def.outputSchemaJson().isPresent()) {
            builder.outputSchema(mapper, def.outputSchemaJson().get());
        }
        if (def.readOnlyHint()) {
            builder.annotations(McpSchema.ToolAnnotations.builder().readOnlyHint(true).build());
        }
        return builder.build();
    }

    /** Converts a Korda {@link PromptDef} into a modern SDK {@link McpSchema.Prompt}. */
    private static McpSchema.Prompt toSdkPrompt(PromptDef def) {
        List<McpSchema.PromptArgument> args = def.requiredArguments().stream()
                .sorted(ServerChecks::compareUnsignedUtf8)
                .map(arg -> McpSchema.PromptArgument.builder(arg).required(true).build())
                .toList();
        return McpSchema.Prompt.builder(def.name())
                .description(def.description())
                .arguments(args)
                .build();
    }

    /** Converts a list of Korda {@link Message} values into a modern SDK {@link McpSchema.GetPromptResult}. */
    private static McpSchema.GetPromptResult toSdkPromptResult(String description, List<Message> messages) {
        List<McpSchema.PromptMessage> sdkMessages = new ArrayList<>(messages.size());
        for (Message m : messages) {
            McpSchema.Role role = "user".equals(m.role()) ? McpSchema.Role.USER : McpSchema.Role.ASSISTANT;
            sdkMessages.add(McpSchema.PromptMessage.builder(role, McpSchema.TextContent.builder(m.text()).build())
                    .build());
        }
        return McpSchema.GetPromptResult.builder(List.copyOf(sdkMessages))
                .description(description)
                .build();
    }

    /** Converts a validated Korda {@link ToolResult} into a modern SDK {@link McpSchema.CallToolResult}. */
    @SuppressWarnings("unchecked")
    private static McpSchema.CallToolResult toSdkCallResult(ToolResult result, ServerPreflightMapper mapper)
            throws IOException {
        List<McpSchema.Content> content = new ArrayList<>(result.content().size());
        for (Block block : result.content()) {
            Map<String, Object> parsed = mapper.readValue(block.json(), Map.class);
            if ("text".equals(block.type())) {
                content.add(McpSchema.TextContent.builder(String.valueOf(parsed.get("text"))).build());
            } else if ("resource_link".equals(block.type())) {
                McpSchema.ResourceLink.Builder rl = McpSchema.ResourceLink.builder(
                        String.valueOf(parsed.get("name")), String.valueOf(parsed.get("uri")));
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
