package io.github.izuloom.korda.signalr.internal.runtime.session;

import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.allowAllAccess;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.decodeMessages;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.userIdentity;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubException;
import io.github.izuloom.korda.signalr.HubIdentity;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Tests for RUN-04 (ASCII target folding, mode/arity errors, VOID vs explicit null, silent notifications),
 * RUN-05 (parallelism lanes, FIFO queue saturation, duplicate live ID), RUN-06 (exact error table,
 * safe {@link HubException} limit, zero canary leaks), and RUN-14 (pre-bind authorization, identity
 * refresh, and post-binding revision change denial).
 */
final class HubSessionDispatchAndAuthTest {

    /**
     * RUN-04: Exercises ASCII-folded lookup, unknown target, mode mismatches, missing/extra arguments,
     * void action vs explicit null method result, and zero completions for ID-less notifications even on error.
     *
     * @param protocol JSON or MessagePack
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void run04TargetFoldingModesNullVsVoidAndSilentNotifications(HubProtocol protocol) {
        AtomicInteger notifyHits = new AtomicInteger();
        EndpointDescriptor ep = new EndpointDescriptor(
                "/rpc",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "echonullable",
                        TargetRegistration.method(
                                "EchoNullable",
                                a -> a.next(HubCodecs.nullable(HubCodecs.text())),
                                HubCodecs.nullable(HubCodecs.text()),
                                (_, opt) -> CompletableFuture.completedStage(opt)),
                        "doaction",
                        TargetRegistration.action(
                                "DoAction",
                                a -> a.next(HubCodecs.text()),
                                (_, _) -> {
                                    notifyHits.incrementAndGet();
                                    return CompletableFuture.completedStage(null);
                                }),
                        "numbers",
                        TargetRegistration.stream(
                                "Numbers",
                                _ -> Boolean.TRUE,
                                HubCodecs.int32(),
                                (_, _) -> sub -> {
                                    sub.onSubscribe(new Flow.Subscription() {
                                        /** Completes empty stream on first request. */
                                        @Override
                                        public void request(long n) {
                                            sub.onComplete();
                                        }

