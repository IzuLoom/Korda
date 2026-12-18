package io.github.izuloom.korda.mcp.client.internal.modern;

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
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.client.McpAsyncClient;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpClientTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpAuthorizationErrorHandler;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
 * Modern ({@code 2026-07-28}) MCP SDK client adapter built on {@link McpAsyncClient},
 * {@link HttpClientMcpTransport}, and {@link StdioMcpClientTransport}.
 *
 * <p>Uses single-page operations, request-scoped bearer authentication without automatic retries,
 * strict UTF-8 response preflighting, raw schema span capture, and explicit input-required refusal.
 */
public final class ModernClientAdapter implements ClientTransportAdapter {
    /** Supported modern protocol revision. */
    public static final String PROTOCOL_VERSION = "2026-07-28";

    private final ServerSpec spec;
    private final PreflightMapper mapper;
    private final McpAsyncClient client;
    private final AutoCloseable closeableTransport;
    private final Executor executor;
    private final Set<Disposable> activeSubscriptions = ConcurrentHashMap.newKeySet();

    /** Creates an adapter wrapping the configured modern SDK client and optional closeable transport. */
    private ModernClientAdapter(
            ServerSpec spec,
            PreflightMapper mapper,
            McpAsyncClient client,
            AutoCloseable closeableTransport,
            Executor executor) {
        this.spec = spec;
        this.mapper = mapper;
        this.client = client;
        this.closeableTransport = closeableTransport;
        this.executor = executor;
    }

    /**
     * Builds a modern stdio adapter over an exclusively owned {@link ChildLease}.
     *
     * @param spec peer specification
     * @param childLease supervised child stream lease
     * @param mapper preflight-wrapped JSON mapper
     * @param clock UTC clock
     * @param executor host executor
     * @param traceId trace identifier
     * @return modern stdio adapter
     */
    public static ModernClientAdapter forChild(
            ServerSpec spec,
            ChildLease childLease,
            PreflightMapper mapper,
            Clock clock,
            Executor executor,
            String traceId) {
        StdioMcpClientTransport transport = StdioMcpClientTransport.builder(childLease.stdout(), childLease.stdin())
                .jsonMapper(mapper)
                .inputMaxSize(ClientChecks.MAX_FRAME_BYTES)
                .shutdownTimeout(Duration.ofSeconds(2))
                .start();
        McpAsyncClient asyncClient = buildAsyncClient(transport, mapper, spec.timeout());
        return new ModernClientAdapter(spec, mapper, asyncClient, transport, executor);
    }

