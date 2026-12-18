package io.github.izuloom.korda.mcp.client.internal.legacy;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.client.Capabilities;
import io.github.izuloom.korda.mcp.client.CredentialSource;
import io.github.izuloom.korda.mcp.client.HttpTarget;
import io.github.izuloom.korda.mcp.client.ServerSpec;
import io.github.izuloom.korda.mcp.client.internal.ChildLease;
import io.github.izuloom.korda.mcp.client.internal.ClientChecks;
import io.github.izuloom.korda.mcp.client.internal.ClientTransportAdapter;
import io.github.izuloom.korda.mcp.client.internal.Deadline;
import io.github.izuloom.korda.mcp.client.internal.PreflightMapper;
import io.github.izuloom.korda.mcp.client.internal.SingleCall;
import io.github.izuloom.korda.mcp.client.internal.StrictBody;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.customizer.McpAsyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.client.transport.customizer.McpHttpClientTransportAuthorizationErrorHandler;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

/**
 * Legacy ({@code 2025-11-25}) MCP SDK client adapter built on {@link McpAsyncClient},
 * {@link HttpClientStreamableHttpTransport}, and {@link SupervisedLegacyStdioTransport}.
 *
 * <p>Enforces exact {@code 2025-11-25} version negotiation, disables SDK call-tool schema caching,
 * routes typed 128-bit hex progress tokens strictly to matching calls, and sends
 * {@code notifications/cancelled} only when the original typed wire ID is known (reporting
 * {@link CancelStatus#UNSUPPORTED} otherwise).
 */
@SuppressWarnings("deprecation")
public final class LegacyClientAdapter implements ClientTransportAdapter {
    /** Supported legacy protocol version. */
    public static final String PROTOCOL_VERSION = "2025-11-25";

    private final ServerSpec spec;
    private final PreflightMapper mapper;
    private final McpAsyncClient client;
    private final SupervisedLegacyStdioTransport stdioTransport;
    private final Executor executor;
    private final Map<String, SingleCall> progressWaiters;
    private final Set<Disposable> activeSubscriptions = ConcurrentHashMap.newKeySet();

    /** Creates an adapter wrapping a legacy {@link McpAsyncClient} and optional supervised stdio transport. */
    private LegacyClientAdapter(
            ServerSpec spec,
            PreflightMapper mapper,
            McpAsyncClient client,
            SupervisedLegacyStdioTransport stdioTransport,
            Map<String, SingleCall> progressWaiters,
            Executor executor) {
        this.spec = spec;
        this.mapper = mapper;
        this.client = client;
        this.stdioTransport = stdioTransport;
        this.progressWaiters = progressWaiters;
        this.executor = executor;
    }

    /**
     * Builds a legacy stdio adapter over a pre-supervised {@link ChildLease}.
     *
     * @param spec peer specification
     * @param childLease supervised child stream lease
     * @param mapper preflight-wrapped JSON mapper
     * @param clock UTC clock
     * @param executor host executor
     * @param setupDeadline monotonic setup deadline
     * @param traceId trace identifier
     * @return legacy stdio adapter
     */
    public static LegacyClientAdapter forChild(
            ServerSpec spec,
            ChildLease childLease,
            PreflightMapper mapper,
            Clock clock,
            Executor executor,
            Deadline setupDeadline,
            String traceId) {
        SupervisedLegacyStdioTransport transport = new SupervisedLegacyStdioTransport(
                childLease.stdout(), childLease.stdin(), mapper, executor);
        return buildAdapter(spec, transport, transport, mapper, executor, setupDeadline);
    }

