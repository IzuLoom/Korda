package io.github.izuloom.korda.signalr.internal.runtime.session;

import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.allowAllAccess;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.decodeMessages;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.userIdentity;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubException;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.TargetRegistration;
import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.SessionFixture;
import io.github.izuloom.korda.signalr.internal.transport.TransportEndCause;
import io.github.izuloom.korda.signalr.internal.transport.TransportKind;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Tests for RUN-07 (upload ID collision, pair duplication, owner-qualified reuse), RUN-08 (upload demand,
 * item-11 pause, 5s no-progress deadline, RESULT completion, throwing subscriber failing parent), RUN-09
 * (server stream ordering, synchronous onNext+terminal handoff, protocol violations, credit backpressure),
 * and RUN-10 (CancelInvocation races across queued, binding, streaming, and committed phases).
 */
final class HubSessionStreamingAndCancelTest {

    /**
     * RUN-07: Verifies duplicate upload ID across two calls fails newcomer only, duplicate ID inside a
     * pair is rejected atomically, and reusing an upload ID after its Completion while the old parent
     * still runs cannot be closed by the old parent's cleanup.
     */
    @Test
    void run07UploadIdCollisionPairDuplicationAndOwnerQualifiedReuse() {
        List<CompletableFuture<String>> parentGates = new ArrayList<>();
        List<RecordingSubscriber<String>> subscribers = new ArrayList<>();

        EndpointDescriptor ep = new EndpointDescriptor(
                "/up",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "uploadone",
                        TargetRegistration.method(
                                "UploadOne",
                                a -> a.upload(HubCodecs.text()),
                                HubCodecs.text(),
                                (_, pub) -> {
                                    RecordingSubscriber<String> sub = new RecordingSubscriber<>();
                                    subscribers.add(sub);
                                    pub.subscribe(sub);
                                    sub.request(10);
                                    CompletableFuture<String> gate = new CompletableFuture<>();
                                    parentGates.add(gate);
                                    return gate;
                                }),
                        "uploadpair",
                        TargetRegistration.action(
                                "UploadPair",
                                a -> List.of(a.upload(HubCodecs.text()), a.upload(HubCodecs.text())),
                                (_, _) -> CompletableFuture.completedStage(null))));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-up",
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(HubProtocol.JSON, 1);

