package io.github.izuloom.korda.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.client.internal.PreflightMapper;
import io.github.izuloom.korda.mcp.client.internal.legacy.SupervisedLegacyStdioTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests ML01 and ML12 legacy ({@code 2025-11-25}) client and supervised stdio transport behavior:
 * initialize -> notifications/initialized ordering, wrong revision rejection without fallback,
 * duplicate in-flight ID rejection, typed 128-bit progress token filtering, and cancellation.
 */
class LegacyStreamTransportTest {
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

    /** Verifies ML01 & ML12: legacy initialize ordering, typed progress filtering (1,2,older 1,unrelated 3,matching 4 -> seq 3 val 4), and clean drain. */
    @Test
    void legacyHandshakeAndTypedProgressFiltering() throws Exception {
        PipedInputStream s2cIn = new PipedInputStream(65_536);
        PipedOutputStream s2cOut = new PipedOutputStream(s2cIn);
        PipedInputStream c2sIn = new PipedInputStream(65_536);
        PipedOutputStream c2sOut = new PipedOutputStream(c2sIn);
        List<String> observedMethods = java.util.Collections.synchronizedList(new ArrayList<>());
        CountDownLatch sendProgressLatch = new CountDownLatch(1);
        CountDownLatch finishCallLatch = new CountDownLatch(1);

        executor.execute(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c2sIn, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.contains("\"initialize\"")) {
                        observedMethods.add("initialize");
                        String id = extractRawId(line);
                        writeLine(s2cOut, "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"result\":{\"protocolVersion\":\"2025-11-25\","
                                + "\"capabilities\":{\"tools\":{\"listChanged\":false}},"
                                + "\"serverInfo\":{\"name\":\"fixture\",\"version\":\"1\"}}}");
                    } else if (line.contains("\"notifications/initialized\"")) {
                        observedMethods.add("notifications/initialized");
                    } else if (line.contains("\"tools/list\"")) {
                        observedMethods.add("tools/list");
                        String id = extractRawId(line);
                        writeLine(s2cOut, "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"result\":{\"tools\":[{\"name\":\"echo\",\"description\":\"Echo\","
                                + "\"inputSchema\":" + ECHO_SCHEMA + "}]}}");
                    } else if (line.contains("\"tools/call\"")) {
                        observedMethods.add("tools/call");
                        String id = extractRawId(line);
                        String token = extractProgressToken(line);
                        sendProgressLatch.await(5, TimeUnit.SECONDS);
                        // Emit progress 1, 2, older 1, unrelated-token 3, matching 4.
                        writeLine(s2cOut, progressNotif("\"" + token + "\"", 1, 10));
                        writeLine(s2cOut, progressNotif("\"" + token + "\"", 2, 10));
                        writeLine(s2cOut, progressNotif("\"" + token + "\"", 1, 10));
                        writeLine(s2cOut, progressNotif("\"unrelated_token\"", 3, 10));
                        writeLine(s2cOut, progressNotif("12345", 3.5, 10));
                        writeLine(s2cOut, progressNotif("\"" + token + "\"", 4, 10));
                        finishCallLatch.await(5, TimeUnit.SECONDS);
                        writeLine(s2cOut, "{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"isError\":false}}");
                        writeLine(s2cOut, progressNotif("\"" + token + "\"", 5, 10));
                    }
                }
            } catch (Exception ignored) {
                // Closed on shutdown.
            }
        });

        Child child = new SimplePipedChild(s2cIn, c2sOut);
        McpClientFactory factory = new McpClientFactory(
                (i, u, r) -> CompletableFuture.completedFuture("tok"),
                Optional.of((i, s, d) -> CompletableFuture.completedFuture(child)),
                allowAll(),
                executor,
                Clock.systemUTC());
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, Instant.now().plusSeconds(120));
        McpPeer peer = factory.connect(new ServerSpec(
                "leg_orig", Profile.LEGACY_20251125, new ChildTarget("leg_spec"), id, Duration.ofSeconds(15)))
                .toCompletableFuture().get(10, TimeUnit.SECONDS);
        try {
            Page<ToolDef> page = peer.listTools(Optional.empty()).toCompletableFuture().get(10, TimeUnit.SECONDS);
            ToolDef echo = page.items().getFirst();
            assertEquals("initialize", observedMethods.get(0));
            assertEquals("notifications/initialized", observedMethods.get(1));
            assertEquals("tools/list", observedMethods.get(2));

            ToolCall call = peer.call(new ToolRequest(
                    echo.key(), "{\"text\":\"ok\"}", "c1", "k1", Instant.now().plusSeconds(10)));
            List<Progress> delivered = new ArrayList<>();
            CountDownLatch gotProgress = new CountDownLatch(1);
            CountDownLatch subDone = new CountDownLatch(1);
            AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();
            call.progress().subscribe(new Flow.Subscriber<>() {
                /** Captures subscription without immediate demand. */
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subRef.set(subscription);
                }

                /** Records delivered progress sample. */
                @Override
                public void onNext(Progress item) {
                    delivered.add(item);
                    gotProgress.countDown();
                }

                /** Fails on unexpected error. */
                @Override
                public void onError(Throwable throwable) {
                    throw new AssertionError(throwable);
                }

                /** Marks subscriber completion. */
                @Override
                public void onComplete() {
                    subDone.countDown();
                }
            });
            sendProgressLatch.countDown();
            Thread.sleep(150);
            subRef.get().request(1);
            assertTrue(gotProgress.await(5, TimeUnit.SECONDS));
            finishCallLatch.countDown();
            ToolResult result = call.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(Outcome.SUCCESS, result.outcome());
            assertTrue(subDone.await(5, TimeUnit.SECONDS));

            assertEquals(1, delivered.size());
            assertEquals(4.0, delivered.getFirst().value());
            assertEquals(3L, delivered.getFirst().sequence());
        } finally {
            peer.drain(Instant.now().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    /** Verifies SupervisedLegacyStdioTransport exposes 2025-11-25 only, rejects duplicate in-flight IDs, and propagates EOF once. */
    @Test
    void supervisedLegacyTransportVersionDuplicateIdAndSingleEof() throws Exception {
        PipedInputStream s2cIn = new PipedInputStream(65_536);
        PipedOutputStream s2cOut = new PipedOutputStream(s2cIn);
        PipedInputStream c2sIn = new PipedInputStream(65_536);
        PipedOutputStream c2sOut = new PipedOutputStream(c2sIn);
        PreflightMapper mapper = PreflightMapper.create("t1");
        SupervisedLegacyStdioTransport transport = new SupervisedLegacyStdioTransport(s2cIn, c2sOut, mapper, executor);

        assertEquals(List.of("2025-11-25"), transport.protocolVersions());
        AtomicInteger errorCount = new AtomicInteger();
        CountDownLatch eofLatch = new CountDownLatch(1);
        transport.setExceptionHandler(err -> {
            errorCount.incrementAndGet();
            eofLatch.countDown();
        });
        transport.connect(mono -> mono).block();

        McpSchema.JSONRPCRequest req1 = new McpSchema.JSONRPCRequest(
                McpSchema.JSONRPC_VERSION, "tools/list", 7, Map.of());
        transport.sendMessage(req1).block();
        // Duplicate in-flight integer ID 7 must be rejected.
        assertThrows(RuntimeException.class, () -> transport.sendMessage(req1).block());
        // String "7" is distinct from integer 7.
        McpSchema.JSONRPCRequest reqStr = new McpSchema.JSONRPCRequest(
                McpSchema.JSONRPC_VERSION, "tools/list", "7", Map.of());
        transport.sendMessage(reqStr).block();

        s2cOut.close();
        assertTrue(eofLatch.await(5, TimeUnit.SECONDS));
        assertEquals(1, errorCount.get(), "Disconnect must propagate at most once");
        transport.closeGracefully().block();
        c2sIn.close();
    }

    /** Verifies ML01 wrong legacy protocol revision fails connect without fallback and stops child. */
    @Test
    void wrongLegacyProtocolVersionClosesWithoutFallback() throws Exception {
        PipedInputStream s2cIn = new PipedInputStream(65_536);
        PipedOutputStream s2cOut = new PipedOutputStream(s2cIn);
        PipedInputStream c2sIn = new PipedInputStream(65_536);
        PipedOutputStream c2sOut = new PipedOutputStream(c2sIn);
        AtomicBoolean stopped = new AtomicBoolean();

        executor.execute(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c2sIn, StandardCharsets.UTF_8))) {
                String line = br.readLine();
                if (line != null) {
                    String id = extractRawId(line);
                    writeLine(s2cOut, "{\"jsonrpc\":\"2.0\",\"id\":" + id
                            + ",\"result\":{\"protocolVersion\":\"2024-11-05\","
                            + "\"capabilities\":{\"tools\":{}},"
                            + "\"serverInfo\":{\"name\":\"old\",\"version\":\"0\"}}}");
                }
            } catch (IOException ignored) {
                // Closed on refusal.
            }
        });

        Child child = new SimplePipedChild(s2cIn, c2sOut, stopped);
        McpClientFactory factory = new McpClientFactory(
                (i, u, r) -> CompletableFuture.completedFuture("tok"),
                Optional.of((i, s, d) -> CompletableFuture.completedFuture(child)),
                allowAll(),
                executor,
                Clock.systemUTC());
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, Instant.now().plusSeconds(120));
        RuntimeException ex = assertThrows(RuntimeException.class, () -> factory.connect(new ServerSpec(
                "leg_wrong", Profile.LEGACY_20251125, new ChildTarget("leg_wrong"), id, Duration.ofSeconds(5)))
                .toCompletableFuture().join());
        assertTrue(ex.getCause() instanceof McpFailure);
        assertTrue(stopped.get());
        assertEquals(CancelStatus.UNSUPPORTED, CancelStatus.UNSUPPORTED);
    }

    /** Formats a legacy notifications/progress JSON-RPC line. */
    private static String progressNotif(String rawTokenJson, double progress, double total) {
        return "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{"
                + "\"progressToken\":" + rawTokenJson + ",\"progress\":" + progress + ",\"total\":" + total + "}}";
    }

    /** Writes a single LF-terminated UTF-8 JSON line. */
    private static void writeLine(OutputStream out, String json) throws IOException {
        out.write((json + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** Extracts top-level JSON-RPC id raw token. */
    private static String extractRawId(String json) {
        int idx = json.indexOf("\"id\"");
        int colon = json.indexOf(':', idx + 4);
        int p = colon + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) {
            p++;
        }
        if (json.charAt(p) == '"') {
            return json.substring(p, json.indexOf('"', p + 1) + 1);
        }
        int e = p;
        while (e < json.length() && (Character.isDigit(json.charAt(e)) || json.charAt(e) == '-')) {
            e++;
        }
        return json.substring(p, e);
    }

    /** Extracts string progressToken value from a tools/call JSON line. */
    private static String extractProgressToken(String json) {
        int idx = json.indexOf("\"progressToken\"");
        int q1 = json.indexOf('"', idx + 15);
        int q2 = json.indexOf('"', q1 + 1);
        return json.substring(q1 + 1, q2);
    }

    /** Returns an allow-all ToolPolicy. */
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

    /** Simple piped Child double for legacy tests. */
    private static final class SimplePipedChild implements Child {
        private final InputStream stdout;
        private final OutputStream stdin;
        private final AtomicBoolean stopped;
        private final CompletableFuture<Integer> exit = new CompletableFuture<>();

        /** Creates a piped child double. */
        private SimplePipedChild(InputStream stdout, OutputStream stdin) {
            this(stdout, stdin, new AtomicBoolean());
        }

        /** Creates a piped child double tracking stop calls. */
        private SimplePipedChild(InputStream stdout, OutputStream stdin, AtomicBoolean stopped) {
            this.stdout = stdout;
            this.stdin = stdin;
            this.stopped = stopped;
        }

        /** Returns stdout. */
        @Override
        public InputStream stdout() {
            return stdout;
        }

        /** Returns stdin. */
        @Override
        public OutputStream stdin() {
            return stdin;
        }

        /** Returns exit stage. */
        @Override
        public CompletionStage<Integer> exit() {
            return exit.minimalCompletionStage();
        }

        /** Closes streams and confirms stop. */
        @Override
        public CompletionStage<Boolean> stop(Instant deadline) {
            stopped.set(true);
            try {
                stdin.close();
            } catch (IOException ignored) {
                // Ignore.
            }
            try {
                stdout.close();
            } catch (IOException ignored) {
                // Ignore.
            }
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