    /**
     * Builds a legacy streamable HTTPS adapter with strict body guards, explicit version pinning
     * to {@code 2025-11-25}, disabled stream resumption, and request-scoped credentials.
     *
     * @param spec peer specification
     * @param target approved HTTPS endpoint target
     * @param credentials host bearer credential source
     * @param initialToken pre-validated token for the initial initialize request (consumed once)
     * @param mapper preflight-wrapped JSON mapper
     * @param clock UTC clock
     * @param executor host executor
     * @param setupDeadline monotonic setup deadline
     * @param traceId trace identifier
     * @return legacy HTTPS adapter
     */
    public static LegacyClientAdapter forHttp(
            ServerSpec spec,
            HttpTarget target,
            CredentialSource credentials,
            String initialToken,
            PreflightMapper mapper,
            Clock clock,
            Executor executor,
            Deadline setupDeadline,
            String traceId) {
        AtomicReference<String> oneShotToken = new AtomicReference<>(initialToken);
        McpAsyncHttpClientRequestCustomizer customizer = (builder, method, endpoint, body, ctx) -> {
            String preset = oneShotToken.getAndSet(null);
            if (preset != null) {
                if (!spec.identity().expiresAt().isAfter(clock.instant())) {
                    return Mono.error(new McpFailure("AUTH", traceId));
                }
                builder.header("Authorization", "Bearer " + preset);
                return Mono.just(builder);
            }
            if (!spec.identity().expiresAt().isAfter(clock.instant())) {
                return Mono.error(new McpFailure("AUTH", traceId));
            }
            return Mono.fromCompletionStage(() -> credentials.bearer(
                            spec.identity(), target.endpoint(), target.credentialRef()))
                    .flatMap(token -> {
                        try {
                            String validated = ClientChecks.requireBearerToken(token, traceId);
                            if (!spec.identity().expiresAt().isAfter(clock.instant())) {
                                return Mono.error(new McpFailure("AUTH", traceId));
                            }
                            builder.header("Authorization", "Bearer " + validated);
                            return Mono.just(builder);
                        } catch (McpFailure failure) {
                            return Mono.error(failure);
                        }
                    });
        };
        McpHttpClientTransportAuthorizationErrorHandler noRetryAuth =
                (req, resp, ctx) -> Mono.just(false);
        Duration connectBudget = setupDeadline.remaining();
        if (connectBudget.isZero()) {
            connectBudget = Duration.ofMillis(1);
        }
        URI uri = target.endpoint();
        String baseUri = uri.getScheme() + "://" + uri.getRawAuthority();
        String endpointPath = uri.getRawPath()
                + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");
        HttpClient.Builder guardedBuilder = StrictBody.delegatingClientBuilder(
                HttpClient.newBuilder().executor(executor), ClientChecks.MAX_FRAME_BYTES, traceId);
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport.builder(baseUri)
                .endpoint(endpointPath)
                .clientBuilder(guardedBuilder)
                .connectTimeout(connectBudget)
                .jsonMapper(mapper)
                .supportedProtocolVersions(List.of(PROTOCOL_VERSION))
                .resumableStreams(false)
                .openConnectionOnStartup(false)
                .asyncHttpRequestCustomizer(customizer)
                .authorizationErrorHandler(noRetryAuth)
                .maxResponseSize(ClientChecks.MAX_FRAME_BYTES)
                .build();
        return buildAdapter(spec, transport, null, mapper, executor, setupDeadline);
    }

    /**
     * Wraps a caller-supplied legacy {@link McpClientTransport} (used in unit tests for transport
     * doubles and fault injection).
     *
     * @param spec peer specification
     * @param transport legacy transport implementation
     * @param mapper preflight-wrapped JSON mapper
     * @param executor host executor
     * @param setupDeadline monotonic setup deadline
     * @return legacy adapter bound to {@code transport}
     */
    public static LegacyClientAdapter forTransport(
            ServerSpec spec,
            McpClientTransport transport,
            PreflightMapper mapper,
            Executor executor,
            Deadline setupDeadline) {
        SupervisedLegacyStdioTransport stdio =
                transport instanceof SupervisedLegacyStdioTransport s ? s : null;
        return buildAdapter(spec, transport, stdio, mapper, executor, setupDeadline);
    }

