package io.github.izuloom.korda.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolResult;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests MS06 and E3 golden transcripts across modern and legacy stdio endpoints: exact ID type
 * preservation (integer 0, string "7", integer 7), malformed JSON (-32700), batch refusal (-32600),
 * explicit null arguments (-32602), unknown method (-32601), notification silence, and builder reuse.
 */
class StdioBoundaryTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    private static final int[] EXPECTED_BYTES = {213, 198, 150, 67, 100, 94};
    private static final String[] EXPECTED_SHA = {
            "cbb739b78f4bf761c111eafaf107746915ffa2326152a87af87d465327ac3bea",
            "a6c3180bf4eefd1b51d6ef58cc550dac801e4691d647b1e9a80df6f00c5dbc27",
            "ebe18b73d06a6be074b9fa1d96421a1d99eefeef9fd8d7dfedfb5d9fa114fed3",
            "450e643eb7e4b12bdbc1751b4260b4d00fff686b36f67d6bbea0b22c897bed56",
            "b733e765f377fb7513d2e15d1149b3a3be689ed28e9e27ad81c1b90682319f68",
            "7318480eed2926411d3c8d188521563cf9850413954f7e6763d862c806569d14"
    };

    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    /** Stops the test executor cleanly after each test. */
    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    /** Verifies MS06 modern stdio preflight boundaries, exact ID preservation, and E3 transcript replay. */
    @Test
    void modernStdioTranscriptAndPreflightBoundaries() throws Exception {
        List<String> golden = loadGoldenLines();
        Clock clock = Clock.systemUTC();
        Identity user = new Identity("d1", "u1", Set.of("call"), 1L, clock.instant().plusSeconds(300));
        McpServerBuilder builder = new McpServerBuilder(allowAll(), executor, clock);
        AtomicInteger handlerCalls = new AtomicInteger();
        ToolDef echo = new ToolDef(
                new ToolKey("server", "echo", ECHO_VERSION), "Echo", ECHO_SCHEMA, Optional.empty(), true);
        builder.tool(echo, inv -> {
            handlerCalls.incrementAndGet();
            return completedEcho();
        });

        PipedInputStream sIn = new PipedInputStream(65_536);
        PipedOutputStream cOut = new PipedOutputStream(sIn);
        PipedInputStream cIn = new PipedInputStream(65_536);
        PipedOutputStream sOut = new PipedOutputStream(cIn);

        RunningServer server = builder.serve(Profile.MODERN_20260728, user, sIn, sOut);
        // Reusing builder throws IllegalStateException.
        assertThrows(IllegalStateException.class,
                () -> builder.serve(Profile.MODERN_20260728, user, new PipedInputStream(), new PipedOutputStream()));

        try (BufferedReader br = new BufferedReader(new InputStreamReader(cIn, StandardCharsets.UTF_8))) {
            // 1. tools/list with integer ID 0 -> preserves integer 0.
            writeLine(cOut, "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"tools/list\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}");
            String r0 = br.readLine();
            assertTrue(r0 != null && r0.contains("\"id\":0") && r0.contains("\"name\":\"echo\""));

            // 2. Golden line 1 (string ID "7" valid echo).
            writeLine(cOut, golden.get(0));
            String r1 = br.readLine();
            assertTrue(r1 != null && r1.contains("\"id\":\"7\"") && r1.contains("\"text\":\"ok\""));
            assertEquals(1, handlerCalls.get());

            // 3. Invalid 5-char text with integer ID 7 -> bounded tool error, zero additional handler calls.
            writeLine(cOut, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}},\"name\":\"echo\",\"arguments\":{\"text\":\"12345\"}}}");
            String r2 = br.readLine();
            assertTrue(r2 != null && r2.contains("\"id\":7") && r2.contains("\"isError\":true"));
            assertEquals(1, handlerCalls.get());

            // 4. Explicit null arguments with integer ID 8 -> -32602 at preflight.
            writeLine(cOut, "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}},\"name\":\"echo\",\"arguments\":null}}");
            String r3 = br.readLine();
            assertTrue(r3 != null && r3.contains("\"id\":8") && r3.contains("-32602"));
            assertEquals(1, handlerCalls.get());

            // 5. Unknown tool "none" with integer ID 9 -> sanitized -32602.
            writeLine(cOut, "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}},\"name\":\"none\",\"arguments\":{}}}");
            String r4 = br.readLine();
            assertTrue(r4 != null && r4.contains("\"id\":9") && r4.contains("-32602"));

            // 6. Malformed JSON -> -32700, JSON-RPC batch -> -32600, unknown method -> -32601.
            writeLine(cOut, "{bad json");
            assertTrue(br.readLine().contains("-32700"));
            writeLine(cOut, "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}]");
            assertTrue(br.readLine().contains("-32600"));
            writeLine(cOut, "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"bogus/method\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}");
            assertTrue(br.readLine().contains("-32601"));

            // 7. Notification produces zero replies (verified by following with an id-bearing request).
            writeLine(cOut, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{}}");
            writeLine(cOut, "{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"tools/list\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}");
            String afterNotif = br.readLine();
            assertTrue(afterNotif != null && afterNotif.contains("\"id\":13"));
            assertEquals(1, handlerCalls.get());
        } finally {
            cOut.close();
            server.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    /** Verifies legacy stdio golden transcript lines 3-5, wrong initialize version refusal, and explicit null arguments. */
    @Test
    void legacyStdioTranscriptAndVersionEnforcement() throws Exception {
        List<String> golden = loadGoldenLines();
        Clock clock = Clock.systemUTC();
        Identity user = new Identity("d1", "u1", Set.of("call"), 1L, clock.instant().plusSeconds(300));
        McpServerBuilder builder = new McpServerBuilder(allowAll(), executor, clock);
        AtomicInteger handlerCalls = new AtomicInteger();
        ToolDef echo = new ToolDef(
                new ToolKey("server", "echo", ECHO_VERSION), "Echo", ECHO_SCHEMA, Optional.empty(), true);
        builder.tool(echo, inv -> {
            handlerCalls.incrementAndGet();
            return completedEcho();
        });

        PipedInputStream sIn = new PipedInputStream(65_536);
        PipedOutputStream cOut = new PipedOutputStream(sIn);
        PipedInputStream cIn = new PipedInputStream(65_536);
        PipedOutputStream sOut = new PipedOutputStream(cIn);

        RunningServer server = builder.serve(Profile.LEGACY_20251125, user, sIn, sOut);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(cIn, StandardCharsets.UTF_8))) {
            // Wrong protocol version rejected at preflight before SDK dispatch.
            writeLine(cOut, "{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
                    + "\"clientInfo\":{\"name\":\"peer\",\"version\":\"1\"}}}");
            assertTrue(br.readLine().contains("-32602"));

            // Golden line 3 (initialize 2025-11-25), line 4 (initialized), line 5 (echo call string "7").
            writeLine(cOut, golden.get(2));
            String initResp = br.readLine();
            assertTrue(initResp != null && initResp.contains("\"protocolVersion\":\"2025-11-25\""));
            writeLine(cOut, golden.get(3));
            writeLine(cOut, golden.get(4));
            String callResp = br.readLine();
            assertTrue(callResp != null && callResp.contains("\"id\":\"7\"") && callResp.contains("\"text\":\"ok\""));
            assertEquals(1, handlerCalls.get());

            // Explicit null arguments -> -32602 at preflight.
            writeLine(cOut, "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"echo\",\"arguments\":null}}");
            assertTrue(br.readLine().contains("-32602"));
            assertEquals(1, handlerCalls.get());
        } finally {
            cOut.close();
            server.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    /** Loads and verifies all 6 golden echo.jsonl line lengths and SHA-256 digests. */
    private static List<String> loadGoldenLines() throws Exception {
        try (InputStream in = StdioBoundaryTest.class.getResourceAsStream("/mcp/protocol/echo.jsonl")) {
            assertNotNull(in, "Missing /mcp/protocol/echo.jsonl");
            List<String> lines = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    lines.add(line);
                }
            }
            assertEquals(6, lines.size());
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (int i = 0; i < 6; i++) {
                byte[] withLf = (lines.get(i) + "\n").getBytes(StandardCharsets.UTF_8);
                assertEquals(EXPECTED_BYTES[i], withLf.length);
                assertEquals(EXPECTED_SHA[i], HexFormat.of().formatHex(sha.digest(withLf)));
            }
            return lines;
        }
    }

    /** Writes a single LF-terminated JSON line. */
    private static void writeLine(PipedOutputStream out, String line) throws Exception {
        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** Returns a completed echo ToolCall. */
    private static ToolCall completedEcho() {
        ToolResult res = new ToolResult(
                Outcome.SUCCESS, List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                Optional.empty(), Optional.empty());
        return new ToolCall() {
            /** Returns result stage. */
            @Override
            public CompletionStage<ToolResult> result() {
                return CompletableFuture.completedFuture(res).minimalCompletionStage();
            }

            /** Returns empty progress publisher. */
            @Override
            public Flow.Publisher<Progress> progress() {
                return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                    /** Completes on positive demand. */
                    @Override
                    public void request(long n) {
                        if (n <= 0) {
                            subscriber.onError(new IllegalArgumentException());
                        } else {
                            subscriber.onComplete();
                        }
                    }

                    /** Ignores cancel. */
                    @Override
                    public void cancel() {}
                });
            }

            /** Reports ALREADY_TERMINAL. */
            @Override
            public CompletionStage<CancelStatus> cancel() {
                return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL);
            }
        };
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
}