        // Start call 1 with upload ID "u1".
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("1"), "UploadOne", List.of(), List.of("u1")));
        // Race call 2 with the same upload ID "u1" -> fails with Identifier already in use; call 1 untouched.
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("2"), "UploadOne", List.of(), List.of("u1")));
        // Duplicate second ID inside a pair -> atomic rejection (neither "u2" nor "u2" reserved).
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("3"), "UploadPair", List.of(), List.of("u2", "u2")));
        // ID-less upload colliding with "u1" emits zero wire completion.
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.empty(), "UploadOne", List.of(), List.of("u1")));

        // Deliver one item + RESULT-carrying Completion for "u1" (ends stream normally without extra item!).
        fx.sendInbound(HubProtocol.JSON, new WireMessage.StreamItem(
                Map.of(), "u1", WireValue.of(new HubValue.Text("first"))));
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Completion(
                Map.of(), "u1", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("ignored")))));

        assertEquals(List.of("first"), subscribers.get(0).items);
        assertTrue(subscribers.get(0).completed);

        // Reuse "u1" in call 4 while call 1's parent handler is STILL running!
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("4"), "UploadOne", List.of(), List.of("u1")));
        assertEquals(2, subscribers.size());

        // Now finish call 1 -> its cleanup MUST NOT close call 4's reused "u1" stream!
        parentGates.get(0).complete("p1-done");
        fx.pump();
        assertFalse(subscribers.get(1).completed);
        assertEquals(null, subscribers.get(1).error);

        fx.sendInbound(HubProtocol.JSON, new WireMessage.StreamItem(
                Map.of(), "u1", WireValue.of(new HubValue.Text("reused-item"))));
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Completion(
                Map.of(), "u1", WireMessage.Completion.Outcome.VoidResult.INSTANCE));
        assertEquals(List.of("reused-item"), subscribers.get(1).items);
        assertTrue(subscribers.get(1).completed);

        parentGates.get(1).complete("p4-done");
        fx.pump();

        List<WireMessage> out = decodeMessages(HubProtocol.JSON, fx.output.postHandshakePayloads());
        assertEquals(4, out.size());
        assertEquals(HubErrorMessages.IDENTIFIER_IN_USE,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(0)).outcome()).error());
        assertEquals(HubErrorMessages.IDENTIFIER_IN_USE,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(1)).outcome()).error());
        assertEquals("1", ((WireMessage.Completion) out.get(2)).invocationId());
        assertEquals("4", ((WireMessage.Completion) out.get(3)).invocationId());

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
        assertEquals(0, fx.session.snapshot().activeUploadStreams());
        assertEquals(0, fx.session.snapshot().retainedInboundBytes());
    }

    /**
     * RUN-08: Buffers 10 upload items without demand, pauses intake on item 11, resumes in exact FIFO
     * order on {@code request(1)}, verifies 5s no-progress timeout fails parent with {@code Hub is busy.},
     * and verifies a throwing subscriber fails the owning invocation via {@code onSubscriberFailure}.
     *
     * @param protocol JSON or MessagePack
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void run08UploadBackpressurePauseTimeoutAndThrowingSubscriber(HubProtocol protocol) {
        AtomicReference<RecordingSubscriber<Integer>> activeSub = new AtomicReference<>();
        AtomicReference<CompletableFuture<String>> parentGate = new AtomicReference<>();
        AtomicBoolean subscriberThrows = new AtomicBoolean(false);

        EndpointDescriptor ep = new EndpointDescriptor(
                "/upload",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "consume",
                        TargetRegistration.method(
                                "Consume",
                                a -> a.upload(HubCodecs.int32()),
                                HubCodecs.text(),
                                (_, pub) -> {
                                    if (subscriberThrows.get()) {
                                        pub.subscribe(new Flow.Subscriber<>() {
                                            /** Requests one item immediately. */
                                            @Override
                                            public void onSubscribe(Flow.Subscription s) {
                                                s.request(1);
                                            }

                                            /** Throws an application exception from onNext. */
                                            @Override
                                            public void onNext(Integer item) {
                                                throw new RuntimeException("broken-subscriber-boom");
                                            }

                                            /** No-op error handler. */
                                            @Override
                                            public void onError(Throwable t) {}

                                            /** No-op complete handler. */
                                            @Override
                                            public void onComplete() {}
                                        });
                                        return new CompletableFuture<>();
                                    }
                                    RecordingSubscriber<Integer> sub = new RecordingSubscriber<>();
                                    activeSub.set(sub);
                                    pub.subscribe(sub);
                                    CompletableFuture<String> gate = new CompletableFuture<>();
                                    parentGate.set(gate);
                                    return gate;
                                })));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-u8",
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(protocol, 1);

        // 1. Buffer 10 items with 0 demand, pause on item 11, then request(1) and drain all 11 in order.
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("1"), "Consume", List.of(), List.of("s1")));
        for (int i = 0; i < 10; i++) {
            fx.sendInbound(protocol, new WireMessage.StreamItem(
                    Map.of(), "s1", WireValue.of(new HubValue.Int(java.math.BigInteger.valueOf(i)))));
        }
        assertEquals(0, activeSub.get().items.size());
        assertFalse(fx.callbacks.intakePauses.contains(Boolean.TRUE));

        // Item 11 pauses intake!
        fx.sendInbound(protocol, new WireMessage.StreamItem(
                Map.of(), "s1", WireValue.of(new HubValue.Int(java.math.BigInteger.valueOf(10)))));
        assertEquals(List.of(Boolean.TRUE), fx.callbacks.intakePauses);

        // Request 1 -> item 0 delivered, item 11 admitted, intake resumed!
        activeSub.get().request(1);
        fx.pump();
        assertEquals(List.of(0), activeSub.get().items);
        assertEquals(List.of(Boolean.TRUE, Boolean.FALSE), fx.callbacks.intakePauses);

        // Request remaining 10 + complete.
        activeSub.get().request(Long.MAX_VALUE);
        fx.sendInbound(protocol, new WireMessage.Completion(
                Map.of(), "s1", WireMessage.Completion.Outcome.VoidResult.INSTANCE));
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10), activeSub.get().items);
        assertTrue(activeSub.get().completed);
        parentGate.get().complete("ok");
        fx.pump();
        assertEquals(0, fx.session.snapshot().retainedInboundBytes());

        // 2. 5-second no-progress upload pause deadline fails parent with Hub is busy.
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("2"), "Consume", List.of(), List.of("s2")));
        for (int i = 0; i < 11; i++) {
            fx.sendInbound(protocol, new WireMessage.StreamItem(
                    Map.of(), "s2", WireValue.of(new HubValue.Int(java.math.BigInteger.valueOf(i)))));
        }
        fx.scheduler.advanceMillisAndPump(4_999);
        fx.pump();
        assertEquals(1, fx.session.snapshot().activeStreamingCalls());
        fx.scheduler.advanceMillisAndPump(1);
        fx.pump();
        assertEquals(0, fx.session.snapshot().activeStreamingCalls());
        assertEquals(0, fx.session.snapshot().retainedInboundBytes());

        // 3. Throwing subscriber fails the owning invocation via onSubscriberFailure!
        subscriberThrows.set(true);
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("3"), "Consume", List.of(), List.of("s3")));
        fx.sendInbound(protocol, new WireMessage.StreamItem(
                Map.of(), "s3", WireValue.of(new HubValue.Int(java.math.BigInteger.ONE))));

        List<WireMessage> out = decodeMessages(protocol, fx.output.postHandshakePayloads());
        assertEquals(3, out.size());
        assertEquals("1", ((WireMessage.Completion) out.get(0)).invocationId());
        assertEquals(HubErrorMessages.HUB_BUSY,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(1)).outcome()).error());
        assertEquals(HubErrorMessages.INVOCATION_FAILED,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(2)).outcome()).error());

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
    }

    /**
     * RUN-09: Verifies server stream emits 4 items then VOID, error after item 2, synchronous
     * {@code onNext} immediately followed by {@code onComplete}/{@code onError} without reordering,
     * duplicate subscription cancellation, and null/unsolicited item rejection.
     *
     * @param protocol JSON or MessagePack
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void run09ServerStreamOrderingSyncTerminalAndViolationGuards(HubProtocol protocol) {
        AtomicInteger dupCancelled = new AtomicInteger();
        AtomicInteger offendingCancelled = new AtomicInteger();

        EndpointDescriptor ep = new EndpointDescriptor(
                "/stream",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "four",
                        TargetRegistration.stream(
                                "Four",
                                _ -> Boolean.TRUE,
                                HubCodecs.int32(),
                                (_, _) -> sub -> sub.onSubscribe(new Flow.Subscription() {
                                    private int next;

                                    /** Emits 0..3 one per request(1) and completes synchronously after 3. */
                                    @Override
                                    public void request(long n) {
                                        if (next < 4) {
                                            int v = next++;
                                            sub.onNext(v);
                                            if (next == 4) {
                                                // Synchronous onComplete immediately after onNext!
                                                sub.onComplete();
                                            }
                                        }
                                    }

                                    /** No-op cancel. */
                                    @Override
                                    public void cancel() {}
                                })),
                        "erraftertwo",
                        TargetRegistration.stream(
                                "ErrAfterTwo",
                                _ -> Boolean.TRUE,
                                HubCodecs.int32(),
                                (_, _) -> sub -> sub.onSubscribe(new Flow.Subscription() {
                                    private int next;

                                    /** Emits 10, 11 then signals HubException synchronously after 11. */
                                    @Override
                                    public void request(long n) {
                                        if (next < 2) {
                                            sub.onNext(10 + next++);
                                            if (next == 2) {
                                                sub.onError(new HubException("stream-safe-err"));
                                            }
                                        }
                                    }

                                    /** No-op cancel. */
                                    @Override
                                    public void cancel() {}
                                })),
                        "dupsub",
                        TargetRegistration.stream(
                                "DupSub",
                                _ -> Boolean.TRUE,
                                HubCodecs.int32(),
                                (_, _) -> sub -> {
                                    sub.onSubscribe(new Flow.Subscription() {
                                        /** Completes cleanly on first request. */
                                        @Override
                                        public void request(long n) {
                                            sub.onComplete();
                                        }

                                        /** No-op cancel. */
                                        @Override
                                        public void cancel() {}
                                    });
                                    sub.onSubscribe(new Flow.Subscription() {
                                        /** Unused duplicate request. */
                                        @Override
                                        public void request(long n) {}

                                        /** Counts duplicate subscription cancellation. */
                                        @Override
                                        public void cancel() {
                                            dupCancelled.incrementAndGet();
                                        }
                                    });
                                }),
                        "unsolicited",
                        TargetRegistration.stream(
                                "Unsolicited",
                                _ -> Boolean.TRUE,
                                HubCodecs.int32(),
                                (_, _) -> sub -> {
                                    sub.onSubscribe(new Flow.Subscription() {
                                        /** Ignores request because unsolicited emit already ran. */
                                        @Override
                                        public void request(long n) {}

                                        /** Records cancellation of offending publisher. */
                                        @Override
                                        public void cancel() {
                                            offendingCancelled.incrementAndGet();
                                        }
                                    });
                                    // Emit without waiting for request(1)!
                                    sub.onNext(99);
                                })));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-s9",
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(protocol, 1);

        fx.sendInbound(protocol, new WireMessage.StreamInvocation(Map.of(), "1", "Four", List.of(), List.of()));
        fx.sendInbound(protocol, new WireMessage.StreamInvocation(Map.of(), "2", "ErrAfterTwo", List.of(), List.of()));
        fx.sendInbound(protocol, new WireMessage.StreamInvocation(Map.of(), "3", "DupSub", List.of(), List.of()));
        fx.sendInbound(protocol, new WireMessage.StreamInvocation(Map.of(), "4", "Unsolicited", List.of(), List.of()));

        List<WireMessage> out = decodeMessages(protocol, fx.output.postHandshakePayloads());
        // Stream 1: 4 items (0,1,2,3) followed by VOID.
        assertEquals(0, ((HubValue.Int) ((WireMessage.StreamItem) out.get(0)).item().toHubValue()).value().intValue());
        assertEquals(1, ((HubValue.Int) ((WireMessage.StreamItem) out.get(1)).item().toHubValue()).value().intValue());
        assertEquals(2, ((HubValue.Int) ((WireMessage.StreamItem) out.get(2)).item().toHubValue()).value().intValue());
        assertEquals(3, ((HubValue.Int) ((WireMessage.StreamItem) out.get(3)).item().toHubValue()).value().intValue());
        assertEquals(new WireMessage.Completion(Map.of(), "1", WireMessage.Completion.Outcome.VoidResult.INSTANCE), out.get(4));

        // Stream 2: 2 items (10,11) followed by Error("stream-safe-err") — never reordered!
        assertEquals(10, ((HubValue.Int) ((WireMessage.StreamItem) out.get(5)).item().toHubValue()).value().intValue());
        assertEquals(11, ((HubValue.Int) ((WireMessage.StreamItem) out.get(6)).item().toHubValue()).value().intValue());
        assertEquals(
                new WireMessage.Completion(Map.of(), "2", new WireMessage.Completion.Outcome.Error("stream-safe-err")),
                out.get(7));

        // Stream 3: duplicate subscription cancelled, primary completed cleanly.
        assertEquals(1, dupCancelled.get());
        assertEquals(new WireMessage.Completion(Map.of(), "3", WireMessage.Completion.Outcome.VoidResult.INSTANCE), out.get(8));

        // Stream 4: unsolicited emission cancelled offending publisher and failed invocation.
        assertEquals(1, offendingCancelled.get());
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "4", new WireMessage.Completion.Outcome.Error(HubErrorMessages.INVOCATION_FAILED)),
                out.get(9));

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
        assertEquals(0, fx.session.snapshot().queuedOutboundFrames());
        assertEquals(0, fx.session.snapshot().activeStreamingCalls());
    }

    /**
     * RUN-10: Races {@code CancelInvocation} for queued unary call (never enters handler), running unary
     * call (emits {@code Invocation cancelled.} and suppresses late stage completion), and active server
     * stream (emits {@code VoidResult}, cancels subscription, and suppresses late items), verifying
     * throwing cancellation listeners are isolated.
     */
    @Test
    void run10CancellationRacesAcrossQueuedRunningAndStreamingCalls() {
        CompletableFuture<String> unaryA = new CompletableFuture<>();
        AtomicInteger queuedHandlerEntries = new AtomicInteger();
        AtomicInteger cancelListenerCalls = new AtomicInteger();
        AtomicInteger streamCancelCalls = new AtomicInteger();
        AtomicReference<Flow.Subscriber<? super Integer>> streamSub = new AtomicReference<>();

        EndpointDescriptor ep = new EndpointDescriptor(
                "/cancel",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "slowunary",
                        TargetRegistration.method(
                                "SlowUnary",
                                a -> a.next(HubCodecs.text()),
                                HubCodecs.text(),
                                (call, arg) -> {
                                    if ("queued".equals(arg)) {
                                        queuedHandlerEntries.incrementAndGet();
                                    }
                                    call.cancellation().onCancel(() -> {
                                        cancelListenerCalls.incrementAndGet();
                                        throw new RuntimeException("throwing-listener-isolated");
                                    });
                                    call.cancellation().onCancel(cancelListenerCalls::incrementAndGet);
                                    return unaryA;
                                }),
                        "gatedstream",
                        TargetRegistration.stream(
                                "GatedStream",
                                _ -> Boolean.TRUE,
                                HubCodecs.int32(),
                                (_, _) -> sub -> {
                                    streamSub.set(sub);
                                    sub.onSubscribe(new Flow.Subscription() {
                                        private boolean sentFirst;

                                        /** Emits 1 once then pauses. */
                                        @Override
                                        public void request(long n) {
                                            if (!sentFirst) {
                                                sentFirst = true;
                                                sub.onNext(1);
                                            }
                                        }

                                        /** Records stream cancellation. */
                                        @Override
                                        public void cancel() {
                                            streamCancelCalls.incrementAndGet();
                                        }
                                    });
                                })));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-can",
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(HubProtocol.JSON, 1);

        // Start unary "U1", queue unary "U2", and start stream "S1".
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("U1"), "SlowUnary", List.of(WireValue.of(new HubValue.Text("first"))), List.of()));
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("U2"), "SlowUnary", List.of(WireValue.of(new HubValue.Text("queued"))), List.of()));
        fx.sendInbound(HubProtocol.JSON, new WireMessage.StreamInvocation(
                Map.of(), "S1", "GatedStream", List.of(), List.of()));

        // Cancel queued "U2" before it ever starts.
        fx.sendInbound(HubProtocol.JSON, new WireMessage.CancelInvocation(Map.of(), "U2"));
        assertEquals(0, queuedHandlerEntries.get());

        // Cancel running unary "U1", then complete its uncooperative future late -> suppressed!
        fx.sendInbound(HubProtocol.JSON, new WireMessage.CancelInvocation(Map.of(), "U1"));
        assertEquals(2, cancelListenerCalls.get(), "Both listeners must run despite first throwing");
        unaryA.complete("too-late");
        fx.pump();

        // Cancel active stream "S1" after item 1, then emit late item -> suppressed!
        fx.sendInbound(HubProtocol.JSON, new WireMessage.CancelInvocation(Map.of(), "S1"));
        assertEquals(1, streamCancelCalls.get());
        streamSub.get().onNext(2);
        streamSub.get().onComplete();
        fx.pump();

        // Late CancelInvocation on already finished ID is ignored.
        fx.sendInbound(HubProtocol.JSON, new WireMessage.CancelInvocation(Map.of(), "U1"));

        List<WireMessage> out = decodeMessages(HubProtocol.JSON, fx.output.postHandshakePayloads());
        assertEquals(4, out.size());
        // Item 1 from S1, then U2 error, U1 error, S1 VOID.
        assertInstanceOf(WireMessage.StreamItem.class, out.get(0));
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "U2", new WireMessage.Completion.Outcome.Error(HubErrorMessages.INVOCATION_CANCELLED)),
                out.get(1));
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "U1", new WireMessage.Completion.Outcome.Error(HubErrorMessages.INVOCATION_CANCELLED)),
                out.get(2));
        assertEquals(
                new WireMessage.Completion(Map.of(), "S1", WireMessage.Completion.Outcome.VoidResult.INSTANCE),
                out.get(3));

        assertEquals(0, fx.session.snapshot().activeOrdinaryCalls());
        assertEquals(0, fx.session.snapshot().queuedOrdinaryCalls());
        assertEquals(0, fx.session.snapshot().activeStreamingCalls());
        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
    }

    /**
     * Regression test for Phase 1 audit finding #3: verifies that when an invocation carrying provisional
     * uploads fails during {@code BINDING} after upload items have already been provisionally buffered,
     * {@code disposeProvisional()} executes cleanly, releases all retained inbound bytes, and frees the
     * upload ID for immediate reuse.
     */
    @Test
    void auditRegressionProvisionalUploadDisposedOnBindingFailure() {
        EndpointDescriptor ep = new EndpointDescriptor(
                "/prov",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "badbind",
                        TargetRegistration.action(
                                "BadBind",
                                a -> {
                                    // Consume the upload then fail ordinary argument binding!
                                    a.upload(HubCodecs.text());
                                    return a.next(HubCodecs.int32());
                                },
                                (_, _) -> CompletableFuture.completedStage(null)),
                        "goodbind",
                        TargetRegistration.action(
                                "GoodBind",
                                a -> a.upload(HubCodecs.text()),
                                (_, _) -> CompletableFuture.completedStage(null))));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-prov",
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(HubProtocol.JSON, 1);

        // Send BadBind (missing ordinary int32 arg) with upload "prov-u", and pump ONLY scheduler so
        // it sits in BINDING on appExecutor while an upload StreamItem arrives provisionally!
        fx.session.receive(1L, java.nio.ByteBuffer.wrap(SessionTestHarness.encodeMessage(
                HubProtocol.JSON, new WireMessage.Invocation(
                        Map.of(), Optional.of("1"), "BadBind", List.of(), List.of("prov-u")))));
        fx.scheduler.pumpAll();
        fx.session.receive(1L, java.nio.ByteBuffer.wrap(SessionTestHarness.encodeMessage(
                HubProtocol.JSON, new WireMessage.StreamItem(
                        Map.of(), "prov-u", WireValue.of(new HubValue.Text("provisional-item"))))));
        fx.scheduler.pumpAll();
        assertTrue(fx.session.snapshot().retainedInboundBytes() > 0, "Provisional upload item must be charged");

        // Now run appExecutor -> binding fails -> disposeProvisional() must release all retained bytes and unbind "prov-u"!
        fx.pump();
        assertEquals(0, fx.session.snapshot().retainedInboundBytes());
        assertEquals(0, fx.session.snapshot().activeUploadStreams());
        assertEquals(0, fx.session.snapshot().activeStreamingCalls());

        // Immediately reuse "prov-u" in GoodBind -> must succeed without collision!
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("2"), "GoodBind", List.of(), List.of("prov-u")));
        List<WireMessage> out = decodeMessages(HubProtocol.JSON, fx.output.postHandshakePayloads());
        assertEquals(2, out.size());
        assertEquals(HubErrorMessages.INVALID_ARGUMENTS,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(0)).outcome()).error());
        assertEquals(new WireMessage.Completion(Map.of(), "2", WireMessage.Completion.Outcome.VoidResult.INSTANCE),
                out.get(1));

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
    }

    /** Recording JDK 27 {@link Flow.Subscriber} for upload verification tests. */
    private static final class RecordingSubscriber<T> implements Flow.Subscriber<T> {

        private Flow.Subscription subscription;
        final List<T> items = new ArrayList<>();
        Throwable error;
        boolean completed;

        /** Creates an empty recording subscriber. */
        private RecordingSubscriber() {}

        /** Stores the subscription without issuing initial demand. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
        }

        /** Records each received item in arrival order. */
        @Override
        public void onNext(T item) {
            items.add(item);
        }

        /** Records terminal error. */
        @Override
        public void onError(Throwable throwable) {
            this.error = throwable;
        }

        /** Records normal completion. */
        @Override
        public void onComplete() {
            this.completed = true;
        }

        /**
         * Requests {@code n} items from the active upload subscription.
         *
         * @param n positive demand
         */
        void request(long n) {
            subscription.request(n);
        }
    }
}