    /** Configures the legacy {@link McpAsyncClient} with strict progress routing and no schema cache. */
    private static LegacyClientAdapter buildAdapter(
            ServerSpec spec,
            McpClientTransport transport,
            SupervisedLegacyStdioTransport stdio,
            PreflightMapper mapper,
            Executor executor,
            Deadline setupDeadline) {
        Map<String, SingleCall> waiters = new ConcurrentHashMap<>();
        Duration initBudget = setupDeadline.remaining();
        if (initBudget.isZero()) {
            initBudget = Duration.ofMillis(1);
        }
        McpAsyncClient asyncClient = buildWiredClient(transport, spec, initBudget, waiters);
        return new LegacyClientAdapter(spec, mapper, asyncClient, stdio, waiters, executor);
    }

    /** Builds the wired legacy {@link McpAsyncClient} routing progress strictly by exact string token. */
    private static McpAsyncClient buildWiredClient(
            McpClientTransport transport,
            ServerSpec spec,
            Duration initBudget,
            Map<String, SingleCall> waiters) {
        return McpClient.async(transport)
                .clientInfo(new McpSchema.Implementation("korda-mcp-client", "0.1.0"))
                .capabilities(McpSchema.ClientCapabilities.builder().build())
                .initializationTimeout(initBudget)
                .requestTimeout(spec.timeout())
                .enableCallToolSchemaCaching(false)
                .progressConsumer(notification -> {
                    if (notification != null && notification.progressToken() instanceof String tokenStr) {
                        SingleCall call = waiters.get(tokenStr);
                        if (call != null && notification.progress() != null) {
                            call.offerProgress(
                                    notification.progress(),
                                    Optional.ofNullable(notification.total()),
                                    Optional.ofNullable(notification.message()));
                        }
                    }
                    return Mono.empty();
                })
                .build();
    }

