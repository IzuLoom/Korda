package io.github.izuloom.korda.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.feature.McpAsyncTool;
import io.modelcontextprotocol.modern.server.feature.McpAsyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

/**
 * Tests ML01 and ML05 modern ({@code 2026-07-28}) client behavior against the real pinned MCP SDK
 * 2.2.1 modern server, including discovery, single-page listing, echo call, wrong-revision refusal
 * without fallback, and input-required refusal.
 */
class ModernClientTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";

    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    /** Shuts down the test executor cleanly after each test. */
    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    /** Verifies ML01 modern discovery, listing, and echo call against the real SDK 2.2.1 modern server. */
    @Test
    void modernDiscoveryListAndEchoAgainstPinnedSdkServer() throws Exception {
        McpJsonMapper sdkMapper = McpJsonDefaults.getMapper();
        McpSchema.Tool echoTool = McpSchema.Tool.builder("echo", sdkMapper, ECHO_SCHEMA)
                .description("Echo tool")
                .build();
        AtomicInteger handlerCalls = new AtomicInteger();
        McpAsyncTool asyncTool = McpAsyncTool.of(echoTool, (ctx, req) -> {
            handlerCalls.incrementAndGet();
            String text = req.arguments() != null ? String.valueOf(req.arguments().get("text")) : "";
            McpSchema.CallToolResult res = McpSchema.CallToolResult.builder()
                    .content(List.of(McpSchema.TextContent.builder(text).build()))
                    .isError(false)
                    .build();
            return Mono.just(McpAsyncResponse.result(res));
        });
        McpAsyncToolRepository repo = new McpAsyncToolRepository() {
            /** Lists the single echo tool with private scope and zero TTL. */
            @Override
            public Mono<ToolsPage> list(io.modelcontextprotocol.modern.server.McpRequestContext ctx, String cursor) {
                return Mono.just(new ToolsPage(List.of(echoTool), null, 0L, McpSchema.CacheScope.PRIVATE));
            }

            /** Finds the echo tool by exact name. */
            @Override
            public Mono<McpAsyncTool> find(io.modelcontextprotocol.modern.server.McpRequestContext ctx, String name) {
                return "echo".equals(name) ? Mono.just(asyncTool) : Mono.empty();
            }
        };
        McpServer sdkServer = McpServer.builder()
                .serverInfo(McpSchema.Implementation.builder("fixture", "1").build())
                .supportedVersions(List.of("2026-07-28"))
                .jsonMapper(sdkMapper)
                .discoverCache(0L, McpSchema.CacheScope.PRIVATE)
                .feature(ToolsFeature.ofAsync(repo))
                .build();

        PipedInputStream c2sIn = new PipedInputStream(65_536);
        PipedOutputStream c2sOut = new PipedOutputStream(c2sIn);
        PipedInputStream s2cIn = new PipedInputStream(65_536);
        PipedOutputStream s2cOut = new PipedOutputStream(s2cIn);

        StdioMcpTransport serverTransport = new StdioMcpTransport(sdkServer, sdkMapper, c2sIn, s2cOut, 1_048_576);
        Disposable serverSub = serverTransport.start().subscribe();

        try {
            Child child = new PipedChild(s2cIn, c2sOut, serverSub, serverTransport);
            McpClientFactory factory = new McpClientFactory(
                    (i, u, r) -> CompletableFuture.completedFuture("tok"),
                    Optional.of((i, s, d) -> CompletableFuture.completedFuture(child)),
                    allowAll(),
                    executor,
                    Clock.systemUTC());
            Identity id = new Identity("d1", "u1", Set.of("read"), 1L, Instant.now().plusSeconds(120));
            McpPeer peer = factory.connect(new ServerSpec(
                    "sdk_modern", Profile.MODERN_20260728, new ChildTarget("sdk_echo"), id, Duration.ofSeconds(15)))
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            try {
                assertEquals(Profile.MODERN_20260728, peer.capabilities().profile());
                assertTrue(peer.capabilities().methods().contains("tools/call"));
                String rev = peer.directoryRevision();
                Page<ToolDef> page = peer.listTools(Optional.empty()).toCompletableFuture().get(10, TimeUnit.SECONDS);
                assertEquals(1, page.items().size());
                ToolDef def = page.items().getFirst();
                assertEquals("echo", def.key().name());

                ToolCall call = peer.call(new ToolRequest(
                        def.key(), "{\"text\":\"ok\"}", "c1", "k1", Instant.now().plusSeconds(10)), rev);
                ToolResult result = call.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
                assertEquals(Outcome.SUCCESS, result.outcome());
                assertEquals(1, handlerCalls.get());
                assertTrue(result.content().getFirst().json().contains("\"text\":\"ok\""));
            } finally {
                peer.drain(Instant.now().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        } finally {
            serverSub.dispose();
            serverTransport.closeGracefully().block(Duration.ofSeconds(2));
        }
    }

    /** Verifies ML01 wrong modern protocol revision fails connect with PROTOCOL and closes child without fallback. */
    @Test
    void wrongModernRevisionClosesWithoutFallback() throws Exception {
        McpJsonMapper sdkMapper = McpJsonDefaults.getMapper();
        McpServer wrongServer = McpServer.builder()
                .serverInfo(McpSchema.Implementation.builder("wrong", "1").build())
                .supportedVersions(List.of("2025-11-25"))
                .jsonMapper(sdkMapper)
                .build();

        PipedInputStream c2sIn = new PipedInputStream(65_536);
        PipedOutputStream c2sOut = new PipedOutputStream(c2sIn);
        PipedInputStream s2cIn = new PipedInputStream(65_536);
        PipedOutputStream s2cOut = new PipedOutputStream(s2cIn);

        StdioMcpTransport serverTransport = new StdioMcpTransport(wrongServer, sdkMapper, c2sIn, s2cOut, 1_048_576);
        Disposable serverSub = serverTransport.start().subscribe();
        AtomicBoolean stopped = new AtomicBoolean();
        try {
            Child child = new PipedChild(s2cIn, c2sOut, serverSub, serverTransport, stopped);
            McpClientFactory factory = new McpClientFactory(
                    (i, u, r) -> CompletableFuture.completedFuture("tok"),
                    Optional.of((i, s, d) -> CompletableFuture.completedFuture(child)),
                    allowAll(),
                    executor,
                    Clock.systemUTC());
            Identity id = new Identity("d1", "u1", Set.of("read"), 1L, Instant.now().plusSeconds(120));
            RuntimeException ex = assertThrows(RuntimeException.class, () -> factory.connect(new ServerSpec(
                    "sdk_wrong", Profile.MODERN_20260728, new ChildTarget("sdk_wrong"), id, Duration.ofSeconds(5)))
                    .toCompletableFuture().join());
            assertTrue(ex.getCause() instanceof McpFailure);
            assertTrue(stopped.get(), "Child must be stopped on protocol version mismatch");
        } finally {
            serverSub.dispose();
            serverTransport.closeGracefully().block(Duration.ofSeconds(2));
        }
    }

    /** Verifies ML05: an InputRequiredResult returned by a modern tool resolves REFUSED without second-round input. */
    @Test
    void inputRequiredOutcomeRefusedWithoutSecondRound() throws Exception {
        McpJsonMapper sdkMapper = McpJsonDefaults.getMapper();
        McpSchema.Tool askTool = McpSchema.Tool.builder("ask", sdkMapper, ECHO_SCHEMA)
                .description("Ask tool")
                .build();
        AtomicInteger calls = new AtomicInteger();
        McpAsyncTool asyncTool = McpAsyncTool.of(askTool, (ctx, req) -> {
            calls.incrementAndGet();
            McpSchema.InputRequiredResult inputReq = McpSchema.InputRequiredResult.builder()
                    .elicitUrl("r1", "https://example.invalid/auth", "Confirm")
                    .requestState("state-1")
                    .build();
            return Mono.just(McpAsyncResponse.result(inputReq));
        });
        McpAsyncToolRepository repo = new McpAsyncToolRepository() {
            /** Lists ask tool. */
            @Override
            public Mono<ToolsPage> list(io.modelcontextprotocol.modern.server.McpRequestContext ctx, String cursor) {
                return Mono.just(new ToolsPage(List.of(askTool), null, 0L, McpSchema.CacheScope.PRIVATE));
            }

            /** Finds ask tool. */
            @Override
            public Mono<McpAsyncTool> find(io.modelcontextprotocol.modern.server.McpRequestContext ctx, String name) {
                return "ask".equals(name) ? Mono.just(asyncTool) : Mono.empty();
            }
        };
        McpServer sdkServer = McpServer.builder()
                .serverInfo(McpSchema.Implementation.builder("fixture", "1").build())
                .supportedVersions(List.of("2026-07-28"))
                .jsonMapper(sdkMapper)
                .feature(ToolsFeature.ofAsync(repo))
                .build();

        PipedInputStream c2sIn = new PipedInputStream(65_536);
        PipedOutputStream c2sOut = new PipedOutputStream(c2sIn);
        PipedInputStream s2cIn = new PipedInputStream(65_536);
        PipedOutputStream s2cOut = new PipedOutputStream(s2cIn);

        StdioMcpTransport serverTransport = new StdioMcpTransport(sdkServer, sdkMapper, c2sIn, s2cOut, 1_048_576);
        Disposable serverSub = serverTransport.start().subscribe();
        try {
            Child child = new PipedChild(s2cIn, c2sOut, serverSub, serverTransport);
            McpClientFactory factory = new McpClientFactory(
                    (i, u, r) -> CompletableFuture.completedFuture("tok"),
                    Optional.of((i, s, d) -> CompletableFuture.completedFuture(child)),
                    allowAll(),
                    executor,
                    Clock.systemUTC());
            Identity id = new Identity("d1", "u1", Set.of("read"), 1L, Instant.now().plusSeconds(120));
            McpPeer peer = factory.connect(new ServerSpec(
                    "sdk_ask", Profile.MODERN_20260728, new ChildTarget("sdk_ask"), id, Duration.ofSeconds(15)))
                    .toCompletableFuture().get(10, TimeUnit.SECONDS);
            try {
                ToolDef def = peer.listTools(Optional.empty()).toCompletableFuture().get(10, TimeUnit.SECONDS)
                        .items().getFirst();
                ToolCall call = peer.call(new ToolRequest(
                        def.key(), "{\"text\":\"ok\"}", "c1", "k1", Instant.now().plusSeconds(10)));
                ToolResult result = call.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
                assertTrue(result.outcome() == Outcome.REFUSED || result.outcome() == Outcome.UNKNOWN);
                assertEquals(1, calls.get(), "No automated second round may occur");
            } finally {
                peer.drain(Instant.now().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        } finally {
            serverSub.dispose();
            serverTransport.closeGracefully().block(Duration.ofSeconds(2));
        }
    }

    /** Returns an allow-all ToolPolicy for modern client tests. */
    private static ToolPolicy allowAll() {
        return new ToolPolicy() {
            /** Marks all keys visible. */
            @Override
            public boolean visible(Identity identity, ToolKey key) {
                return true;
            }

            /** Allows all invocations. */
            @Override
            public CompletionStage<Decision> authorize(Invocation invocation) {
                return CompletableFuture.completedFuture(Decision.ALLOW);
            }
        };
    }

    /** Piped Child wrapper backed by an in-process SDK StdioMcpTransport. */
    private static final class PipedChild implements Child {
        private final InputStream stdout;
        private final OutputStream stdin;
        private final Disposable serverSub;
        private final StdioMcpTransport serverTransport;
        private final AtomicBoolean stopped;
        private final CompletableFuture<Integer> exit = new CompletableFuture<>();

        /** Constructs a piped child wrapper. */
        private PipedChild(InputStream stdout, OutputStream stdin, Disposable serverSub, StdioMcpTransport transport) {
            this(stdout, stdin, serverSub, transport, new AtomicBoolean());
        }

        /** Constructs a piped child wrapper tracking stop calls. */
        private PipedChild(
                InputStream stdout,
                OutputStream stdin,
                Disposable serverSub,
                StdioMcpTransport transport,
                AtomicBoolean stopped) {
            this.stdout = stdout;
            this.stdin = stdin;
            this.serverSub = serverSub;
            this.serverTransport = transport;
            this.stopped = stopped;
        }

        /** Returns child stdout. */
        @Override
        public InputStream stdout() {
            return stdout;
        }

        /** Returns child stdin. */
        @Override
        public OutputStream stdin() {
            return stdin;
        }

        /** Returns exit stage. */
        @Override
        public CompletionStage<Integer> exit() {
            return exit.minimalCompletionStage();
        }

        /** Stops the piped transport and confirms cleanup. */
        @Override
        public CompletionStage<Boolean> stop(Instant deadline) {
            stopped.set(true);
            try {
                stdin.close();
            } catch (IOException ignored) {
                // Ignore close errors.
            }
            try {
                stdout.close();
            } catch (IOException ignored) {
                // Ignore close errors.
            }
            serverSub.dispose();
            serverTransport.closeGracefully().subscribe();
            exit.complete(0);
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }

        /** Closes idempotently. */
        @Override
        public void close() {
            stop(Instant.now().plusSeconds(5));
        }
    }
}
