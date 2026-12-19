package io.github.izuloom.korda.signalr.internal.runtime.session;

import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.FAILURES;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.allowAllAccess;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.decodeMessages;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.encodeMessage;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.handshakeRequestBytes;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.userIdentity;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubLifecycle;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.binding.EndpointCatalog;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.TargetRegistration;
import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import io.github.izuloom.korda.signalr.internal.runtime.routing.HubDirectory;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.ManualClock;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.ManualExecutor;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.ManualScheduler;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.RecordingCallbacks;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.RecordingTransportOutput;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.SessionFixture;
import io.github.izuloom.korda.signalr.internal.transport.TerminalHandoff;
import io.github.izuloom.korda.signalr.internal.transport.TransportEndCause;
import io.github.izuloom.korda.signalr.internal.transport.TransportKind;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.internal.wire.json.JsonBodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.pack.MessagePackBodyCodec;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Tests for RUN-11 (reverse RPC ordinary-slot parking and out-of-order answers), RUN-12 (forged
 * wrong-owner completion closing offending peer, type/VOID/StreamItem/timeout/cancel/same-ID isolation,
 * 64-slot delayed decode saturation), RUN-15 (stateful reconnect detach/resume with SR-ACK, EOF truncation,
 * throwing disconnect cleanup, LP final drain rules), and RUN-16 + SR-C06 item 2 (worker rejection,
 * independent per-connection pressure isolation, idempotent {@link ServerAssembly#shutdown()} leaving
 * borrowed executors alive).
 */
final class HubSessionReverseRpcAndShutdownTest {

    /**
     * RUN-11: With parallelism 2, holds one ordinary method and issues three calls needing reverse
     * answers through the second permit, verifies all three reverse invocations emit before any answer,
     * replies out of order, and confirms each caller releases at most one ordinary permit.
     *
     * @param protocol JSON or MessagePack
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void run11ReverseRpcParksOrdinaryCallerOnceAndAllowsOutOfOrderReplies(HubProtocol protocol) {
        CompletableFuture<String> heldMethod = new CompletableFuture<>();
        EndpointDescriptor ep = new EndpointDescriptor(
                "/rpc",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "hold",
                        TargetRegistration.method("Hold", _ -> Boolean.TRUE, HubCodecs.text(), (_, _) -> heldMethod),
                        "ask",
                        TargetRegistration.method(
                                "Ask",
                                a -> a.next(HubCodecs.int32()),
                                HubCodecs.int32(),
                                (call, n) -> call.connection()
                                        .clients()
                                        .invoke(
                                                call.connection().connectionId(),
                                                "Calc",
                                                List.of(new HubValue.Int(BigInteger.valueOf(n))),
                                                HubCodecs.int32(),
                                                Duration.ofSeconds(5),
                                                call.cancellation()))));

        ServerOptions opts = new ServerOptions(
                Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(30),
                32_768, 2, 10, 100_000);
        SessionFixture fx = new SessionFixture(
                ep, opts, userIdentity("u1", Map.of()), "c-r11", TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(protocol, 1);

        // Hold slot 1, then send 3 Ask calls through slot 2!
        fx.sendInbound(protocol, new WireMessage.Invocation(Map.of(), Optional.of("H"), "Hold", List.of(), List.of()));
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("A1"), "Ask", List.of(WireValue.of(new HubValue.Int(BigInteger.valueOf(1)))), List.of()));
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("A2"), "Ask", List.of(WireValue.of(new HubValue.Int(BigInteger.valueOf(2)))), List.of()));
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("A3"), "Ask", List.of(WireValue.of(new HubValue.Int(BigInteger.valueOf(3)))), List.of()));

        // All three reverse invocations s1, s2, s3 MUST be emitted before any answer arrives!
        List<WireMessage> emitted = decodeMessages(protocol, fx.output.postHandshakePayloads());
        assertEquals(3, emitted.size());
        assertEquals(Optional.of("s1"), ((WireMessage.Invocation) emitted.get(0)).invocationId());
        assertEquals(Optional.of("s2"), ((WireMessage.Invocation) emitted.get(1)).invocationId());
        assertEquals(Optional.of("s3"), ((WireMessage.Invocation) emitted.get(2)).invocationId());
        assertEquals(1, fx.session.snapshot().activeOrdinaryCalls());
        assertEquals(3, fx.session.snapshot().parkedOrdinaryCalls());

        // Reply in reverse order: s3 -> 30, s1 -> 10, s2 -> 20.
        fx.sendInbound(protocol, new WireMessage.Completion(
                Map.of(), "s3", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Int(BigInteger.valueOf(30))))));
        fx.sendInbound(protocol, new WireMessage.Completion(
                Map.of(), "s1", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Int(BigInteger.valueOf(10))))));
        fx.sendInbound(protocol, new WireMessage.Completion(
                Map.of(), "s2", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Int(BigInteger.valueOf(20))))));

        heldMethod.complete("done");
        fx.pump();

        List<WireMessage> allOut = decodeMessages(protocol, fx.output.postHandshakePayloads());
        assertEquals(7, allOut.size());
        assertEquals("A3", ((WireMessage.Completion) allOut.get(3)).invocationId());
        assertEquals("A1", ((WireMessage.Completion) allOut.get(4)).invocationId());
        assertEquals("A2", ((WireMessage.Completion) allOut.get(5)).invocationId());
        assertEquals("H", ((WireMessage.Completion) allOut.get(6)).invocationId());
        assertEquals(0, fx.session.snapshot().activeOrdinaryCalls());
        assertEquals(0, fx.session.snapshot().parkedOrdinaryCalls());
        assertEquals(0, fx.session.snapshot().pendingReverseCalls());

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
    }

    /**
     * RUN-12: Verifies forged completion from connection B for connection A's pending reverse call closes
     * B with {@code PROTOCOL} while preserving A's waiter; exercises VOID, wrong type, explicit null,
     * StreamItem mismatch, timeout, cancellation, same-ID lookup space isolation, and 64-slot delayed
     * decode saturation.
     */
    @Test
    void run12ForgedCompletionLookupSpacesAnd64DelayedDecodeSaturation() {
        ManualClock clock = new ManualClock();
        ManualScheduler scheduler = new ManualScheduler(clock);
        ManualExecutor appExec = new ManualExecutor();
        CompletableFuture<String> holdInA = new CompletableFuture<>();
        EndpointDescriptor ep = new EndpointDescriptor(
                "/rpc12",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "hold",
                        TargetRegistration.method("Hold", _ -> Boolean.TRUE, HubCodecs.text(), (_, _) -> holdInA)));

        HubDirectory dir = new HubDirectory("/rpc12", FAILURES);
        RecordingTransportOutput outA = new RecordingTransportOutput();
        RecordingCallbacks cbA = new RecordingCallbacks(outA);
        HubSession sessionA = new HubSession(
                ep, dir, ServerOptions.defaults(), userIdentity("uA", Map.of()), "conn-A", 1L,
                TransportKind.WEBSOCKETS, false, outA, cbA,
                JsonBodyCodec.INSTANCE, MessagePackBodyCodec.INSTANCE, appExec, scheduler, FAILURES, clock, null);

        RecordingTransportOutput outB = new RecordingTransportOutput();
        RecordingCallbacks cbB = new RecordingCallbacks(outB);
        HubSession sessionB = new HubSession(
                ep, dir, ServerOptions.defaults(), userIdentity("uB", Map.of()), "conn-B", 1L,
                TransportKind.WEBSOCKETS, false, outB, cbB,
                JsonBodyCodec.INSTANCE, MessagePackBodyCodec.INSTANCE, appExec, scheduler, FAILURES, clock, null);

        sessionA.receive(1L, ByteBuffer.wrap(handshakeRequestBytes("json", 1)));
        sessionB.receive(1L, ByteBuffer.wrap(handshakeRequestBytes("json", 1)));
        scheduler.pumpUntilIdle(appExec);

        // 1. Start reverse call "s1" on A, then have B forge Completion("s1")!
        CancellationSource cts = new CancellationSource();
        CompletionStage<String> waitA = dir.clients().invoke(
                "conn-A", "GetName", List.of(), HubCodecs.text(), Duration.ofSeconds(5), cts.token());
        scheduler.pumpUntilIdle(appExec);

        // Also start an inbound client invocation on A with the EXACT SAME ID spelling "s1"!
        sessionA.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.Invocation(Map.of(), Optional.of("s1"), "Hold", List.of(), List.of()))));
        scheduler.pumpUntilIdle(appExec);

        // B sends forged Completion("s1") -> B closes with PROTOCOL, while A's waiter survives!
        sessionB.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.Completion(
                        Map.of(), "s1", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("forged")))))));
        scheduler.pumpUntilIdle(appExec);
        assertEquals(SessionLifecycleState.CLOSED, sessionB.snapshot().state());
        assertFalse(waitA.toCompletableFuture().isDone(), "A's waiter must survive B's forgery");

        // CancelInvocation("s1") on A cancels ONLY inbound Hold("s1"), leaving reverse waiter "s1" intact!
        sessionA.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.CancelInvocation(Map.of(), "s1"))));
        scheduler.pumpUntilIdle(appExec);
        assertFalse(waitA.toCompletableFuture().isDone());

        // Real Completion("s1") from A resolves waitA with "Ada"!
        sessionA.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.Completion(
                        Map.of(), "s1", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("Ada")))))));
        scheduler.pumpUntilIdle(appExec);
        assertEquals("Ada", waitA.toCompletableFuture().join());

        // 2. VOID -> BINDING; explicit Null with nullable codec -> Optional.empty(); StreamItem -> PROTOCOL; Timeout -> TIMEOUT.
        CompletionStage<String> voidWait = dir.clients().invoke(
                "conn-A", "M", List.of(), HubCodecs.text(), Duration.ofSeconds(5), cts.token());
        CompletionStage<Optional<String>> nullWait = dir.clients().invoke(
                "conn-A", "M", List.of(), HubCodecs.nullable(HubCodecs.text()), Duration.ofSeconds(5), cts.token());
        CompletionStage<String> streamItemWait = dir.clients().invoke(
                "conn-A", "M", List.of(), HubCodecs.text(), Duration.ofSeconds(5), cts.token());
        CompletionStage<String> timeoutWait = dir.clients().invoke(
                "conn-A", "M", List.of(), HubCodecs.text(), Duration.ofSeconds(1), cts.token());
        scheduler.pumpUntilIdle(appExec);

        sessionA.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.Completion(Map.of(), "s2", WireMessage.Completion.Outcome.VoidResult.INSTANCE))));
        sessionA.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.Completion(
                        Map.of(), "s3", new WireMessage.Completion.Outcome.Result(WireValue.of(HubValue.Null.INSTANCE))))));
        sessionA.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.StreamItem(Map.of(), "s4", WireValue.of(new HubValue.Text("bad"))))));
        scheduler.pumpUntilIdle(appExec);
        scheduler.advanceMillisAndPump(1_000);
        scheduler.pumpUntilIdle(appExec);

        assertEquals(HubFailure.Code.BINDING, failureCode(voidWait));
        assertEquals(Optional.empty(), nullWait.toCompletableFuture().join());
        assertEquals(HubFailure.Code.PROTOCOL, failureCode(streamItemWait));
        assertEquals(HubFailure.Code.TIMEOUT, failureCode(timeoutWait));

        // 3. Saturate all 64 target reverse slots with delayed decodes (queued on appExec before running)!
        List<CompletionStage<String>> batch = new ArrayList<>();
        for (int i = 0; i < HubSession.MAX_PENDING_REVERSE_CALLS; i++) {
            batch.add(dir.clients().invoke(
                    "conn-A", "Bulk", List.of(), HubCodecs.text(), Duration.ofSeconds(5), cts.token()));
        }
        scheduler.pumpUntilIdle(appExec);
        assertEquals(64, sessionA.snapshot().pendingReverseCalls());

        // Deliver all 64 completions and pump ONLY scheduler (NOT appExec!), so all 64 decodes are in flight!
        for (int i = 6; i < 6 + 64; i++) {
            sessionA.receive(1L, ByteBuffer.wrap(encodeMessage(
                    HubProtocol.JSON, new WireMessage.Completion(
                            Map.of(), "s" + i, new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("v")))))));
        }
        scheduler.pumpAll();
        // Slots MUST STILL be held (64) until decodes finish! 65th request fails OVERLOADED!
        assertEquals(64, sessionA.snapshot().pendingReverseCalls());
        CompletionStage<String> overflow = dir.clients().invoke(
                "conn-A", "TooMany", List.of(), HubCodecs.text(), Duration.ofSeconds(5), cts.token());
        scheduler.pumpAll();
        assertEquals(HubFailure.Code.OVERLOADED, failureCode(overflow));

        // Now run all 64 decodes -> slots return to 0 and all 64 succeed!
        scheduler.pumpUntilIdle(appExec);
        assertEquals(0, sessionA.snapshot().pendingReverseCalls());
        for (CompletionStage<String> st : batch) {
            assertEquals("v", st.toCompletableFuture().join());
        }

        sessionA.end(TransportEndCause.ORDERLY_CLOSE);
        scheduler.pumpUntilIdle(appExec);
        assertEquals(0, dir.snapshot().pendingReverseCalls());
        assertEquals(0, sessionA.snapshot().activeTimers());
    }

    /**
     * RUN-15 + SR-C05 integration: Exercises live stateful reconnect detach and resume through the real
     * {@link io.github.izuloom.korda.signalr.internal.runtime.replay.ReplayWindow} and
     * {@link io.github.izuloom.korda.signalr.internal.runtime.replay.ReplayPump}, verifying retained
     * groups, single {@code connected} lifecycle, outbound {@code Sequence} + replay of unacked frames,
     * inbound duplicate suppression, partial frame discard on detach, throwing {@code disconnected}
     * cleanup, and zero surviving timers/routes/replay entries.
     *
     * @param protocol JSON or MessagePack
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void run15StatefulReconnectDetachResumeAndTeardownZeroLeaks(HubProtocol protocol) {
        AtomicInteger connectedCount = new AtomicInteger();
        AtomicInteger disconnectedCount = new AtomicInteger();
        AtomicInteger echoCount = new AtomicInteger();

        EndpointDescriptor ep = new EndpointDescriptor(
                "/replay",
                allowAllAccess(),
                new HubLifecycle() {
                    /** Counts connected entries and joins group "room". */
                    @Override
                    public CompletionStage<Void> connected(HubConnection connection) {
                        connectedCount.incrementAndGet();
                        return connection.groups().add(connection.connectionId(), "room");
                    }

                    /** Counts disconnected entries and throws to verify teardown resilience. */
                    @Override
                    public CompletionStage<Void> disconnected(HubConnection connection, Optional<HubFailure> reason) {
                        disconnectedCount.incrementAndGet();
                        throw new RuntimeException("cleanup-boom");
                    }
                },
                true,
                false,
                false,
                Map.of(
                        "echo",
                        TargetRegistration.method(
                                "Echo",
                                a -> a.next(HubCodecs.text()),
                                HubCodecs.text(),
                                (_, text) -> {
                                    echoCount.incrementAndGet();
                                    return CompletableFuture.completedStage(text);
                                })));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-rep",
                TransportKind.WEBSOCKETS, true);
        fx.completeHandshake(protocol, 2);

        assertTrue(fx.callbacks.handshakes.getFirst().statefulReconnectActive());
        assertTrue(fx.session.snapshot().replayActive());
        assertEquals(1, connectedCount.get());

        // Invoke Echo("before") -> inbound seq 1, outbound completion seq 1 (unacked).
        fx.sendInbound(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("1"), "Echo", List.of(WireValue.of(new HubValue.Text("before"))), List.of()));
        assertEquals(1, echoCount.get());
        assertEquals(1, fx.session.snapshot().replayPendingEntries());

        // Feed a partial frame and detach epoch 1 unexpectedly!
        fx.session.receive(1L, ByteBuffer.wrap(new byte[] { '{', '"' }));
        fx.pump();
        fx.session.detach(1L);
        fx.pump();

        // While detached, send a group broadcast -> buffered in replay ledger as seq 2!
        CompletionStage<Void> duringDetach = fx.directory.clients().send(
                new HubAudience(HubAudience.Kind.GROUPS, Set.of("room"), Set.of()),
                "Notice",
                List.of(new HubValue.Text("while-down")));
        fx.pump();
        assertTrue(duringDetach.toCompletableFuture().isDone());
        assertEquals(2, fx.session.snapshot().replayPendingEntries());

        // Resume on epoch 2 with a fresh writer!
        RecordingTransportOutput writer2 = new RecordingTransportOutput();
        CompletionStage<Void> resumeStage = fx.session.resume(2L, writer2);
        fx.pump();
        resumeStage.toCompletableFuture().join();

        // Verify connected() was NOT called a second time, and writer2 received Sequence(1), Completion(1), Notice!
        assertEquals(1, connectedCount.get());
        List<WireMessage> replayed = decodeMessages(protocol, writer2.sent.stream().map(SessionTestHarness.SentFrame::payload).toList());
        assertEquals(3, replayed.size());
        assertEquals(new WireMessage.Sequence(1L), replayed.get(0));
        assertInstanceOf(WireMessage.Completion.class, replayed.get(1));
        assertEquals("Notice", ((WireMessage.Invocation) replayed.get(2)).target());

        // Peer sends Sequence(1) and replays inbound seq 1 (duplicate -> dropped!) + new seq 2 ("after")!
        fx.session.receive(2L, ByteBuffer.wrap(encodeMessage(protocol, new WireMessage.Sequence(1L))));
        fx.session.receive(2L, ByteBuffer.wrap(encodeMessage(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("1"), "Echo", List.of(WireValue.of(new HubValue.Text("before"))), List.of()))));
        fx.session.receive(2L, ByteBuffer.wrap(encodeMessage(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("2"), "Echo", List.of(WireValue.of(new HubValue.Text("after"))), List.of()))));
        fx.session.receive(2L, ByteBuffer.wrap(encodeMessage(protocol, new WireMessage.Ack(2L))));
        fx.pump();

        assertEquals(2, echoCount.get(), "Duplicate replayed seq 1 must be suppressed before dispatch");
        assertEquals(1, fx.session.snapshot().replayPendingEntries(), "Ack(2) evicted seq 1 & 2, leaving only seq 3");

        // Trigger orderly close: disconnected throws -> teardownStage records failure, yet ALL resources drop to 0!
        CompletionStage<Void> endStage = fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
        assertEquals(1, disconnectedCount.get());
        assertEquals(HubFailure.Code.INTERNAL, failureCode(endStage));
        SessionSnapshot closedSnap = fx.session.snapshot();
        assertEquals(SessionLifecycleState.CLOSED, closedSnap.state());
        assertEquals(0, closedSnap.activeTimers());
        assertEquals(0, closedSnap.replayPendingEntries());
        assertEquals(0L, closedSnap.replayBufferedBytes());
        assertEquals(new HubDirectory.Snapshot(0, 0, 0, 0, 0), fx.directory.snapshot());
    }

    /**
     * RUN-16 & SR-C06 item 2: Verifies worker rejection handling, independent per-connection pressure
     * isolation (one saturated session does not stall an unrelated session's Echo on the same
     * {@link ServerAssembly}), idempotent {@link ServerAssembly#shutdown()}, zero residual resources,
     * and borrowed executors remaining usable afterward.
     */
    @Test
    void run16AndSrC06WorkerRejectionCrossSessionIsolationAndServerAssemblyShutdown() {
        ManualClock clock = new ManualClock();
        ManualScheduler scheduler = new ManualScheduler(clock);
        ManualExecutor appExec = new ManualExecutor();

        CompletableFuture<String> stallGate = new CompletableFuture<>();
        EndpointDescriptor ep = new EndpointDescriptor(
                "/srv",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "stall",
                        TargetRegistration.method("Stall", _ -> Boolean.TRUE, HubCodecs.text(), (_, _) -> stallGate),
                        "echo",
                        TargetRegistration.method(
                                "Echo",
                                a -> a.next(HubCodecs.text()),
                                HubCodecs.text(),
                                (_, text) -> CompletableFuture.completedStage(text))));

        ServerAssembly assembly = new ServerAssembly(
                new EndpointCatalog(List.of(ep)),
                ServerOptions.defaults(),
                appExec,
                scheduler,
                FAILURES,
                clock,
                () -> Instant.parse("2026-12-19T12:00:00Z"),
                bytes -> {
                    for (int i = 0; i < bytes.length; i++) {
                        bytes[i] = (byte) (i + 1);
                    }
                });

        RecordingTransportOutput out1 = new RecordingTransportOutput();
        RecordingCallbacks cb1 = new RecordingCallbacks(out1);
        HubSession s1 = (HubSession) assembly.openSession(
                ep, userIdentity("u1", Map.of()), "s1", 1L, TransportKind.WEBSOCKETS, false, out1, cb1);

        RecordingTransportOutput out2 = new RecordingTransportOutput();
        RecordingCallbacks cb2 = new RecordingCallbacks(out2);
        HubSession s2 = (HubSession) assembly.openSession(
                ep, userIdentity("u2", Map.of()), "s2", 1L, TransportKind.WEBSOCKETS, false, out2, cb2);

        s1.receive(1L, ByteBuffer.wrap(handshakeRequestBytes("json", 1)));
        s2.receive(1L, ByteBuffer.wrap(handshakeRequestBytes("json", 1)));
        scheduler.pumpUntilIdle(appExec);
        assertEquals(2, assembly.snapshot().liveSessions());

        // Saturate s1's ordinary queue (1 active + 64 queued + 1 rejected) AND hold s1's writer!
        out1.setHoldWrites(true);
        s1.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.Invocation(Map.of(), Optional.of("hold"), "Stall", List.of(), List.of()))));
        for (int i = 0; i < 65; i++) {
            s1.receive(1L, ByteBuffer.wrap(encodeMessage(
                    HubProtocol.JSON, new WireMessage.Invocation(
                            Map.of(), Optional.of("q" + i), "Echo",
                            List.of(WireValue.of(new HubValue.Text("m"))), List.of()))));
        }
        scheduler.pumpUntilIdle(appExec);
        assertEquals(HubSession.MAX_QUEUED_ORDINARY_CALLS, s1.snapshot().queuedOrdinaryCalls());

        // Unrelated session s2 continues Echo without any stall!
        s2.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.Invocation(
                        Map.of(), Optional.of("ok"), "Echo",
                        List.of(WireValue.of(new HubValue.Text("fast"))), List.of()))));
        scheduler.pumpUntilIdle(appExec);
        List<WireMessage> s2Out = decodeMessages(HubProtocol.JSON, out2.postHandshakePayloads());
        assertEquals(1, s2Out.size());
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "ok", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("fast")))),
                s2Out.getFirst());

        // Inject worker rejection on s2 -> invocation returns Hub is busy. cleanly!
        appExec.setRejecting(true);
        s2.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.Invocation(
                        Map.of(), Optional.of("rej"), "Echo",
                        List.of(WireValue.of(new HubValue.Text("x"))), List.of()))));
        scheduler.pumpAll();
        appExec.setRejecting(false);
        scheduler.pumpUntilIdle(appExec);
        List<WireMessage> s2AfterRej = decodeMessages(HubProtocol.JSON, out2.postHandshakePayloads());
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "rej", new WireMessage.Completion.Outcome.Error(HubErrorMessages.HUB_BUSY)),
                s2AfterRej.get(1));

        // Idempotent ServerAssembly.shutdown(): returns exact same observation-only stage, joins both sessions!
        CompletionStage<Void> shut1 = assembly.shutdown();
        CompletionStage<Void> shut2 = assembly.shutdown();
        assertSame(shut1, shut2, "Repeated shutdown() calls must return the exact same stage instance");
        scheduler.pumpUntilIdle(appExec);
        shut1.toCompletableFuture().join();
        shut2.toCompletableFuture().join();

        ServerAssembly.Snapshot finalSnap = assembly.snapshot();
        assertEquals(0, finalSnap.liveSessions());
        assertEquals(0, finalSnap.totalActiveTimers());
        assertEquals(0L, finalSnap.totalRetainedInboundBytes());
        assertEquals(0L, finalSnap.totalQueuedOutboundBytes());
        assertEquals(0, finalSnap.totalPendingReverseCalls());
        assertEquals(0, finalSnap.totalActiveUploads());
        assertEquals(0, finalSnap.totalActiveStreams());
        assertEquals(new HubDirectory.Snapshot(0, 0, 0, 0, 0), finalSnap.directories().get("/srv"));

        // Verify ServerClose handoff on shutdown disallowed final LP drain.
        TerminalHandoff.ServerClose shutHandoff = assertInstanceOf(
                TerminalHandoff.ServerClose.class, cb2.closingHandoffs.getFirst());
        assertFalse(shutHandoff.allowFinalPollDrain());

        // Post-shutdown operations fail with DISCONNECTED.
        assertEquals(
                HubFailure.Code.DISCONNECTED,
                failureCode(assembly.clients("/srv").send(
                        new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of()), "After", List.of())));

        // Borrowed executors remain live and accept sentinel work!
        AtomicInteger sentinel = new AtomicInteger();
        appExec.execute(sentinel::incrementAndGet);
        scheduler.execute(sentinel::incrementAndGet);
        scheduler.pumpUntilIdle(appExec);
        assertEquals(2, sentinel.get());
    }

    /**
     * Regression test for Phase 1 audit findings: verifies {@code HubCall.toString()} and
     * {@code HubConnection.toString()} redact invocation IDs, headers, connection IDs, and identities,
     * and verifies cross-thread ingress byte overflow closes cleanly via deferred actor-thread error Close.
     */
    @Test
    void auditRegressionRedactedToStringAndDeferredOverflowClose() {
        List<String> capturedStrings = new ArrayList<>();
        String secretConnId = "CANARY_CONN_ID_777";
        String secretInvId = "CANARY_INV_ID_888";
        String secretHeaderKey = "X-Secret-Header";
        String secretHeaderVal = "CANARY_HEADER_VAL_999";
        String secretUserId = "CANARY_USER_ID_555";

        EndpointDescriptor ep = new EndpointDescriptor(
                "/redact",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "inspect",
                        TargetRegistration.action(
                                "Inspect",
                                _ -> Boolean.TRUE,
                                (call, _) -> {
                                    capturedStrings.add(call.toString());
                                    capturedStrings.add(call.connection().toString());
                                    return CompletableFuture.completedStage(null);
                                })));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity(secretUserId, Map.of()), secretConnId,
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(HubProtocol.JSON, 1);

        fx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(secretHeaderKey, secretHeaderVal),
                Optional.of(secretInvId),
                "Inspect",
                List.of(),
                List.of()));

        assertEquals(2, capturedStrings.size());
        for (String diag : capturedStrings) {
            assertFalse(diag.contains(secretConnId), "Must redact connectionId: " + diag);
            assertFalse(diag.contains(secretInvId), "Must redact invocationId: " + diag);
            assertFalse(diag.contains(secretHeaderKey), "Must redact header keys: " + diag);
            assertFalse(diag.contains(secretHeaderVal), "Must redact header values: " + diag);
            assertFalse(diag.contains(secretUserId), "Must redact userId: " + diag);
        }

        // Trigger ingress byte queue overflow (> 8 MiB queued before drain) -> deferred error Close handoff!
        byte[] hugeChunk = new byte[HubSession.MAX_INBOUND_RETAINED_BYTES + 1];
        fx.session.receive(1L, ByteBuffer.wrap(hugeChunk));
        fx.pump();
        assertEquals(SessionLifecycleState.CLOSED, fx.session.snapshot().state());
        TerminalHandoff.ServerClose close = assertInstanceOf(
                TerminalHandoff.ServerClose.class, fx.callbacks.closingHandoffs.getFirst());
        assertTrue(close.closeFrame().isPresent());
        assertEquals(0, fx.session.snapshot().activeTimers());
    }

    /**
     * Joins a failed stage and returns its {@link HubFailure.Code}.
     *
     * @param stage stage expected to complete exceptionally with {@link HubFailure}
     * @return unwrapped failure code
     */
    private static HubFailure.Code failureCode(CompletionStage<?> stage) {
        CompletionException ex = assertThrows(CompletionException.class, () -> stage.toCompletableFuture().join());
        return assertInstanceOf(HubFailure.class, ex.getCause()).code();
    }
}