    /** Executes legacy {@code initialize()} and verifies exact {@code 2025-11-25} protocol revision. */
    @Override
    public CompletionStage<Capabilities> handshake(Deadline deadline, String traceId) {
        CompletableFuture<Capabilities> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        Disposable sub = client.initialize()
                .timeout(rem)
                .subscribe(
                        init -> {
                            try {
                                if (init == null || !PROTOCOL_VERSION.equals(init.protocolVersion())) {
                                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                                    return;
                                }
                                Set<String> methods = extractCapabilities(init.capabilities());
                                out.complete(new Capabilities(Profile.LEGACY_20251125, methods));
                            } catch (McpFailure failure) {
                                out.completeExceptionally(failure);
                            } catch (Throwable t) {
                                out.completeExceptionally(ClientChecks.classifyFailure(t, "PROTOCOL", traceId));
                            }
                        },
                        err -> out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId)));
        trackSubscription(sub, out);
        return out;
    }

    /** Fetches one page of legacy tools and projects each entry with exact raw schema spans. */
    @Override
    public CompletionStage<RawPage<ToolDef>> listToolsPage(
            Optional<String> upstreamCursor, Deadline deadline, String traceId) {
        CompletableFuture<RawPage<ToolDef>> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        mapper.clearToolSpans();
        Mono<McpSchema.ListToolsResult> mono = upstreamCursor.isPresent()
                ? client.listTools(upstreamCursor.get())
                : client.listTools();
        Disposable sub = mono.timeout(rem).subscribe(
                res -> {
                    try {
                        List<ToolDef> defs = new ArrayList<>();
                        List<McpSchema.Tool> tools = res.tools() != null ? res.tools() : List.of();
                        for (McpSchema.Tool tool : tools) {
                            defs.add(convertTool(tool, traceId));
                        }
                        Optional<String> next = res.nextCursor() != null && !res.nextCursor().isEmpty()
                                ? Optional.of(res.nextCursor())
                                : Optional.empty();
                        out.complete(new RawPage<>(List.copyOf(defs), next));
                    } catch (McpFailure failure) {
                        out.completeExceptionally(failure);
                    } catch (Throwable t) {
                        out.completeExceptionally(ClientChecks.classifyFailure(t, "PROTOCOL", traceId));
                    }
                },
                err -> out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId)));
        trackSubscription(sub, out);
        return out;
    }

    /** Fetches one page of legacy resources. */
    @Override
    public CompletionStage<RawPage<RemoteResource>> listResourcesPage(
            Optional<String> upstreamCursor, Deadline deadline, String traceId) {
        CompletableFuture<RawPage<RemoteResource>> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        Mono<McpSchema.ListResourcesResult> mono = upstreamCursor.isPresent()
                ? client.listResources(upstreamCursor.get())
                : client.listResources();
        Disposable sub = mono.timeout(rem).subscribe(
                res -> {
                    try {
                        List<RemoteResource> items = new ArrayList<>();
                        List<McpSchema.Resource> rawList = res.resources() != null ? res.resources() : List.of();
                        for (McpSchema.Resource r : rawList) {
                            if (r == null || r.uri() == null) {
                                throw new McpFailure("PROTOCOL", traceId);
                            }
                            URI uri = ClientChecks.requireSafeResourceUri(URI.create(r.uri()));
                            String name = r.name() != null ? r.name() : "";
                            String mime = r.mimeType() != null ? r.mimeType() : "";
                            items.add(new RemoteResource(uri, name, mime));
                        }
                        Optional<String> next = res.nextCursor() != null && !res.nextCursor().isEmpty()
                                ? Optional.of(res.nextCursor())
                                : Optional.empty();
                        out.complete(new RawPage<>(List.copyOf(items), next));
                    } catch (McpFailure failure) {
                        out.completeExceptionally(failure);
                    } catch (Throwable t) {
                        out.completeExceptionally(ClientChecks.classifyFailure(t, "PROTOCOL", traceId));
                    }
                },
                err -> out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId)));
        trackSubscription(sub, out);
        return out;
    }

    /** Reads one legacy resource and returns validated text blocks. */
    @Override
    public CompletionStage<List<Block>> readResource(URI uri, Deadline deadline, String traceId) {
        CompletableFuture<List<Block>> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        Disposable sub = client.readResource(new McpSchema.ReadResourceRequest(uri.toString()))
                .timeout(rem)
                .subscribe(
                        res -> {
                            try {
                                List<Block> blocks = new ArrayList<>();
                                List<McpSchema.ResourceContents> contents =
                                        res.contents() != null ? res.contents() : List.of();
                                for (McpSchema.ResourceContents rc : contents) {
                                    if (!(rc instanceof McpSchema.TextResourceContents trc)) {
                                        throw new McpFailure("PROTOCOL", traceId);
                                    }
                                    if (trc.mimeType() != null && !"text/plain".equals(trc.mimeType())) {
                                        throw new McpFailure("PROTOCOL", traceId);
                                    }
                                    if (trc.text() == null) {
                                        throw new McpFailure("PROTOCOL", traceId);
                                    }
                                    blocks.add(ClientChecks.textBlock(trc.text()));
                                }
                                out.complete(List.copyOf(blocks));
                            } catch (McpFailure failure) {
                                out.completeExceptionally(failure);
                            } catch (Throwable t) {
                                out.completeExceptionally(ClientChecks.classifyFailure(t, "PROTOCOL", traceId));
                            }
                        },
                        err -> out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId)));
        trackSubscription(sub, out);
        return out;
    }

    /** Fetches one page of legacy prompts. */
    @Override
    public CompletionStage<RawPage<RemotePrompt>> listPromptsPage(
            Optional<String> upstreamCursor, Deadline deadline, String traceId) {
        CompletableFuture<RawPage<RemotePrompt>> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        Mono<McpSchema.ListPromptsResult> mono = upstreamCursor.isPresent()
                ? client.listPrompts(upstreamCursor.get())
                : client.listPrompts();
        Disposable sub = mono.timeout(rem).subscribe(
                res -> {
                    try {
                        List<RemotePrompt> items = new ArrayList<>();
                        List<McpSchema.Prompt> rawList = res.prompts() != null ? res.prompts() : List.of();
                        for (McpSchema.Prompt p : rawList) {
                            if (p == null || p.name() == null) {
                                throw new McpFailure("PROTOCOL", traceId);
                            }
                            ClientChecks.requireMcpName(p.name(), "promptName");
                            String desc = p.description() != null ? p.description() : "";
                            Set<String> reqArgs = new HashSet<>();
                            if (p.arguments() != null) {
                                for (McpSchema.PromptArgument arg : p.arguments()) {
                                    if (arg == null || arg.name() == null) {
                                        throw new McpFailure("PROTOCOL", traceId);
                                    }
                                    ClientChecks.requireMcpName(arg.name(), "argumentName");
                                    reqArgs.add(arg.name());
                                }
                            }
                            items.add(new RemotePrompt(p.name(), desc, Set.copyOf(reqArgs)));
                        }
                        Optional<String> next = res.nextCursor() != null && !res.nextCursor().isEmpty()
                                ? Optional.of(res.nextCursor())
                                : Optional.empty();
                        out.complete(new RawPage<>(List.copyOf(items), next));
                    } catch (McpFailure failure) {
                        out.completeExceptionally(failure);
                    } catch (Throwable t) {
                        out.completeExceptionally(ClientChecks.classifyFailure(t, "PROTOCOL", traceId));
                    }
                },
                err -> out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId)));
        trackSubscription(sub, out);
        return out;
    }

    /** Retrieves one legacy prompt using a copied {@code Map<String, Object>} argument map. */
    @Override
    public CompletionStage<List<Block>> getPrompt(
            String name, Map<String, String> arguments, Deadline deadline, String traceId) {
        CompletableFuture<List<Block>> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        Map<String, Object> argCopy = new HashMap<>(arguments);
        Disposable sub = client.getPrompt(new McpSchema.GetPromptRequest(name, argCopy))
                .timeout(rem)
                .subscribe(
                        res -> {
                            try {
                                List<Block> blocks = new ArrayList<>();
                                List<McpSchema.PromptMessage> messages =
                                        res.messages() != null ? res.messages() : List.of();
                                for (McpSchema.PromptMessage msg : messages) {
                                    if (msg == null || msg.role() == null
                                            || !(msg.content() instanceof McpSchema.TextContent tc)) {
                                        throw new McpFailure("PROTOCOL", traceId);
                                    }
                                    String role = switch (msg.role()) {
                                        case USER -> "user";
                                        case ASSISTANT -> "assistant";
                                    };
                                    blocks.add(ClientChecks.promptMessageBlock(role, tc.text()));
                                }
                                out.complete(List.copyOf(blocks));
                            } catch (McpFailure failure) {
                                out.completeExceptionally(failure);
                            } catch (Throwable t) {
                                out.completeExceptionally(ClientChecks.classifyFailure(t, "PROTOCOL", traceId));
                            }
                        },
                        err -> out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId)));
        trackSubscription(sub, out);
        return out;
    }

    /**
     * Executes one legacy tool call with a fresh 128-bit hex {@code progressToken} and sends
     * {@code notifications/cancelled} on cancel only when the original typed wire ID is known.
     */
    @Override
    public CompletionStage<ToolResult> callTool(
            ToolDef definition, ToolRequest request, SingleCall call, Deadline deadline, String traceId) {
        CompletableFuture<ToolResult> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.complete(new ToolResult(Outcome.UNKNOWN, List.of(), Optional.empty(), Optional.empty()));
            return out;
        }
        Map<String, Object> argMap;
        try {
            argMap = PreflightMapper.parseArgumentsForSdk(request.argumentsJson(), traceId);
        } catch (McpFailure failure) {
            out.complete(new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty()));
            return out;
        }

        String progressToken = ClientChecks.randomHex128();
        progressWaiters.put(progressToken, call);
        AtomicReference<Disposable> subRef = new AtomicReference<>();

        call.setCanceller(() -> {
            if (stdioTransport != null) {
                Object wireId = stdioTransport.lookupWireIdForProgressToken(progressToken);
                if (wireId != null) {
                    CompletableFuture<CancelStatus> cf = new CompletableFuture<>();
                    stdioTransport.sendCancelledNotification(wireId).subscribe(
                            ignored -> cf.complete(CancelStatus.REQUESTED),
                            err -> cf.complete(CancelStatus.UNKNOWN),
                            () -> cf.complete(CancelStatus.REQUESTED));
                    return cf;
                }
            }
            return CompletableFuture.completedFuture(CancelStatus.UNSUPPORTED);
        });

        McpSchema.CallToolRequest sdkReq = McpSchema.CallToolRequest.builder()
                .name(definition.key().name())
                .arguments(argMap)
                .progressToken(progressToken)
                .build();

        Disposable sub = client.callTool(sdkReq)
                .timeout(rem)
                .subscribe(
                        callRes -> {
                            cleanupProgress(progressToken);
                            try {
                                out.complete(convertCallResult(callRes, traceId));
                            } catch (Throwable t) {
                                out.complete(new ToolResult(
                                        Outcome.UNKNOWN, List.of(), Optional.empty(), Optional.empty()));
                            }
                        },
                        err -> {
                            cleanupProgress(progressToken);
                            out.complete(new ToolResult(
                                    Outcome.UNKNOWN, List.of(), Optional.empty(), Optional.empty()));
                        });
        subRef.set(sub);
        out.whenComplete((r, e) -> cleanupProgress(progressToken));
        trackSubscription(sub, out);
        return out;
    }

    /** Closes active subscriptions and the legacy SDK client gracefully. */
    @Override
    public CompletionStage<Void> closeGracefully(Instant deadline) {
        CompletableFuture<Void> out = new CompletableFuture<>();
        executor.execute(() -> {
            for (Disposable d : new ArrayList<>(activeSubscriptions)) {
                try {
                    d.dispose();
                } catch (Throwable ignored) {
                    // Best-effort disposal.
                }
            }
            activeSubscriptions.clear();
            progressWaiters.clear();
            client.closeGracefully()
                    .timeout(Duration.ofSeconds(3))
                    .subscribe(
                            ignored -> out.complete(null),
                            err -> out.complete(null),
                            () -> out.complete(null));
        });
        return out;
    }

    /** Removes tracked progress waiter and wire ID mapping for {@code progressToken}. */
    private void cleanupProgress(String progressToken) {
        progressWaiters.remove(progressToken);
        if (stdioTransport != null) {
            stdioTransport.clearProgressTokenMapping(progressToken);
        }
    }

    /** Converts a legacy SDK {@link McpSchema.Tool} into a validated Korda {@link ToolDef}. */
    private ToolDef convertTool(McpSchema.Tool tool, String traceId) {
        if (tool == null || tool.name() == null) {
            throw new McpFailure("PROTOCOL", traceId);
        }
        ClientChecks.requireMcpName(tool.name(), "toolName");
        Optional<PreflightMapper.RawToolSpans> spans = mapper.rawToolSpans(tool.name());
        String inputSchemaJson;
        Optional<String> outputSchemaJson;
        try {
            if (spans.isPresent()) {
                inputSchemaJson = spans.get().inputSchemaRaw();
                outputSchemaJson = spans.get().outputSchemaRaw();
            } else {
                if (tool.inputSchema() == null) {
                    throw new McpFailure("BAD_SCHEMA", traceId);
                }
                inputSchemaJson = mapper.writeValueAsString(tool.inputSchema());
                outputSchemaJson = tool.outputSchema() != null
                        ? Optional.of(mapper.writeValueAsString(tool.outputSchema()))
                        : Optional.empty();
            }
        } catch (McpFailure f) {
            throw f;
        } catch (Exception e) {
            throw new McpFailure("BAD_SCHEMA", traceId);
        }
        String version = ClientChecks.schemaVersionDigest(inputSchemaJson, outputSchemaJson);
        String description = tool.description() != null ? tool.description() : "";
        boolean readOnlyHint = tool.annotations() != null && Boolean.TRUE.equals(tool.annotations().readOnlyHint());
        ToolDef def = new ToolDef(
                new ToolKey(spec.origin(), tool.name(), version),
                description,
                inputSchemaJson,
                outputSchemaJson,
                readOnlyHint);
        McpValidation.definition(def);
        return def;
    }

    /** Converts a legacy SDK {@link McpSchema.CallToolResult} into a Korda {@link ToolResult}. */
    private ToolResult convertCallResult(McpSchema.CallToolResult callRes, String traceId) {
        boolean isError = Boolean.TRUE.equals(callRes.isError());
        List<Block> blocks = new ArrayList<>();
        List<McpSchema.Content> contentList = callRes.content() != null ? callRes.content() : List.of();
        for (McpSchema.Content c : contentList) {
            if (c instanceof McpSchema.TextContent tc) {
                blocks.add(ClientChecks.textBlock(tc.text() != null ? tc.text() : ""));
            } else if (c instanceof McpSchema.ResourceLink rl) {
                blocks.add(resourceLinkBlock(rl.uri(), rl.name(), rl.mimeType(), traceId));
            } else {
                throw new McpFailure("BAD_OUTPUT", traceId);
            }
        }
        Optional<String> structured = Optional.empty();
        if (callRes.structuredContent() != null) {
            Optional<String> raw = mapper.consumeStructuredOutputRaw(null);
            if (raw.isPresent()) {
                structured = raw;
            } else {
                try {
                    structured = Optional.of(mapper.writeValueAsString(callRes.structuredContent()));
                } catch (Exception e) {
                    throw new McpFailure("BAD_OUTPUT", traceId);
                }
            }
        } else {
            mapper.consumeStructuredOutputRaw(null);
        }
        Outcome outcome = isError ? Outcome.TOOL_ERROR : Outcome.SUCCESS;
        return new ToolResult(outcome, List.copyOf(blocks), structured, Optional.empty());
    }

    /** Encodes a validated inert {@code resource_link} block. */
    private static Block resourceLinkBlock(String uri, String name, String mimeType, String traceId) {
        if (uri == null || name == null) {
            throw new McpFailure("BAD_OUTPUT", traceId);
        }
        ClientChecks.requireSafeResourceUri(URI.create(uri));
        StringBuilder sb = new StringBuilder();
        sb.append("{\"type\":\"resource_link\",\"uri\":");
        ClientChecks.appendJsonString(sb, uri);
        sb.append(",\"name\":");
        ClientChecks.appendJsonString(sb, name);
        if (mimeType != null) {
            sb.append(",\"mimeType\":");
            ClientChecks.appendJsonString(sb, mimeType);
        }
        sb.append('}');
        return new Block("resource_link", sb.toString());
    }

    /** Maps legacy {@link McpSchema.ServerCapabilities} to exact supported wire method names. */
    private static Set<String> extractCapabilities(McpSchema.ServerCapabilities caps) {
        if (caps == null) {
            return Set.of();
        }
        Set<String> methods = new HashSet<>();
        if (caps.tools() != null) {
            methods.add("tools/list");
            methods.add("tools/call");
        }
        if (caps.resources() != null) {
            methods.add("resources/list");
            methods.add("resources/read");
        }
        if (caps.prompts() != null) {
            methods.add("prompts/list");
            methods.add("prompts/get");
        }
        return Set.copyOf(methods);
    }

    /** Tracks an active Reactor subscription until its completion future finishes. */
    private void trackSubscription(Disposable sub, CompletableFuture<?> future) {
        activeSubscriptions.add(sub);
        future.whenComplete((r, e) -> activeSubscriptions.remove(sub));
    }
}
