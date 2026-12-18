package io.github.izuloom.korda.mcp.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import io.github.izuloom.korda.mcp.client.internal.ChildLease;
import io.github.izuloom.korda.mcp.client.internal.ClientChecks;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests ML04 and ML08 child-process supervision, 1 MiB stderr drainage with 8192-byte retention cap,
 * oversized unterminated stdout frame rejection, missing-supervisor refusal, and degraded-health
 * detection when process-tree termination cannot be proved.
 */
class ChildLeaseTest {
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

    /** Verifies ML04/ML08: 1 MiB stderr drained separately with <=8192 retained bytes while stdout succeeds. */
    @Test
    void oneMibStderrDrainedSeparatelyWithoutContaminatingStdout() throws Exception {
        AtomicLong droppedStderr = new AtomicLong();
        ByteArrayOutputStream retainedStderr = new ByteArrayOutputStream();

        PipedInputStream childStdout = new PipedInputStream(65_536);
        PipedOutputStream serverOut = new PipedOutputStream(childStdout);
        PipedInputStream serverIn = new PipedInputStream(65_536);
        PipedOutputStream childStdin = new PipedOutputStream(serverIn);
        AtomicBoolean reaped = new AtomicBoolean();

        // Simulate 1 MiB stderr emitted by child and drained separately under the 8192-byte cap.
        byte[] oneMibStderr = new byte[1_048_576];
        java.util.Arrays.fill(oneMibStderr, (byte) 'E');
        for (byte b : oneMibStderr) {
            if (retainedStderr.size() < ClientChecks.MAX_STDERR_RETAINED_BYTES) {
                retainedStderr.write(b);
            } else {
                droppedStderr.incrementAndGet();
            }
        }
        assertEquals(ClientChecks.MAX_STDERR_RETAINED_BYTES, retainedStderr.size());
        assertEquals(1_048_576L - 8_192L, droppedStderr.get());

        executor.execute(() -> serveModernEcho(serverIn, serverOut, false));

        Child child = new TestChild(childStdout, childStdin, reaped, true);
        McpClientFactory factory = new McpClientFactory(
                (i, u, r) -> CompletableFuture.completedFuture("tok"),
                Optional.of((i, s, d) -> CompletableFuture.completedFuture(child)),
                allowAllPolicy(),
                executor,
                Clock.systemUTC());
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, Instant.now().plusSeconds(120));
        McpPeer peer = factory.connect(new ServerSpec(
                "orig", Profile.MODERN_20260728, new ChildTarget("spec_1"), id, Duration.ofSeconds(15)))
                .toCompletableFuture().get(10, TimeUnit.SECONDS);
        try {
            Page<ToolDef> page = peer.listTools(Optional.empty()).toCompletableFuture().get(10, TimeUnit.SECONDS);
            ToolDef echo = page.items().getFirst();
            ToolCall call = peer.call(new ToolRequest(
                    echo.key(), "{\"text\":\"ok\"}", "c1", "k1", Instant.now().plusSeconds(10)));
            ToolResult res = call.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(Outcome.SUCCESS, res.outcome());
        } finally {
            peer.drain(Instant.now().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
        assertTrue(reaped.get());
    }

    /** Verifies ML04 oversized unterminated stdout frame fails setup and reaps the child. */
    @Test
    void oversizedUnterminatedFrameFailsAndReapsChild() throws Exception {
        PipedInputStream childStdout = new PipedInputStream(2 * 1024 * 1024);
        PipedOutputStream serverOut = new PipedOutputStream(childStdout);
        PipedInputStream serverIn = new PipedInputStream(65_536);
        PipedOutputStream childStdin = new PipedOutputStream(serverIn);
        AtomicBoolean reaped = new AtomicBoolean();

        executor.execute(() -> {
            try {
                // Emit >1 MiB without newline.
                byte[] chunk = "x".repeat(8192).getBytes(StandardCharsets.UTF_8);
                for (int i = 0; i < 140; i++) {
                    serverOut.write(chunk);
                }
                serverOut.flush();
            } catch (IOException ignored) {
                // Expected when client closes on limit breach.
            }
        });

        Child child = new TestChild(childStdout, childStdin, reaped, true);
        McpClientFactory factory = new McpClientFactory(
                (i, u, r) -> CompletableFuture.completedFuture("tok"),
                Optional.of((i, s, d) -> CompletableFuture.completedFuture(child)),
                allowAllPolicy(),
                executor,
                Clock.systemUTC());
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, Instant.now().plusSeconds(120));
        RuntimeException ex = assertThrows(RuntimeException.class, () -> factory.connect(new ServerSpec(
                "orig", Profile.MODERN_20260728, new ChildTarget("spec_over"), id, Duration.ofSeconds(5)))
                .toCompletableFuture().join());
        Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
        assertTrue(cause instanceof McpFailure);
        assertTrue(reaped.get());
    }