                                        /** No-op cancel for empty test stream. */
                                        @Override
                                        public void cancel() {}
                                    });
                                })));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c1",
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(protocol, 1);

        // 1. ASCII case-folded hit with explicit null -> Result(HubValue.Null.INSTANCE).
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("1"), "eChOnUlLaBlE", List.of(WireValue.of(HubValue.Null.INSTANCE)), List.of()));
        // 2. Void action -> VoidResult (distinct from Result(Null)).
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("2"), "DOACTION", List.of(WireValue.of(new HubValue.Text("ok"))), List.of()));
        // 3. Unknown target -> Unknown hub method.
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("3"), "Missing", List.of(), List.of()));
        // 4. Mode mismatch: unary call to stream target & stream call to unary target.
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("4"), "Numbers", List.of(), List.of()));
        fx.sendInbound(protocol, new WireMessage.StreamInvocation(
                Map.of(), "5", "DoAction", List.of(WireValue.of(new HubValue.Text("x"))), List.of()));
        // 5. Missing and surplus arguments -> Invalid hub arguments.
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("6"), "DoAction", List.of(), List.of()));
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("7"), "DoAction",
                List.of(WireValue.of(new HubValue.Text("a")), WireValue.of(new HubValue.Text("b"))), List.of()));
        // 6. ID-less notifications (valid, unknown target, bad args, mode mismatch) emit ZERO completions!
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.empty(), "DoAction", List.of(WireValue.of(new HubValue.Text("notify"))), List.of()));
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.empty(), "Missing", List.of(), List.of()));
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.empty(), "DoAction", List.of(), List.of()));
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.empty(), "Numbers", List.of(), List.of()));

        List<WireMessage> out = decodeMessages(protocol, fx.output.postHandshakePayloads());
        assertEquals(7, out.size(), "ID-less notifications must emit zero completions");
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "1", new WireMessage.Completion.Outcome.Result(WireValue.of(HubValue.Null.INSTANCE))),
                out.get(0));
        assertEquals(
                new WireMessage.Completion(Map.of(), "2", WireMessage.Completion.Outcome.VoidResult.INSTANCE),
                out.get(1));
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "3", new WireMessage.Completion.Outcome.Error(HubErrorMessages.UNKNOWN_TARGET)),
                out.get(2));
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "4", new WireMessage.Completion.Outcome.Error(HubErrorMessages.MODE_MISMATCH)),
                out.get(3));
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "5", new WireMessage.Completion.Outcome.Error(HubErrorMessages.MODE_MISMATCH)),
                out.get(4));
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "6", new WireMessage.Completion.Outcome.Error(HubErrorMessages.INVALID_ARGUMENTS)),
                out.get(5));
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "7", new WireMessage.Completion.Outcome.Error(HubErrorMessages.INVALID_ARGUMENTS)),
                out.get(6));
        assertEquals(2, notifyHits.get());

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
        assertEquals(0, fx.session.snapshot().activeTimers());
    }

    /**
     * RUN-05: Verifies ordinary parallelism=1 queues B behind blocked A while an output stream still runs,
     * duplicate live invocation ID fails newcomer only, parallelism=2 completes B before A, and filling
     * all 64 queued slots rejects the 65th with {@code Hub is busy.} while restoring credits after drain.
     */
    @Test
    void run05ParallelismQueueBoundsAndDuplicateLiveId() {
        List<CompletableFuture<String>> gates = new ArrayList<>();
        EndpointDescriptor ep = new EndpointDescriptor(
                "/lanes",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "gate",
                        TargetRegistration.method(
                                "Gate",
                                a -> a.next(HubCodecs.text()),
                                HubCodecs.text(),
                                (_, _) -> {
                                    CompletableFuture<String> cf = new CompletableFuture<>();
                                    gates.add(cf);
                                    return cf;
                                }),
                        "faststream",
                        TargetRegistration.stream(
                                "FastStream",
                                _ -> Boolean.TRUE,
                                HubCodecs.int32(),
                                (_, _) -> sub -> sub.onSubscribe(new Flow.Subscription() {
                                    private boolean sent;

                                    /** Emits 7 then completes immediately. */
                                    @Override
                                    public void request(long n) {
                                        if (!sent) {
                                            sent = true;
                                            sub.onNext(7);
                                            sub.onComplete();
                                        }
                                    }

                                    /** No-op cancel. */
                                    @Override
                                    public void cancel() {}
                                }))));

        // Parallelism = 1
        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c1",
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(HubProtocol.JSON, 1);

        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("A"), "Gate", List.of(WireValue.of(new HubValue.Text("a"))), List.of()));
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("B"), "Gate", List.of(WireValue.of(new HubValue.Text("b"))), List.of()));
        // Duplicate live ID "A" fails newcomer only; original "A" stays intact.
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("A"), "Gate", List.of(WireValue.of(new HubValue.Text("dup"))), List.of()));
        // Stream call runs independently while A holds the only ordinary permit and B waits!
        fx.sendInbound(HubProtocol.JSON, new WireMessage.StreamInvocation(
                Map.of(), "S1", "FastStream", List.of(), List.of()));

        assertEquals(1, gates.size(), "Only A may enter at parallelism 1");
        assertEquals(1, fx.session.snapshot().activeOrdinaryCalls());
        assertEquals(1, fx.session.snapshot().queuedOrdinaryCalls());

        List<WireMessage> midOut = decodeMessages(HubProtocol.JSON, fx.output.postHandshakePayloads());
        assertEquals(3, midOut.size());
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "A", new WireMessage.Completion.Outcome.Error(HubErrorMessages.IDENTIFIER_IN_USE)),
                midOut.get(0));
        assertInstanceOf(WireMessage.StreamItem.class, midOut.get(1));
        assertEquals(
                new WireMessage.Completion(Map.of(), "S1", WireMessage.Completion.Outcome.VoidResult.INSTANCE),
                midOut.get(2));

        // Fill remaining 63 FIFO queue slots (total queued = 64), then 65th must reject with Hub is busy.
        for (int i = 0; i < 63; i++) {
            fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                    Map.of(), Optional.of("Q-" + i), "Gate", List.of(WireValue.of(new HubValue.Text("q"))), List.of()));
        }
        assertEquals(HubSession.MAX_QUEUED_ORDINARY_CALLS, fx.session.snapshot().queuedOrdinaryCalls());
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("OVER"), "Gate", List.of(WireValue.of(new HubValue.Text("x"))), List.of()));

        List<WireMessage> afterOver = decodeMessages(HubProtocol.JSON, fx.output.postHandshakePayloads());
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "OVER", new WireMessage.Completion.Outcome.Error(HubErrorMessages.HUB_BUSY)),
                afterOver.getLast());

        // Drain all 65 queued/active calls and verify full credit & retained-bytes restoration!
        int idx = 0;
        while (idx < gates.size()) {
            gates.get(idx++).complete("ok-" + idx);
            fx.pump();
        }
        assertEquals(65, gates.size());
        assertEquals(0, fx.session.snapshot().activeOrdinaryCalls());
        assertEquals(0, fx.session.snapshot().queuedOrdinaryCalls());
        assertEquals(0, fx.session.snapshot().retainedInboundBytes());

        // Parallelism = 2 allows B to finish before A.
        gates.clear();
        ServerOptions par2 = new ServerOptions(
                Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(30),
                32_768, 2, 10, 100_000);
        SessionFixture fx2 = new SessionFixture(
                ep, par2, userIdentity("u1", Map.of()), "c2",
                TransportKind.WEBSOCKETS, false);
        fx2.completeHandshake(HubProtocol.JSON, 1);
        fx2.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("A"), "Gate", List.of(WireValue.of(new HubValue.Text("a"))), List.of()));
        fx2.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("B"), "Gate", List.of(WireValue.of(new HubValue.Text("b"))), List.of()));
        assertEquals(2, gates.size());
        gates.get(1).complete("B-first");
        fx2.pump();
        gates.get(0).complete("A-second");
        fx2.pump();
        List<WireMessage> parOut = decodeMessages(HubProtocol.JSON, fx2.output.postHandshakePayloads());
        assertEquals("B", ((WireMessage.Completion) parOut.get(0)).invocationId());
        assertEquals("A", ((WireMessage.Completion) parOut.get(1)).invocationId());

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx2.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
        fx2.pump();
    }

    /**
     * RUN-06: Tests null stage, null result, sync throw, async failure, output codec failure, unbindable
     * argument, approved safe {@link HubException} (<= 1,024 UTF-8 bytes), oversized {@link HubException}
     * (> 1,024 UTF-8 bytes), and zero canary string leakage.
     *
     * @param protocol JSON or MessagePack
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void run06ErrorMappingAndZeroCanaryLeakage(HubProtocol protocol) {
        String secretCanary = "TOP_SECRET_CANARY_TOKEN_999";
        String oversizedHubMsg = "x".repeat(1_025);

        EndpointDescriptor ep = new EndpointDescriptor(
                "/err",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "nullstage",
                        TargetRegistration.action("NullStage", _ -> Boolean.TRUE, (_, _) -> null),
                        "nullresult",
                        TargetRegistration.method(
                                "NullResult", _ -> Boolean.TRUE, HubCodecs.text(),
                                (_, _) -> CompletableFuture.completedStage(null)),
                        "syncthrow",
                        TargetRegistration.action("SyncThrow", _ -> Boolean.TRUE, (_, _) -> {
                            throw new IllegalStateException(secretCanary);
                        }),
                        "asyncfail",
                        TargetRegistration.action("AsyncFail", _ -> Boolean.TRUE,
                                (_, _) -> CompletableFuture.failedStage(new RuntimeException(secretCanary))),
                        "badcodec",
                        TargetRegistration.method(
                                "BadCodec",
                                _ -> Boolean.TRUE,
                                new io.github.izuloom.korda.signalr.HubCodec<String>() {
                                    /** Rejects decode. */
                                    @Override
                                    public String decode(HubValue value) {
                                        throw new IllegalArgumentException(secretCanary);
                                    }

                                    /** Throws secret canary during output encoding. */
                                    @Override
                                    public HubValue encode(String value) {
                                        throw new IllegalStateException(secretCanary);
                                    }
                                },
                                (_, _) -> CompletableFuture.completedStage("val")),
                        "safeerr",
                        TargetRegistration.action("SafeErr", _ -> Boolean.TRUE, (_, _) -> {
                            throw new HubException("test-denied");
                        }),
                        "toobighuberr",
                        TargetRegistration.action("TooBigHubErr", _ -> Boolean.TRUE, (_, _) -> {
                            throw new HubException(oversizedHubMsg);
                        })));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-err",
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(protocol, 1);

        String[] targets = {
            "NullStage", "NullResult", "SyncThrow", "AsyncFail", "BadCodec", "SafeErr", "TooBigHubErr"
        };
        for (int i = 0; i < targets.length; i++) {
            fx.sendInbound(protocol, new WireMessage.Invocation(
                    Map.of(), Optional.of("e" + i), targets[i], List.of(), List.of()));
        }

        List<WireMessage> out = decodeMessages(protocol, fx.output.postHandshakePayloads());
        assertEquals(targets.length, out.size());
        for (int i = 0; i < 5; i++) {
            WireMessage.Completion.Outcome.Error err = assertInstanceOf(
                    WireMessage.Completion.Outcome.Error.class, ((WireMessage.Completion) out.get(i)).outcome());
            assertEquals(HubErrorMessages.INVOCATION_FAILED, err.error());
            assertFalse(err.error().contains(secretCanary));
        }
        // Safe HubException forwarded verbatim.
        assertEquals(
                "test-denied",
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(5)).outcome()).error());
        // Oversized HubException (> 1,024 UTF-8 bytes) falls back to generic failure.
        assertEquals(
                HubErrorMessages.INVOCATION_FAILED,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(6)).outcome()).error());

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
    }

    /**
     * RUN-14: Verifies authorization runs BEFORE {@code Arguments.decode}, thrown policy denies cleanly,
     * queued invocations observe refreshed identity claims when started, identity revision change DURING
     * binding discards provisional uploads and denies without invoking the handler, and stale-epoch refresh
     * is ignored.
     */
    @Test
    void run14AuthorizationBeforeBindingRefreshAndRevisionRace() {
        AtomicInteger decodeCalls = new AtomicInteger();
        AtomicInteger handlerCalls = new AtomicInteger();
        List<String> observedScopes = new ArrayList<>();
        CompletableFuture<String> blockerGate = new CompletableFuture<>();
        AtomicBoolean throwPolicy = new AtomicBoolean(false);
        SessionFixture[] fxHolder = new SessionFixture[1];

        HubAccess policy = new HubAccess() {
            /** Allows all test connections. */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return true;
            }

            /** Requires scope "allow" and throws when {@code throwPolicy} is set. */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                if (throwPolicy.get()) {
                    throw new RuntimeException("policy-secret-boom");
                }
                if ("Block".equals(target)) {
                    return true;
                }
                return call.identity().claims().getOrDefault("scope", List.of()).contains("allow");
            }
        };

        EndpointDescriptor ep = new EndpointDescriptor(
                "/auth",
                policy,
                ValueChecks.noOpLifecycle(),
                false,
                true,
                false,
                Map.of(
                        "block",
                        TargetRegistration.method("Block", _ -> Boolean.TRUE, HubCodecs.text(), (_, _) -> blockerGate),
                        "protected",
                        TargetRegistration.method(
                                "Protected",
                                a -> {
                                    decodeCalls.incrementAndGet();
                                    return a.next(HubCodecs.text());
                                },
                                HubCodecs.text(),
                                (call, arg) -> {
                                    handlerCalls.incrementAndGet();
                                    observedScopes.add(String.join(
                                            ",", call.identity().claims().getOrDefault("scope", List.of())));
                                    return CompletableFuture.completedStage(arg);
                                }),
                        "racebind",
                        TargetRegistration.method(
                                "RaceBind",
                                a -> {
                                    // Trigger an identity refresh DURING argument binding!
                                    fxHolder[0].session.refresh(
                                            1L, userIdentity("u1", Map.of("scope", List.of("revoked"))));
                                    fxHolder[0].scheduler.pumpAll();
                                    return a.next(HubCodecs.text());
                                },
                                HubCodecs.text(),
                                (_, arg) -> {
                                    handlerCalls.incrementAndGet();
                                    return CompletableFuture.completedStage(arg);
                                })));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of("scope", List.of("none"))), "c-auth",
                TransportKind.WEBSOCKETS, false);
        fxHolder[0] = fx;
        fx.completeHandshake(HubProtocol.JSON, 1);

        // 1. Denied before codec execution -> decodeCalls stays 0!
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("1"), "Protected", List.of(WireValue.of(new HubValue.Text("x"))), List.of()));
        assertEquals(0, decodeCalls.get());
        assertEquals(0, handlerCalls.get());

        // 2. Thrown policy denies cleanly without calling codec.
        throwPolicy.set(true);
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("2"), "Protected", List.of(WireValue.of(new HubValue.Text("x"))), List.of()));
        assertEquals(0, decodeCalls.get());
        throwPolicy.set(false);

        // 3. Stale-epoch refresh has no effect.
        fx.session.refresh(999L, userIdentity("u1", Map.of("scope", List.of("allow"))));
        fx.pump();
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("3"), "Protected", List.of(WireValue.of(new HubValue.Text("x"))), List.of()));
        assertEquals(0, decodeCalls.get());

        // 4. Block ordinary slot, queue Protected, refresh identity with "allow", release Block -> Protected succeeds!
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("B"), "Block", List.of(), List.of()));
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("4"), "Protected", List.of(WireValue.of(new HubValue.Text("ok"))), List.of()));
        fx.session.refresh(1L, userIdentity("u1", Map.of("scope", List.of("allow"))));
        fx.pump();
        blockerGate.complete("unblocked");
        fx.pump();
        assertEquals(1, decodeCalls.get());
        assertEquals(1, handlerCalls.get());
        assertEquals(List.of("allow"), observedScopes);

        // 5. Identity revision changes DURING binding -> post-binding admission denies without invoking handler!
        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("5"), "RaceBind", List.of(WireValue.of(new HubValue.Text("race"))), List.of()));
        assertEquals(1, handlerCalls.get(), "Handler must NOT run when identity revision changed during binding");

        List<WireMessage> out = decodeMessages(HubProtocol.JSON, fx.output.postHandshakePayloads());
        assertEquals(HubErrorMessages.INVOCATION_DENIED,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(0)).outcome()).error());
        assertEquals(HubErrorMessages.INVOCATION_DENIED,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(1)).outcome()).error());
        assertEquals(HubErrorMessages.INVOCATION_DENIED,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(2)).outcome()).error());
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "4", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("ok")))),
                out.get(4));
        assertEquals(HubErrorMessages.INVOCATION_DENIED,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion) out.get(5)).outcome()).error());

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
    }
}
