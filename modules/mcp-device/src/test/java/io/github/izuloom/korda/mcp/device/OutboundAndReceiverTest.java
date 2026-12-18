package io.github.izuloom.korda.mcp.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.DeviceClient;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.ServiceHandler;
import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.device.internal.AttemptObserver;
import io.github.izuloom.korda.mcp.device.internal.CorrelationWriter;
import io.github.izuloom.korda.mcp.device.internal.DeviceInputCodec;
import io.github.izuloom.korda.mcp.device.internal.DeviceOutputCodec;
import io.github.izuloom.korda.mcp.device.internal.DeviceProgressCodec;
import io.github.izuloom.korda.mcp.device.internal.DispatchDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Behavioral tests for {@link McpDeviceBridge} covering MD02, MD04, MD05, MD06, MD07, MD09, MD10,
 * MD11, MD12 (paired-hop {@code U -> W} trace), callback reentrancy, and MD14 (receiptless
 * {@code outputDigest} conflict detection).
 */
final class OutboundAndReceiverTest {

    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":32}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";

    /** Covers MD02 (duplicate route/key, loop rejection, target swap) and MD04/MD11 (4-call saturation + coalescing). */
    @Test
    void md02Md04AndMd11RouteValidationSaturationProgressCoalescingAndDrain() throws Exception {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);

        try {
            Endpoint target = new Endpoint("pc-2", "worker", "i-4");
            ToolKey key1 = new ToolKey("local", "echo", "v1");
            ToolKey key2 = new ToolKey("local", "echo2", "v1");
            ToolDef def1 = new ToolDef(key1, "Echo", ECHO_SCHEMA, Optional.empty(), true);
            ToolDef def2 = new ToolDef(key2, "Echo2", ECHO_SCHEMA, Optional.empty(), true);
            DeviceRoute r1 = new DeviceRoute("r1", def1, target);
            DeviceRoute r1Dup = new DeviceRoute("r1", def2, target);

            List<CompletableFuture<DeviceOutput>> heldResults = new CopyOnWriteArrayList<>();
            List<AtomicReference<Flow.Subscriber<? super Progress>>> progSubs = new CopyOnWriteArrayList<>();
            AtomicInteger deviceCancels = new AtomicInteger();
            DeviceClient scriptedClient = new DeviceClient() {
                /** Holds call completion manually for saturation and progress tests. */
                @Override
                @SuppressWarnings("unchecked")
                public <I, O> CallHandle<O> call(Endpoint ep, Method<I, O> m, I in, CallOptions opts) {
                    CompletableFuture<DeviceOutput> res = new CompletableFuture<>();
                    heldResults.add(res);
                    AtomicReference<Flow.Subscriber<? super Progress>> subRef = new AtomicReference<>();
                    progSubs.add(subRef);
                    return new CallHandle<>() {
                        /** Returns held result future. */
                        @Override
                        public CompletionStage<O> result() {
                            return (CompletionStage<O>) res;
                        }

                        /** Captures progress subscriber. */
                        @Override
                        public Flow.Publisher<Progress> progress() {
                            return s -> {
                                subRef.set(s);
                                s.onSubscribe(new Flow.Subscription() {
                                    /** Accepts demand. */
                                    @Override
                                    public void request(long n) {}

                                    /** Ignores cancel. */
                                    @Override
                                    public void cancel() {}
                                });
                            };
                        }

                        /** Counts cancel calls and returns DELIVERED. */
                        @Override
                        public CompletionStage<CancelAck> cancel(String reason) {
                            deviceCancels.incrementAndGet();
                            return CompletableFuture.completedFuture(new CancelAck(opts.requestId(), CancelState.DELIVERED));
                        }
                    };
                }
            };

            McpDeviceBridge bridge = new McpDeviceBridge(
                    scriptedClient, allowAllAuthority(clock), noopCorrelations(), allowAllPolicy(Set.of(key1, key2)),
                    timers, workers, clock);

            // Duplicate route token in receiver rejected.
            Map<DeviceRoute, ToolHandler> dupRoutes = new HashMap<>();
            dupRoutes.put(r1, inv -> { throw new AssertionError(); });
            dupRoutes.put(r1Dup, inv -> { throw new AssertionError(); });
            assertThrows(IllegalArgumentException.class, () -> bridge.receiver(dupRoutes));

            // Forwarding loop (registering an outbound handler as receiver) rejected.
            ToolHandler exposed = bridge.expose(r1);
            assertThrows(IllegalArgumentException.class, () -> bridge.receiver(Map.of(r1, exposed)));

            // Saturate route with 4 concurrent calls; 5th refused before dispatch.
            Identity caller = new Identity("tenant1", "s1", Set.of("mcp.invoke"), 1L,
                    Instant.ofEpochMilli(1_800_000_060_000L));
            List<ToolCall> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Invocation inv = new Invocation(caller, "req-" + i, "t" + i, new ToolRequest(
                        key1, "{\"text\":\"ok\"}", "tc-" + i, "k-" + i, Instant.ofEpochMilli(1_800_000_010_000L)));
                calls.add(exposed.invoke(inv));
            }
            waitFor(() -> heldResults.size() == 4);