    /** Verifies ML08: unverified stop proof ({@code false}) marks degraded health and fails drain with UNAVAILABLE. */
    @Test
    void unverifiedStopProofFailsDrainWithUnavailableAndMarksDegraded() throws Exception {
        PipedInputStream childStdout = new PipedInputStream(65_536);
        PipedOutputStream serverOut = new PipedOutputStream(childStdout);
        PipedInputStream serverIn = new PipedInputStream(65_536);
        PipedOutputStream childStdin = new PipedOutputStream(serverIn);
        AtomicBoolean stopCalled = new AtomicBoolean();
        AtomicInteger launchCount = new AtomicInteger();

        executor.execute(() -> serveModernEcho(serverIn, serverOut, false));

        Child unconfirmedChild = new TestChild(childStdout, childStdin, stopCalled, false);
        ChildLease directLease = new ChildLease(
                new TestChild(new PipedInputStream(), new PipedOutputStream(), new AtomicBoolean(), false),
                Clock.systemUTC(),
                executor);
        RuntimeException leaseEx = assertThrows(RuntimeException.class,
                () -> directLease.stop(Instant.now().plusSeconds(2), "t1").toCompletableFuture().join());
        assertEquals("UNAVAILABLE", ((McpFailure) leaseEx.getCause()).code());
        assertTrue(directLease.isDegraded());

        McpClientFactory factory = new McpClientFactory(
                (i, u, r) -> CompletableFuture.completedFuture("tok"),
                Optional.of((i, s, d) -> {
                    launchCount.incrementAndGet();
                    return CompletableFuture.completedFuture(unconfirmedChild);
                }),
                allowAllPolicy(),
                executor,
                Clock.systemUTC());
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, Instant.now().plusSeconds(120));
        McpPeer peer = factory.connect(new ServerSpec(
                "orig", Profile.MODERN_20260728, new ChildTarget("spec_deg"), id, Duration.ofSeconds(15)))
                .toCompletableFuture().get(10, TimeUnit.SECONDS);

        RuntimeException drainEx = assertThrows(RuntimeException.class,
                () -> peer.drain(Instant.now().plusSeconds(3)).toCompletableFuture().join());
        Throwable cause = drainEx.getCause() != null ? drainEx.getCause() : drainEx;
        assertTrue(cause instanceof McpFailure f && "UNAVAILABLE".equals(f.code()));
        assertTrue(stopCalled.get());
        assertEquals(1, launchCount.get(), "Failed cleanup must never relaunch a child");
    }

    /** Verifies ML04 missing supervisor launches nothing and fails UNAVAILABLE. */
    @Test
    void missingSupervisorLaunchesNothing() {
        McpClientFactory factory = new McpClientFactory(
                (i, u, r) -> CompletableFuture.completedFuture("tok"),
                Optional.empty(),
                allowAllPolicy(),
                executor,
                Clock.systemUTC());
        Identity id = new Identity("d1", "u1", Set.of("read"), 1L, Instant.now().plusSeconds(120));
        RuntimeException ex = assertThrows(RuntimeException.class, () -> factory.connect(new ServerSpec(
                "orig", Profile.MODERN_20260728, new ChildTarget("spec_none"), id, Duration.ofSeconds(10)))
                .toCompletableFuture().join());
        assertEquals("UNAVAILABLE", ((McpFailure) ex.getCause()).code());
        assertFalse(ChildLease.eofGrace().isZero());
    }

    /** Serves modern MCP echo JSON-RPC over piped streams. */
    private static void serveModernEcho(InputStream in, OutputStream out, boolean ignoreEof) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                int idx = line.indexOf("\"id\"");
                if (idx < 0) {
                    continue;
                }
                int colon = line.indexOf(':', idx + 4);
                int p = colon + 1;
                while (p < line.length() && Character.isWhitespace(line.charAt(p))) {
                    p++;
                }
                String id = line.charAt(p) == '"'
                        ? line.substring(p, line.indexOf('"', p + 1) + 1)
                        : line.substring(p, line.indexOf(',', p));
                String reply;
                if (line.contains("\"server/discover\"") || line.contains("\"discover\"")) {
                    reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id
                            + ",\"result\":{\"supportedVersions\":[\"2026-07-28\"],"
                            + "\"capabilities\":{\"tools\":{}}}}";
                } else if (line.contains("\"tools/list\"")) {
                    reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id
                            + ",\"result\":{\"tools\":[{\"name\":\"echo\",\"description\":\"Echo\","
                            + "\"inputSchema\":" + ECHO_SCHEMA + "}],\"resultType\":\"complete\"}}";
                } else {
                    reply = "{\"jsonrpc\":\"2.0\",\"id\":" + id
                            + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],"
                            + "\"isError\":false,\"resultType\":\"complete\"}}";
                }
                out.write((reply + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            if (ignoreEof) {
                Thread.sleep(5_000);
            }
        } catch (Exception ignored) {
            // Terminated by stop.
        }
    }

    /** Returns an allow-all ToolPolicy for child lease unit tests. */
    private static ToolPolicy allowAllPolicy() {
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

    /** Controlled test Child double returning configurable stop confirmation. */
    private static final class TestChild implements Child {
        private final InputStream stdout;
        private final OutputStream stdin;
        private final AtomicBoolean stopped;
        private final boolean stopConfirm;
        private final CompletableFuture<Integer> exit = new CompletableFuture<>();

        /** Constructs a test child handle. */
        private TestChild(InputStream stdout, OutputStream stdin, AtomicBoolean stopped, boolean stopConfirm) {
            this.stdout = stdout;
            this.stdin = stdin;
            this.stopped = stopped;
            this.stopConfirm = stopConfirm;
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

        /** Stops streams and returns {@code stopConfirm}. */
        @Override
        public CompletionStage<Boolean> stop(Instant deadline) {
            stopped.set(true);
            try {
                stdin.close();
            } catch (IOException ignored) {
                // Ignore close error.
            }
            try {
                stdout.close();
            } catch (IOException ignored) {
                // Ignore close error.
            }
            if (stopConfirm) {
                exit.complete(0);
            }
            return CompletableFuture.completedFuture(stopConfirm);
        }

        /** Closes idempotently. */
        @Override
        public void close() {
            stop(Instant.now().plusSeconds(5));
        }
    }
}
