package io.github.izuloom.korda.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import io.github.izuloom.korda.mcp.server.internal.Dispatch;
import io.github.izuloom.korda.mcp.server.internal.Registry;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests MS03, MS12, and MS13: canary secret redaction, 4-per-alias / 8-per-principal / 32-total
 * concurrency ceilings with BUSY refusal and zero permit leak, and exact 14-byte vs 13-byte raw
 * argument span preservation plus post-dispatch revocation suppression.
 */
class DispatchQuotaAndSpanTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    private final ExecutorService executor = Executors.newFixedThreadPool(8);

    /** Stops the test executor cleanly after each test. */
    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    /** Verifies MS03: valid echo, omitted required arg BAD_INPUT with 0 dispatch, incompatible structured output -32603, and canary redaction. */
    @Test
    void validationErrorsStructuredViolationsAndCanaryRedaction() throws Exception {
        Clock clock = Clock.systemUTC();
        Identity user = new Identity("d1", "u1", Set.of("call"), 1L, clock.instant().plusSeconds(300));
        Registry registry = new Registry(allowAll(), executor, clock);
        AtomicInteger starts = new AtomicInteger();
        String canary = "SECRET_CANARY_TOKEN_987654";

        ToolDef echo = new ToolDef(
                new ToolKey("server", "echo", ECHO_VERSION), "Echo", ECHO_SCHEMA, Optional.of(ECHO_SCHEMA), true);
        registry.registerTool(echo, inv -> {
            starts.incrementAndGet();
            if (inv.request().argumentsJson().contains("boom")) {
                throw new RuntimeException("Exploded with " + canary);
            }
            if (inv.request().argumentsJson().contains("bad")) {
                return completedCall(new ToolResult(
                        Outcome.SUCCESS,
                        List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                        Optional.of("{\"text\":\"toolong\"}"),
                        Optional.empty()));
            }
            return completedCall(new ToolResult(
                    Outcome.SUCCESS,
                    List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                    Optional.of("{\"text\":\"ok\"}"),
                    Optional.empty()));
        });

        // 1. Valid call -> SUCCESS.
        Dispatch.ToolDispatchOutcome ok = registry.dispatch()
                .invokeTool(user, "echo", "{\"text\":\"ok\"}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Dispatch.ToolDispatchOutcome.OutcomeKind.TOOL_RESULT, ok.kind());
        assertEquals(1, starts.get());

        // 2. Omitted required argument -> BAD_INPUT tool error and ZERO handler dispatch.
        Dispatch.ToolDispatchOutcome missingArg = registry.dispatch()
                .invokeTool(user, "echo", "{}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Dispatch.ToolDispatchOutcome.OutcomeKind.BOUNDED_TOOL_ERROR, missingArg.kind());
        assertEquals("BAD_INPUT", missingArg.safeCode());
        assertEquals(1, starts.get());

        // 3. Incompatible structured output -> -32603.
        Dispatch.ToolDispatchOutcome badOut = registry.dispatch()
                .invokeTool(user, "echo", "{\"text\":\"bad\"}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Dispatch.ToolDispatchOutcome.OutcomeKind.PROTOCOL_ERROR, badOut.kind());
        assertEquals(-32603, badOut.jsonRpcErrorCode());

        // 4. Handler throws with canary secret -> sanitized error without canary.
        Dispatch.ToolDispatchOutcome boom = registry.dispatch()
                .invokeTool(user, "echo", "{\"text\":\"boom\"}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Dispatch.ToolDispatchOutcome.OutcomeKind.BOUNDED_TOOL_ERROR, boom.kind());
        assertFalse(boom.safeCode().contains(canary));
    }

    /** Verifies MS12: 4-per-alias, 8-per-principal, and 32-server caps independently return BUSY and release cleanly. */
    @Test
    void concurrencyQuotasFourPerAliasEightPerPrincipalThirtyTwoTotal() throws Exception {
        Clock clock = Clock.systemUTC();
        Registry registry = new Registry(allowAll(), executor, clock);
        List<CompletableFuture<ToolResult>> gates = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicInteger started = new AtomicInteger();

        for (int i = 0; i < 9; i++) {
            String alias = "al_" + i;
            ToolDef def = new ToolDef(
                    new ToolKey("server", alias, ECHO_VERSION), "T", ECHO_SCHEMA, Optional.empty(), true);
            registry.registerTool(def, inv -> {
                started.incrementAndGet();
                CompletableFuture<ToolResult> gate = new CompletableFuture<>();
                gates.add(gate);
                return callOf(gate);
            });
        }

        List<Identity> principals = new ArrayList<>();
        for (int p = 0; p < 5; p++) {
            principals.add(new Identity("d1", "p_" + p, Set.of("call"), 1L, clock.instant().plusSeconds(300)));
        }

        List<CompletionStage<Dispatch.ToolDispatchOutcome>> active = new ArrayList<>();

        // 1. Fill al_0 with 4 calls from p_0 -> 5th returns BUSY without starting handler.
        for (int i = 0; i < 4; i++) {
            active.add(registry.dispatch().invokeTool(principals.get(0), "al_0", "{\"text\":\"ok\"}"));
        }
        awaitCount(started, 4);
        Dispatch.ToolDispatchOutcome fifthAlias = registry.dispatch()
                .invokeTool(principals.get(0), "al_0", "{\"text\":\"ok\"}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("BUSY", fifthAlias.safeCode());
        assertEquals(4, started.get());

        // 2. Fill al_1 with 4 more calls from p_0 -> reaches 8 per principal; calling al_2 as p_0 returns BUSY.
        for (int i = 0; i < 4; i++) {
            active.add(registry.dispatch().invokeTool(principals.get(0), "al_1", "{\"text\":\"ok\"}"));
        }
        awaitCount(started, 8);
        Dispatch.ToolDispatchOutcome ninthPrincipal = registry.dispatch()
                .invokeTool(principals.get(0), "al_2", "{\"text\":\"ok\"}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("BUSY", ninthPrincipal.safeCode());
        assertEquals(8, started.get());

        // 3. Fill principals 1, 2, 3 across al_2..al_7 (24 more calls) -> reaches 32 total.
        for (int p = 1; p <= 3; p++) {
            for (int a = 0; a < 2; a++) {
                String alias = "al_" + (2 * p + a);
                for (int c = 0; c < 4; c++) {
                    active.add(registry.dispatch().invokeTool(principals.get(p), alias, "{\"text\":\"ok\"}"));
                }
            }
        }
        awaitCount(started, 32);
        assertEquals(32, registry.dispatch().activeTotalCount());

        // 4. Attempt al_8 as principal 4 -> 33rd total returns BUSY without starting handler.
        Dispatch.ToolDispatchOutcome thirtyThird = registry.dispatch()
                .invokeTool(principals.get(4), "al_8", "{\"text\":\"ok\"}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("BUSY", thirtyThird.safeCode());
        assertEquals(32, started.get());

        // 5. Release all 32 calls -> active count returns to 0 and fresh permits can be acquired.
        ToolResult ok = new ToolResult(
                Outcome.SUCCESS, List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                Optional.empty(), Optional.empty());
        synchronized (gates) {
            for (CompletableFuture<ToolResult> g : gates) {
                g.complete(ok);
            }
        }
        for (CompletionStage<Dispatch.ToolDispatchOutcome> st : active) {
            assertEquals(Dispatch.ToolDispatchOutcome.OutcomeKind.TOOL_RESULT,
                    st.toCompletableFuture().get(5, TimeUnit.SECONDS).kind());
        }
        assertEquals(0, registry.dispatch().activeTotalCount());
    }

    /** Verifies MS13: handler receives exact 14-byte {@code {"text": "ok"}} and 13-byte {@code {"text":"ok"}} raw argument spans over stdio. */
    @Test
    void rawArgumentSpansPreservedAndPostDispatchRevocationSuppressed() throws Exception {
        Clock clock = Clock.systemUTC();
        Identity user = new Identity("d1", "u1", Set.of("call"), 1L, clock.instant().plusSeconds(300));
        AtomicBoolean visible = new AtomicBoolean(true);
        ToolPolicy policy = new ToolPolicy() {
            /** Reflects mutable visibility toggle. */
            @Override
            public boolean visible(Identity identity, ToolKey key) {
                return visible.get();
            }

            /** Authorizes while visible. */
            @Override
            public CompletionStage<Decision> authorize(Invocation invocation) {
                return CompletableFuture.completedFuture(visible.get() ? Decision.ALLOW : Decision.DENY);
            }
        };

        List<Integer> observedByteLengths = java.util.Collections.synchronizedList(new ArrayList<>());
        List<String> observedSpans = java.util.Collections.synchronizedList(new ArrayList<>());
        McpServerBuilder builder = new McpServerBuilder(policy, executor, clock);
        ToolDef echo = new ToolDef(
                new ToolKey("server", "echo", ECHO_VERSION), "Echo", ECHO_SCHEMA, Optional.empty(), true);
        builder.tool(echo, inv -> {
            String raw = inv.request().argumentsJson();
            observedSpans.add(raw);
            observedByteLengths.add(raw.getBytes(StandardCharsets.UTF_8).length);
            return completedCall(new ToolResult(
                    Outcome.SUCCESS,
                    List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                    Optional.empty(),
                    Optional.empty()));
        });

        PipedInputStream sIn = new PipedInputStream(65_536);
        PipedOutputStream cOut = new PipedOutputStream(sIn);
        PipedInputStream cIn = new PipedInputStream(65_536);
        PipedOutputStream sOut = new PipedOutputStream(cIn);

        RunningServer server = builder.serve(Profile.MODERN_20260728, user, sIn, sOut);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(cIn, StandardCharsets.UTF_8))) {
            // 14-byte span {"text": "ok"} under string ID "7".
            String req14 = "{\"jsonrpc\":\"2.0\",\"id\":\"7\",\"method\":\"tools/call\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}},\"name\":\"echo\",\"arguments\":{\"text\": \"ok\"}}}\n";
            cOut.write(req14.getBytes(StandardCharsets.UTF_8));
            cOut.flush();
            String resp1 = br.readLine();
            assertTrue(resp1 != null && resp1.contains("\"id\":\"7\"") && resp1.contains("\"text\":\"ok\""));

            // 13-byte span {"text":"ok"} under integer ID 7.
            String req13 = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}},\"name\":\"echo\",\"arguments\":{\"text\":\"ok\"}}}\n";
            cOut.write(req13.getBytes(StandardCharsets.UTF_8));
            cOut.flush();
            String resp2 = br.readLine();
            assertTrue(resp2 != null && resp2.contains("\"id\":7") && resp2.contains("\"text\":\"ok\""));

            assertEquals(List.of("{\"text\": \"ok\"}", "{\"text\":\"ok\"}"), observedSpans);
            assertEquals(List.of(14, 13), observedByteLengths);
        } finally {
            cOut.close();
            server.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        }

        // MS13 post-dispatch revocation suppresses disclosure without repeating effect.
        Registry revRegistry = new Registry(policy, executor, clock);
        visible.set(true);
        CountDownLatch inHandler = new CountDownLatch(1);
        CompletableFuture<ToolResult> release = new CompletableFuture<>();
        AtomicInteger revCalls = new AtomicInteger();
        revRegistry.registerTool(echo, inv -> {
            revCalls.incrementAndGet();
            inHandler.countDown();
            return callOf(release);
        });
        CompletionStage<Dispatch.ToolDispatchOutcome> paused =
                revRegistry.dispatch().invokeTool(user, "echo", "{\"text\": \"ok\"}");
        assertTrue(inHandler.await(5, TimeUnit.SECONDS));
        visible.set(false);
        release.complete(new ToolResult(
                Outcome.SUCCESS, List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                Optional.empty(), Optional.empty()));
        Dispatch.ToolDispatchOutcome suppressed = paused.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Dispatch.ToolDispatchOutcome.OutcomeKind.PROTOCOL_ERROR, suppressed.kind());
        assertEquals(-32603, suppressed.jsonRpcErrorCode());
        assertEquals(1, revCalls.get());
    }

    /** Waits until an atomic counter reaches {@code target}. */
    private static void awaitCount(AtomicInteger counter, int target) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            if (counter.get() >= target) {
                return;
            }
            Thread.sleep(5);
        }
        assertEquals(target, counter.get());
    }

    /** Returns an immediately completed ToolCall. */
    private static ToolCall completedCall(ToolResult res) {
        return callOf(CompletableFuture.completedFuture(res));
    }

    /** Wraps a future into a minimal ToolCall. */
    private static ToolCall callOf(CompletableFuture<ToolResult> future) {
        return new ToolCall() {
            /** Returns result stage. */
            @Override
            public CompletionStage<ToolResult> result() {
                return future.minimalCompletionStage();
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

            /** Returns cancel status. */
            @Override
            public CompletionStage<CancelStatus> cancel() {
                return CompletableFuture.completedFuture(
                        future.isDone() ? CancelStatus.ALREADY_TERMINAL : CancelStatus.REQUESTED);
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