    /**
     * Builds a modern HTTPS adapter using a strictly guarded JDK {@link HttpClient} and
     * request-scoped {@link CredentialSource} authorization without automatic retries.
     *
     * @param spec peer specification
     * @param target approved HTTPS endpoint target
     * @param credentials host bearer credential source
     * @param initialToken pre-validated token for the initial handshake request (consumed once)
     * @param mapper preflight-wrapped JSON mapper
     * @param clock UTC clock
     * @param executor host executor
     * @param setupDeadline monotonic setup deadline
     * @param traceId trace identifier
     * @return modern HTTPS adapter
     */
    public static ModernClientAdapter forHttp(
            ServerSpec spec,
            HttpTarget target,
            CredentialSource credentials,
            String initialToken,
            PreflightMapper mapper,
            Clock clock,
            Executor executor,
            Deadline setupDeadline,
            String traceId) {
        AtomicReference<String> oneShotHandshakeToken = new AtomicReference<>(initialToken);
        McpHttpRequestCustomizer customizer = (request, headers, ctx) -> {
            String preset = oneShotHandshakeToken.getAndSet(null);
            if (preset != null) {
                if (!spec.identity().expiresAt().isAfter(clock.instant())) {
                    return Mono.error(new McpFailure("AUTH", traceId));
                }
                headers.set("Authorization", "Bearer " + preset);
                return Mono.empty();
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
                            headers.set("Authorization", "Bearer " + validated);
                            return Mono.empty();
                        } catch (McpFailure failure) {
                            return Mono.error(failure);
                        }
                    });
        };
        McpHttpAuthorizationErrorHandler noRetryAuth = (req, resp, ctx) -> Mono.just(false);
        Duration connectBudget = setupDeadline.remaining();
        if (connectBudget.isZero()) {
            connectBudget = Duration.ofMillis(1);
        }
        HttpClient.Builder guardedBuilder = StrictBody.delegatingClientBuilder(
                HttpClient.newBuilder().executor(executor), ClientChecks.MAX_FRAME_BYTES, traceId);
        HttpClientMcpTransport transport = HttpClientMcpTransport.builder(target.endpoint())
                .clientBuilder(guardedBuilder)
                .connectTimeout(connectBudget)
                .jsonMapper(mapper)
                .requestCustomizer(customizer)
                .authorizationErrorHandler(noRetryAuth)
                .maxResponseSize(ClientChecks.MAX_FRAME_BYTES)
                .build();
        McpAsyncClient asyncClient = buildAsyncClient(transport, mapper, spec.timeout());
        return new ModernClientAdapter(spec, mapper, asyncClient, null, executor);
    }

    /**
     * Wraps a caller-supplied modern {@link McpClientTransport} (used in unit tests for transport
     * doubles and fault injection).
     *
     * @param spec peer specification
     * @param transport modern transport implementation
     * @param mapper preflight-wrapped JSON mapper
     * @param executor host executor
     * @return modern adapter bound to {@code transport}
     */
    public static ModernClientAdapter forTransport(
            ServerSpec spec, McpClientTransport transport, PreflightMapper mapper, Executor executor) {
        McpAsyncClient asyncClient = buildAsyncClient(transport, mapper, spec.timeout());
        AutoCloseable closeable = transport instanceof AutoCloseable ac ? ac : null;
        return new ModernClientAdapter(spec, mapper, asyncClient, closeable, executor);
    }

    /** Configures the modern {@link McpAsyncClient} with explicit mapper and bounded timeouts. */
    private static McpAsyncClient buildAsyncClient(
            McpClientTransport transport, PreflightMapper mapper, Duration timeout) {
        return McpClient.async(transport)
                .clientInfo(McpSchema.Implementation.builder("korda-mcp-client", "0.1.0").build())
                .jsonMapper(mapper)
                .roundTimeout(timeout)
                .callTimeout(timeout)
                .maxInputRounds(1)
                .maxListPages(1)
                .build();
    }

    /** Runs modern {@code discover()} and verifies support for {@code 2026-07-28}. */
    @Override
    public CompletionStage<Capabilities> handshake(Deadline deadline, String traceId) {
        CompletableFuture<Capabilities> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        Disposable sub = client.discover()
                .timeout(rem)
                .subscribe(
                        discover -> {
                            try {
                                if (discover == null
                                        || discover.supportedVersions() == null
                                        || !discover.supportedVersions().contains(PROTOCOL_VERSION)) {
                                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                                    return;
                                }
                                Set<String> methods = extractCapabilities(discover.capabilities());
                                out.complete(new Capabilities(Profile.MODERN_20260728, methods));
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

    /** Fetches one page of modern tools and projects each entry with exact raw schema spans. */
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
        McpAsyncClient.ListSpec<McpSchema.ListToolsResult> listSpec = client.tools()
                .roundTimeout(rem)
                .callTimeout(rem);
        if (upstreamCursor.isPresent()) {
            listSpec = listSpec.cursor(upstreamCursor.get());
        }
        Disposable sub = listSpec.list()
                .timeout(rem)
                .subscribe(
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

    /** Fetches one page of modern resources. */
    @Override
    public CompletionStage<RawPage<RemoteResource>> listResourcesPage(
            Optional<String> upstreamCursor, Deadline deadline, String traceId) {
        CompletableFuture<RawPage<RemoteResource>> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        McpAsyncClient.ListSpec<McpSchema.ListResourcesResult> listSpec = client.resources()
                .roundTimeout(rem)
                .callTimeout(rem);
        if (upstreamCursor.isPresent()) {
            listSpec = listSpec.cursor(upstreamCursor.get());
        }
        Disposable sub = listSpec.list()
                .timeout(rem)
                .subscribe(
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

    /** Reads one remote resource via {@code readOnce()} and refuses {@code InputRequiredResult}. */
    @Override
    public CompletionStage<List<Block>> readResource(URI uri, Deadline deadline, String traceId) {
        CompletableFuture<List<Block>> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        Disposable sub = client.resource(uri.toString())
                .roundTimeout(rem)
                .callTimeout(rem)
                .readOnce()
                .timeout(rem)
                .subscribe(
                        outcome -> {
                            try {
                                if (outcome instanceof McpSchema.InputRequiredResult) {
                                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                                    return;
                                }
                                if (!(outcome instanceof McpSchema.ReadResourceResult readRes)) {
                                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                                    return;
                                }
                                List<Block> blocks = new ArrayList<>();
                                List<McpSchema.ResourceContents> contents =
                                        readRes.contents() != null ? readRes.contents() : List.of();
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

    /** Fetches one page of modern prompts. */
    @Override
    public CompletionStage<RawPage<RemotePrompt>> listPromptsPage(
            Optional<String> upstreamCursor, Deadline deadline, String traceId) {
        CompletableFuture<RawPage<RemotePrompt>> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        McpAsyncClient.ListSpec<McpSchema.ListPromptsResult> listSpec = client.prompts()
                .roundTimeout(rem)
                .callTimeout(rem);
        if (upstreamCursor.isPresent()) {
            listSpec = listSpec.cursor(upstreamCursor.get());
        }
        Disposable sub = listSpec.list()
                .timeout(rem)
                .subscribe(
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

    /** Retrieves one remote prompt via {@code getOnce()} and wraps validated messages as text blocks. */
    @Override
    public CompletionStage<List<Block>> getPrompt(
            String name, Map<String, String> arguments, Deadline deadline, String traceId) {
        CompletableFuture<List<Block>> out = new CompletableFuture<>();
        Duration rem = deadline.remaining();
        if (rem.isZero()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return out;
        }
        Disposable sub = client.prompt(name)
                .arguments(arguments)
                .roundTimeout(rem)
                .callTimeout(rem)
                .getOnce()
                .timeout(rem)
                .subscribe(
                        outcome -> {
                            try {
                                if (outcome instanceof McpSchema.InputRequiredResult) {
                                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                                    return;
                                }
                                if (!(outcome instanceof McpSchema.GetPromptResult promptRes)) {
                                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                                    return;
                                }
                                List<Block> blocks = new ArrayList<>();
                                List<McpSchema.PromptMessage> messages =
                                        promptRes.messages() != null ? promptRes.messages() : List.of();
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
     * Executes one modern tool call via {@code callOnce()} with progress observation, refusing
     * {@code InputRequiredResult} and enforcing cancellation disposal semantics.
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

        AtomicReference<Disposable> subRef = new AtomicReference<>();
        call.setCanceller(() -> {
            Disposable d = subRef.get();
            if (d != null && !d.isDisposed()) {
                d.dispose();
                return CompletableFuture.completedFuture(CancelStatus.REQUESTED);
            }
            return CompletableFuture.completedFuture(CancelStatus.UNKNOWN);
        });

        Disposable sub = client.tool(definition.key().name())
                .arguments(argMap)
                .roundTimeout(rem)
                .callTimeout(rem)
                .progress(params -> {
                    if (params != null && params.progress() != null) {
                        // Modern client progress callback is scoped to this call; ignore mistyped tokens.
                        if (params.progressToken() == null || params.progressToken() instanceof Number
                                || params.progressToken() instanceof String) {
                            call.offerProgress(
                                    params.progress(),
                                    Optional.ofNullable(params.total()),
                                    Optional.ofNullable(params.message()));
                        }
                    }
                    return Mono.empty();
                })
                .callOnce()
                .timeout(rem)
                .subscribe(
                        outcome -> {
                            try {
                                if (outcome instanceof McpSchema.InputRequiredResult) {
                                    out.complete(new ToolResult(
                                            Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty()));
                                    return;
                                }
                                if (!(outcome instanceof McpSchema.CallToolResult callRes)) {
                                    out.complete(new ToolResult(
                                            Outcome.UNKNOWN, List.of(), Optional.empty(), Optional.empty()));
                                    return;
                                }
                                out.complete(convertCallResult(callRes, traceId));
                            } catch (Throwable t) {
                                out.complete(new ToolResult(
                                        Outcome.UNKNOWN, List.of(), Optional.empty(), Optional.empty()));
                            }
                        },
                        err -> out.complete(new ToolResult(
                                Outcome.UNKNOWN, List.of(), Optional.empty(), Optional.empty())));
        subRef.set(sub);
        trackSubscription(sub, out);
        return out;
    }

    /** Disposes all active subscriptions and closes any closeable transport cleanly. */
    @Override
    public CompletionStage<Void> closeGracefully(Instant deadline) {
        return CompletableFuture.runAsync(() -> {
            for (Disposable d : new ArrayList<>(activeSubscriptions)) {
                try {
                    d.dispose();
                } catch (Throwable ignored) {
                    // Best-effort disposal.
                }
            }
            activeSubscriptions.clear();
            if (closeableTransport != null) {
                try {
                    closeableTransport.close();
                } catch (Exception ignored) {
                    // ChildLease independently verifies process-tree stop.
                }
            }
        }, executor);
    }

    /** Converts a modern SDK {@link McpSchema.Tool} into a validated Korda {@link ToolDef}. */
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

    /** Converts a modern SDK {@link McpSchema.CallToolResult} into a Korda {@link ToolResult}. */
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

    /** Maps modern {@link McpSchema.ServerCapabilities} to exact supported wire method names. */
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
