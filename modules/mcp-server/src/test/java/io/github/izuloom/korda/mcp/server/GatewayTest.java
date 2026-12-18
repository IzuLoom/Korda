package io.github.izuloom.korda.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.server.internal.Dispatch;
import java.time.Clock;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests MS05 and MS10: gateway aliasing of equal upstream tool names under distinct aliases,
 * collision rejection, held-lease unregistration, replacement survival on stale close, and
 * output validation before disclosure.
 */
class GatewayTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    /** Stops the test executor cleanly after each test. */
    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    /** Verifies MS05 & MS10: two equal upstream names under distinct aliases, collision rejection, held lease, and replacement survival. */
    @Test
    void aliasRewritingCollisionRejectionAndReplacementSurvival() throws Exception {
        Clock clock = Clock.systemUTC();
        Identity user = new Identity("d1", "u1", Set.of("call"), 1L, clock.instant().plusSeconds(300));
        McpServerBuilder builder = new McpServerBuilder(allowAll(), executor, clock);
        McpGateway gateway = new McpGateway(builder);

        ToolDef upA = new ToolDef(new ToolKey("origin_a", "echo", ECHO_VERSION), "A", ECHO_SCHEMA, Optional.empty(), true);
        ToolDef upB = new ToolDef(new ToolKey("origin_b", "echo", ECHO_VERSION), "B", ECHO_SCHEMA, Optional.empty(), true);

        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<ToolResult> heldResult = new CompletableFuture<>();
        AtomicReference<ToolKey> observedKeyA = new AtomicReference<>();
        AtomicInteger callsA = new AtomicInteger();

        Registration regA = gateway.expose("alias_a", upA, inv -> {
            callsA.incrementAndGet();
            observedKeyA.set(inv.request().key());
            entered.countDown();
            return callOf(heldResult);
        });
        Registration regB = gateway.expose("alias_b", upB, inv ->
                callOf(CompletableFuture.completedFuture(new ToolResult(
                        Outcome.SUCCESS,
                        List.of(new Block("text", "{\"type\":\"text\",\"text\":\"fromB\"}")),
                        Optional.empty(),
                        Optional.empty()))));

        // Duplicate alias collision throws IAE and preserves existing binding.
        assertThrows(IllegalArgumentException.class, () -> gateway.expose("alias_a", upB, inv -> {
            throw new AssertionError("Should not replace");
        }));

        // Start a held call on alias_a.
        CompletionStage<Dispatch.ToolDispatchOutcome> inFlight =
                builder.registry().dispatch().invokeTool(user, "alias_a", "{\"text\":\"ok\"}");
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertEquals(upA.key(), observedKeyA.get(), "Gateway must rewrite only alias back to pinned upstream key");

        // Unregister twice: first true, second false.
        assertTrue(regA.unregister());
        assertFalse(regA.unregister());

        // Register a replacement under the same alias_a, then close stale regA -> replacement MUST survive!
        AtomicInteger replacementCalls = new AtomicInteger();
        Registration replacement = gateway.expose("alias_a", upB, inv -> {
            replacementCalls.incrementAndGet();
            assertEquals(upB.key(), inv.request().key());
            return callOf(CompletableFuture.completedFuture(new ToolResult(
                    Outcome.SUCCESS,
                    List.of(new Block("text", "{\"type\":\"text\",\"text\":\"v2\"}")),
                    Optional.empty(),
                    Optional.empty())));
        });
        regA.close();

        // Dispatching alias_a invokes the replacement handler with upB's key.
        Dispatch.ToolDispatchOutcome repOut = builder.registry().dispatch()
                .invokeTool(user, "alias_a", "{\"text\":\"ok\"}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Dispatch.ToolDispatchOutcome.OutcomeKind.TOOL_RESULT, repOut.kind());
        assertEquals(1, replacementCalls.get());

        // Release original held call.
        heldResult.complete(new ToolResult(
                Outcome.SUCCESS,
                List.of(new Block("text", "{\"type\":\"text\",\"text\":\"v1\"}")),
                Optional.empty(),
                Optional.empty()));
        Dispatch.ToolDispatchOutcome oldOut = inFlight.toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Dispatch.ToolDispatchOutcome.OutcomeKind.TOOL_RESULT, oldOut.kind());
        assertEquals(1, callsA.get());

        // Malicious upstream output violating declared output schema is rejected with -32603.
        ToolDef strictOut = new ToolDef(
                new ToolKey("origin_c", "strict", "v1"), "Strict", ECHO_SCHEMA, Optional.of(ECHO_SCHEMA), true);
        gateway.expose("strict_alias", strictOut, inv -> callOf(CompletableFuture.completedFuture(new ToolResult(
                Outcome.SUCCESS,
                List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                Optional.of("{\"text\":\"too_long_malicious\"}"),
                Optional.empty()))));
        Dispatch.ToolDispatchOutcome badOut = builder.registry().dispatch()
                .invokeTool(user, "strict_alias", "{\"text\":\"ok\"}").toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(Dispatch.ToolDispatchOutcome.OutcomeKind.PROTOCOL_ERROR, badOut.kind());
        assertEquals(-32603, badOut.jsonRpcErrorCode());

        assertTrue(replacement.unregister());
        assertTrue(regB.unregister());
    }

    /** Wraps a CompletableFuture result into a minimal ToolCall. */
    private static ToolCall callOf(CompletableFuture<ToolResult> future) {
        return new ToolCall() {
            /** Returns the result stage. */
            @Override
            public CompletionStage<ToolResult> result() {
                return future.minimalCompletionStage();
            }

            /** Returns an empty progress publisher. */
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

            /** Returns ALREADY_TERMINAL if done, else REQUESTED. */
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