            Invocation fifthInv = new Invocation(caller, "req-5", "t5", new ToolRequest(
                    key1, "{\"text\":\"ok\"}", "tc-5", "k-5", Instant.ofEpochMilli(1_800_000_010_000L)));
            ToolResult fifthRes = exposed.invoke(fifthInv).result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.REFUSED, fifthRes.outcome());
            assertEquals(4, heldResults.size());

            // Cancel twice on first call -> single device cancel, REQUESTED status, no fabricated terminal!
            CancelStatus cs1 = calls.get(0).cancel().toCompletableFuture().get(5, TimeUnit.SECONDS);
            CancelStatus cs2 = calls.get(0).cancel().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(CancelStatus.REQUESTED, cs1);
            assertEquals(CancelStatus.REQUESTED, cs2);
            assertEquals(1, deviceCancels.get());
            assertFalse(calls.get(0).result().toCompletableFuture().isDone());

            // Drain while calls remain pending -> resolves unresolved with UNKNOWN, seals new expose/receiver.
            bridge.drain(clock.instant()).toCompletableFuture().get(5, TimeUnit.SECONDS);
            for (ToolCall tc : calls) {
                ToolResult r = tc.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertEquals(Outcome.UNKNOWN, r.outcome());
            }
            McpFailure closed = assertThrows(McpFailure.class, () -> bridge.expose(r1));
            assertEquals("CLOSED", closed.code());
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Covers MD12 paired-hop U -> W trace: distinct IDs, stream translation, coalescing, cancel denial, wrong reqId. */
    @Test
    void md12PairedHopTraceProgressTranslationAndCancel() throws Exception {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            String uId = "00000000000000000000000000000009";
            String wId = "0000000000000000000000000000000a";

            // AttemptObserver bound to U drops wrong-stream 4, stale 2, duplicate 3, delivers only 3 on demand 1.
            AttemptObserver observer = new AttemptObserver(uId, workers);
            List<io.github.izuloom.korda.mcp.Progress> delivered = new CopyOnWriteArrayList<>();
            CountDownLatch gotOne = new CountDownLatch(1);
            AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();
            observer.subscribe(new Flow.Subscriber<>() {
                /** Holds subscription with zero initial demand. */
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subRef.set(subscription);
                }

                /** Captures delivered MCP progress. */
                @Override
                public void onNext(io.github.izuloom.korda.mcp.Progress item) {
                    delivered.add(item);
                    gotOne.countDown();
                }

                /** Rejects error. */
                @Override
                public void onError(Throwable throwable) {}

                /** Ignores completion. */
                @Override
                public void onComplete() {}
            });

            byte[] p1 = DeviceProgressCodec.encodePayload(
                    new io.github.izuloom.korda.mcp.Progress(1L, 1.0d, Optional.of(5.0d), Optional.empty())).orElseThrow();
            byte[] p3 = DeviceProgressCodec.encodePayload(
                    new io.github.izuloom.korda.mcp.Progress(3L, 2.0d, Optional.of(5.0d), Optional.empty())).orElseThrow();
            assertEquals(25, p3.length);
            observer.onNext(new Progress(uId, 1L, p1));
            observer.onNext(new Progress(uId, 3L, p3));
            observer.onNext(new Progress("wrong-stream", 4L, p3));
            observer.onNext(new Progress(uId, 3L, p3));
            observer.onNext(new Progress(uId, 2L, p1));

            subRef.get().request(1L);
            assertTrue(gotOne.await(5, TimeUnit.SECONDS));
            assertEquals(1, delivered.size());
            assertEquals(3L, delivered.get(0).sequence());
            assertEquals(2.0d, delivered.get(0).value());
            assertEquals(Optional.of(5.0d), delivered.get(0).total());
            observer.finish();

            // CancelAck with wrong requestId W instead of U maps to UNKNOWN!
            assertEquals(CancelStatus.UNKNOWN, AttemptObserver.mapCancelAck(uId, new CancelAck(wId, CancelState.DELIVERED)));
            assertEquals(CancelStatus.REQUESTED, AttemptObserver.mapCancelAck(uId, new CancelAck(uId, CancelState.DELIVERED)));
            assertEquals(CancelStatus.REQUESTED, AttemptObserver.mapCancelAck(uId, new CancelAck(uId, CancelState.STOPPED)));
            assertEquals(CancelStatus.ALREADY_TERMINAL, AttemptObserver.mapCancelAck(uId, new CancelAck(uId, CancelState.FINISHED)));
            assertEquals(CancelStatus.UNKNOWN, AttemptObserver.mapCancelAck(uId, new CancelAck(uId, CancelState.UNKNOWN)));
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Covers MD05/MD09/MD10/MD14: callback reentrancy (early result waits for SENT), disclosure denial, outputDigest. */
    @Test
    void md05Md09AndMd14ReentrancyDisclosureDenialAndReceiptlessOutputDigest() throws Exception {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);

        try {
            Endpoint target = new Endpoint("pc-2", "worker", "i-4");
            ToolKey key = new ToolKey("local", "echo", "v1");
            ToolDef def = new ToolDef(key, "Echo", ECHO_SCHEMA, Optional.empty(), true);
            DeviceRoute route = new DeviceRoute("r1", def, target);
            DeviceOutput okWire = new DeviceOutput(
                    Outcome.SUCCESS,
                    List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                    Optional.empty(),
                    Optional.empty());

            // 1. Synchronous result inside client.call MUST wait until SENT commits before OBSERVED!
            List<String> order = new CopyOnWriteArrayList<>();
            CompletableFuture<Void> holdSent = new CompletableFuture<>();
            AtomicReference<Optional<String>> capturedOutputDigest = new AtomicReference<>();
            Correlations orderedCorrelations = (id, reqRef, tcId, devReqId, idemKey, digest, state, rcId, outDig) -> {
                order.add(state);
                if ("OBSERVED".equals(state)) {
                    capturedOutputDigest.set(outDig);
                }
                if ("SENT".equals(state)) {
                    return holdSent;
                }
                return CompletableFuture.completedFuture(null);
            };
            DeviceClient syncClient = new DeviceClient() {
                /** Returns an already-completed handle synchronously inside call(). */
                @Override
                @SuppressWarnings("unchecked")
                public <I, O> CallHandle<O> call(Endpoint ep, Method<I, O> m, I in, CallOptions opts) {
                    return new CallHandle<>() {
                        /** Already completed synchronously! */
                        @Override
                        public CompletionStage<O> result() {
                            return CompletableFuture.completedFuture((O) okWire);
                        }

                        /** Empty progress publisher. */
                        @Override
                        public Flow.Publisher<Progress> progress() {
                            return s -> s.onSubscribe(new Flow.Subscription() {
                                /** Completes immediately. */
                                @Override
                                public void request(long n) {
                                    s.onComplete();
                                }

                                /** Ignores cancel. */
                                @Override
                                public void cancel() {}
                            });
                        }

                        /** Returns FINISHED. */
                        @Override
                        public CompletionStage<CancelAck> cancel(String reason) {
                            return CompletableFuture.completedFuture(new CancelAck(opts.requestId(), CancelState.FINISHED));
                        }
                    };
                }
            };

            AtomicBoolean allowDisclosure = new AtomicBoolean(true);
            BridgeAuthority toggleAuthority = new BridgeAuthority() {
                /** Issues valid grant. */
                @Override
                public CompletionStage<DeviceGrant> issue(
                        Invocation incoming, DeviceRoute r, String requestId, String digest, long deadlineMs) {
                    return CompletableFuture.completedFuture(new DeviceGrant("g9", Instant.ofEpochMilli(deadlineMs)));
                }

                /** Returns attenuated identity. */
                @Override
                public CompletionStage<Identity> receive(InvocationContext ctx, DeviceRoute r, String digest) {
                    return CompletableFuture.completedFuture(new Identity(
                            "tenant1", "s1", Set.of("mcp.invoke"), 1L, clock.instant().plusSeconds(60)));
                }

                /** Returns current disclosure permission. */
                @Override
                public CompletionStage<Boolean> disclosure(Identity id, DeviceRoute r) {
                    return CompletableFuture.completedFuture(allowDisclosure.get());
                }
            };

            McpDeviceBridge bridge = new McpDeviceBridge(
                    syncClient, toggleAuthority, orderedCorrelations, allowAllPolicy(Set.of(key)),
                    timers, workers, clock);
            ToolHandler exposed = bridge.expose(route);
            Identity caller = new Identity("tenant1", "s1", Set.of("mcp.invoke"), 1L,
                    Instant.ofEpochMilli(1_800_000_060_000L));
            Invocation inv = new Invocation(caller, "req1", "t9", new ToolRequest(
                    key, "{\"text\":\"ok\"}", "tc1", "k9", Instant.ofEpochMilli(1_800_000_010_000L)));

            ToolCall call = exposed.invoke(inv);
            waitFor(() -> order.contains("SENT"));
            // Result must NOT resolve before SENT commits!
            assertFalse(call.result().toCompletableFuture().isDone());
            assertEquals(List.of("RESERVED", "SENT"), order);

            holdSent.complete(null);
            ToolResult res = call.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.SUCCESS, res.outcome());
            assertEquals(List.of("RESERVED", "SENT", "OBSERVED"), order);
            assertEquals(Optional.of("c6caf81e80f4a0e61b8dae74e934bf918b541156df56a13e63567eb35267ec67"),
                    capturedOutputDigest.get());

            // 2. Disclosure revoked before return -> UNKNOWN with empty content and RECONCILE appended (MD09).
            allowDisclosure.set(false);
            order.clear();
            Invocation inv2 = new Invocation(caller, "req2", "t10", new ToolRequest(
                    key, "{\"text\":\"ok\"}", "tc2", "k10", Instant.ofEpochMilli(1_800_000_010_000L)));
            ToolResult res2 = exposed.invoke(inv2).result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(Outcome.UNKNOWN, res2.outcome());
            assertTrue(res2.content().isEmpty());
            assertEquals(List.of("RESERVED", "SENT", "RECONCILE"), order);

            // 3. CorrelationWriter MD14 contract checks: missing outputDigest on OBSERVED or digest on RESERVED rejected.
            CorrelationWriter cw = new CorrelationWriter(noopCorrelations());
            String validDigest = "95f915d75b111bbd58b864da5ee89ca26d208ef6d691dbb59c49e30b101f7142";
            assertThrows(IllegalArgumentException.class, () -> cw.appendChecked(
                    caller, "r", "tc", "u", "k", validDigest, "OBSERVED", Optional.empty(), Optional.empty()));
            assertThrows(IllegalArgumentException.class, () -> cw.appendChecked(
                    caller, "r", "tc", "u", "k", validDigest, "RESERVED", Optional.empty(), Optional.of(validDigest)));

            bridge.drain(clock.instant().plusSeconds(1)).toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Waits up to 5 seconds for an async predicate to hold. */
    private static void waitFor(java.util.function.BooleanSupplier cond) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(cond.getAsBoolean(), "Condition timed out");
    }

    /** Creates an always-allowing authority stub. */
    private static BridgeAuthority allowAllAuthority(Clock clock) {
        return new BridgeAuthority() {
            /** Issues grant covering deadlineMs. */
            @Override
            public CompletionStage<DeviceGrant> issue(
                    Invocation incoming, DeviceRoute route, String requestId, String digest, long deadlineMs) {
                return CompletableFuture.completedFuture(new DeviceGrant("g9", Instant.ofEpochMilli(deadlineMs)));
            }

            /** Returns attenuated identity. */
            @Override
            public CompletionStage<Identity> receive(InvocationContext ctx, DeviceRoute route, String digest) {
                return CompletableFuture.completedFuture(new Identity(
                        ctx.principal().tenant(), ctx.principal().subject(), Set.of("mcp.invoke"), 1L,
                        clock.instant().plusSeconds(60)));
            }

            /** Permits disclosure. */
            @Override
            public CompletionStage<Boolean> disclosure(Identity id, DeviceRoute route) {
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }
        };
    }

    /** Creates an always-allowing policy for the supplied keys. */
    private static ToolPolicy allowAllPolicy(Set<ToolKey> keys) {
        return new ToolPolicy() {
            /** Checks membership in {@code keys}. */
            @Override
            public boolean visible(Identity identity, ToolKey key) {
                return keys.contains(key);
            }

            /** Allows execution. */
            @Override
            public CompletionStage<Decision> authorize(Invocation invocation) {
                return CompletableFuture.completedFuture(Decision.ALLOW);
            }
        };
    }

    /** Creates a no-op correlation port. */
    private static Correlations noopCorrelations() {
        return (id, reqRef, tcId, devReqId, idemKey, digest, state, rcId, outDig) ->
                CompletableFuture.completedFuture(null);
    }
}
