package io.github.izuloom.korda.signalr.internal.runtime.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.internal.wire.json.JsonBodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.pack.MessagePackBodyCodec;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Contract verification for {@link ReplayPump} covering ACK-07 through ACK-12, SR-C05, SR-P10,
 * progress deadlines, deferred Ack ordering, stale epoch fencing, and terminal cleanup.
 */
final class ReplayPumpContractTest {

    /**
     * Resolves the stateless {@link BodyCodec} for {@code protocol}.
     *
     * @param protocol Hub wire protocol
     * @return body codec singleton
     */
    private static BodyCodec codecFor(HubProtocol protocol) {
        return protocol == HubProtocol.JSON ? JsonBodyCodec.INSTANCE : MessagePackBodyCodec.INSTANCE;
    }

    /**
     * ACK-07: blocks write 1 after numbering and detaches, appends two writes while detached (including a cached
     * broadcast counted independently per recipient), verifies exact replay of all three on replacement, and proves
     * late completion on the old epoch writer cannot finish or disturb the new epoch writer.
     *
     * @param protocol Hub wire protocol under test
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void ack07DetachedWritesCachedBroadcastAndStaleWriterIsolation(HubProtocol protocol) throws Exception {
        BodyCodec codec = codecFor(protocol);
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
        List<HubFailure.Code> failures = new ArrayList<>();

        ReplayWindow window = ReplayWindow.enabled(100_000, clock);
        ReplayPump pump = new ReplayPump(window, codec, scheduler, clock, failures::add);

        // Attach epoch 1 without emitting Sequence on initial connection.
        ReplayTestHarness.ScriptedWriter writer1 = new ReplayTestHarness.ScriptedWriter(false);
        pump.attachInitial(1L, writer1);
        assertTrue(writer1.sends().isEmpty(), "Fresh connection must not emit Sequence");

        // Submit write 1: numbered BEFORE transport I/O and blocked on writer1 flush.
        FramedPayload p1 = ReplayTestHarness.echoInvocation(codec, "1", "before-cut");
        ReplayPump.OutboundSubmission sub1 = pump.submitOutboundTrackable(p1);
        assertTrue(sub1.isNumbered());
        assertEquals(1L, sub1.sequenceId());
        assertFalse(sub1.stage().toCompletableFuture().isDone());
        assertEquals(1, writer1.sends().size());
        assertEquals(1, window.snapshot().activeLeases());

        // Detach epoch 1 while write 1 is still stalled in writer1.
        assertTrue(pump.detach(1L));
        assertTrue(window.isDetached());
        assertFalse(sub1.stage().toCompletableFuture().isDone());

        // Append two writes while detached, including a cached shared broadcast counted independently on recipient B.
        FramedPayload p2 = ReplayTestHarness.echoInvocation(codec, "2", "while-down");
        FramedPayload cachedBroadcast = ReplayTestHarness.echoInvocation(codec, null, "broadcast-shared");

        ReplayPump.OutboundSubmission sub2 = pump.submitOutboundTrackable(p2);
        ReplayPump.OutboundSubmission sub3 = pump.submitOutboundTrackable(cachedBroadcast);
        assertTrue(sub2.stage().toCompletableFuture().isDone(), "Detached buffered write completes immediately");
        assertTrue(sub3.stage().toCompletableFuture().isDone(), "Detached buffered write completes immediately");
        assertEquals(3L, window.snapshot().sent());
        assertEquals((long) p1.length() + p2.length() + cachedBroadcast.length(), window.snapshot().bytes());

        // Independent second recipient counts the same shared immutable FramedPayload independently.
        ReplayWindow recipientB = ReplayWindow.enabled(100_000, clock);
        assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, recipientB.recordOutbound(cachedBroadcast));
        assertEquals(cachedBroadcast.length(), recipientB.snapshot().bytes());
        assertEquals(1L, recipientB.snapshot().sent());

        // Replace with epoch 2 writer2.
        ReplayTestHarness.ScriptedWriter writer2 = new ReplayTestHarness.ScriptedWriter(false);
        CompletionStage<ReplayPump.ReplayOutcome> resumeStage = pump.startReplay(2L, writer2);
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, 1L));

        // writer2 emits S(1) first.
        assertEquals(1, writer2.sends().size());
        assertArrayEquals(
                ReplayTestHarness.encode(codec, new WireMessage.Sequence(1L)).toByteArray(),
                writer2.sends().get(0).bytes());
        writer2.flush(0);

        // writer2 is now blocked sending p1; complete OLD writer1's stale send NOW!
        assertEquals(2, writer2.sends().size());
        assertArrayEquals(p1.toByteArray(), writer2.sends().get(1).bytes());
        writer1.flush(0);

        // Old writer completion MUST NOT advance writer2 or complete the resume stage; only retires its own lease.
        assertEquals(2, writer2.sends().size());
        assertFalse(resumeStage.toCompletableFuture().isDone());
        assertEquals(1, window.snapshot().activeLeases(), "Only writer2's active send lease remains");

        // Flush p1, p2, cachedBroadcast on writer2.
        writer2.flush(1);
        assertTrue(sub1.stage().toCompletableFuture().isDone());
        assertEquals(3, writer2.sends().size());
        assertArrayEquals(p2.toByteArray(), writer2.sends().get(2).bytes());

        writer2.flush(2);
        assertEquals(4, writer2.sends().size());
        assertArrayEquals(cachedBroadcast.toByteArray(), writer2.sends().get(3).bytes());

        writer2.flush(3);
        assertEquals(ReplayPump.ReplayOutcome.COMPLETED, resumeStage.toCompletableFuture().get());
        assertEquals(0, window.snapshot().activeLeases());
        assertEquals(3L, window.snapshot().sent(), "Replay must not re-number");
        assertEquals(
                (long) p1.length() + p2.length() + cachedBroadcast.length(),
                window.snapshot().bytes(),
                "Replay must not double-charge");
        assertTrue(failures.isEmpty());
        assertEquals(cachedBroadcast.length(), recipientB.snapshot().bytes());
    }

    /**
     * Verifies that controls from a detached socket cannot acknowledge buffered data or close the session
     * before the replacement socket has arrived.
     */
    @Test
    void detachedControlsCannotEvictUnsentRecordsOrCloseTheSession() {
        var clock = new ReplayTestHarness.FakeClock();
        var scheduler = new ReplayTestHarness.FakeScheduler(clock);
        var failures = new ArrayList<HubFailure.Code>();
        var window = ReplayWindow.enabled(100_000, clock);
        var codec = JsonBodyCodec.INSTANCE;
        var pump = new ReplayPump(window, codec, scheduler, clock, failures::add);
        pump.attachInitial(1L, new ReplayTestHarness.ScriptedWriter(true));
        assertTrue(pump.detach(1L));
        FramedPayload payload = ReplayTestHarness.echoInvocation(codec, "1", "not-yet-sent");
        pump.submitOutboundTrackable(payload);
        var before = window.snapshot();

        assertEquals(ReplayWindow.AckResult.Ignored.INSTANCE, pump.onPeerAck(1L, 1L));
        assertEquals(ReplayWindow.ControlResult.Ignored.INSTANCE, pump.onPeerSequence(1L, 1L));
        assertEquals(before, window.snapshot());
        var replacement = new ReplayTestHarness.ScriptedWriter(true);
        var resume = pump.startReplay(2L, replacement);
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, 1L));
        assertEquals(ReplayPump.ReplayOutcome.COMPLETED, resume.toCompletableFuture().join());
        assertEquals(2, replacement.sends().size());
        assertArrayEquals(payload.toByteArray(), replacement.sends().get(1).bytes());
        assertTrue(failures.isEmpty());
        pump.close();
        assertEquals(0, scheduler.activeCount());
        assertEquals(0, window.snapshot().activeLeases());
    }

    /**
     * Cuts the replacement socket from a successful receipt callback. The next reserved replay frame
     * must never reach that writer, and must still be available for the next replacement.
     */
    @Test
    void detachFromReceiptFencesTheNextReplaySend() {
        var clock = new ReplayTestHarness.FakeClock();
        var scheduler = new ReplayTestHarness.FakeScheduler(clock);
        var failures = new ArrayList<HubFailure.Code>();
        var window = ReplayWindow.enabled(100_000, clock);
        var codec = MessagePackBodyCodec.INSTANCE;
        var pump = new ReplayPump(window, codec, scheduler, clock, failures::add);
        var original = new ReplayTestHarness.ScriptedWriter(false);
        pump.attachInitial(1L, original);
        var first = pump.submitOutboundTrackable(ReplayTestHarness.echoInvocation(codec, "1", "first"));
        assertTrue(pump.detach(1L));
        original.flush(0);
        FramedPayload second = ReplayTestHarness.echoInvocation(codec, "2", "second");
        pump.submitOutboundTrackable(second);
        var cut = first.stage().thenApply(ignored -> pump.detach(2L));

        var replacement = new ReplayTestHarness.ScriptedWriter(false);
        var resume = pump.startReplay(2L, replacement);
        pump.onPeerSequence(2L, 1L);
        replacement.flush(0);
        replacement.flush(1);
        assertTrue(cut.toCompletableFuture().join());
        assertEquals(ReplayPump.ReplayOutcome.DETACHED, resume.toCompletableFuture().join());
        assertEquals(2, replacement.sends().size());
        assertEquals(0, scheduler.activeCount());
        assertEquals(0, window.snapshot().activeLeases());

        var latest = new ReplayTestHarness.ScriptedWriter(true);
        var retry = pump.startReplay(3L, latest);
        pump.onPeerSequence(3L, 1L);
        assertEquals(ReplayPump.ReplayOutcome.COMPLETED, retry.toCompletableFuture().join());
        assertEquals(3, latest.sends().size());
        assertArrayEquals(second.toByteArray(), latest.sends().get(2).bytes());
        assertTrue(failures.isEmpty());
        pump.close();
        assertEquals(0, scheduler.activeCount());
        assertEquals(0, window.snapshot().activeLeases());
    }

    /**
     * Refuses the progress timer immediately before an Ack or Sequence write. Neither path may issue
     * an unguarded write after terminal failure or leave an outstanding payload lease.
     */
    @Test
    void rejectedFlushDeadlinesReleaseLeasesWithoutSending() {
        for (boolean replay : List.of(false, true)) {
            var clock = new ReplayTestHarness.FakeClock();
            var scheduler = new ReplayTestHarness.FakeScheduler(clock);
            var failures = new ArrayList<HubFailure.Code>();
            var window = ReplayWindow.enabled(100_000, clock);
            var reject = new java.util.concurrent.atomic.AtomicBoolean(!replay);
            ReplayPump.TimerScheduler timers = (delay, task) -> {
                if (reject.get()) {
                    throw new java.util.concurrent.RejectedExecutionException("flush deadline rejected");
                }
                return scheduler.schedule(delay, task);
            };
            var pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, timers, clock, failures::add);
            var writer = new ReplayTestHarness.ScriptedWriter(false);
            if (replay) {
                var acquisition = new CompletableFuture<ReplayPump.TransportWriter>();
                var resume = pump.startReplay(2L, acquisition);
                reject.set(true);
                acquisition.complete(writer);
                assertFailureCode(resume, HubFailure.Code.OVERLOADED);
            } else {
                pump.attachInitial(1L, writer);
                window.classifyInbound(true, true);
                clock.advanceMillis(1_000);
                assertFailureCode(pump.sendDueAckIfReady(1L), HubFailure.Code.OVERLOADED);
            }
            assertEquals(List.of(HubFailure.Code.OVERLOADED), failures);
            assertTrue(writer.sends().isEmpty());
            assertEquals(0, scheduler.activeCount());
            assertEquals(0, pump.pumpSnapshot().activeTimers());
            assertEquals(0, window.snapshot().activeLeases());
        }
    }

    /**
     * ACK-08: freezes 1..3, stalls replay of 2, submits 4, suppresses Ping, receives A(3), arms a local Ack,
     * and proves wire output is strictly {@code S(1), 1, 2, 3}, then due {@code Ack}, then {@code 4},
     * with full credit applied and zero retained prefix.
     *
     * @param protocol Hub wire protocol under test
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void ack08NoInterleavingDeferredAckAndPostReplayDrainOrder(HubProtocol protocol) throws Exception {
        BodyCodec codec = codecFor(protocol);
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
        List<HubFailure.Code> failures = new ArrayList<>();

        ReplayWindow window = ReplayWindow.enabled(100_000, clock);
        ReplayPump pump = new ReplayPump(window, codec, scheduler, clock, failures::add);

        FramedPayload p1 = ReplayTestHarness.echoInvocation(codec, "1", "one");
        FramedPayload p2 = ReplayTestHarness.echoInvocation(codec, "2", "two");
        FramedPayload p3 = ReplayTestHarness.echoInvocation(codec, "3", "three");
        FramedPayload p4 = ReplayTestHarness.echoInvocation(codec, "4", "four");
        FramedPayload ping = ReplayTestHarness.encode(codec, WireMessage.Ping.INSTANCE);

        window.recordOutbound(p1);
        window.recordOutbound(p2);
        window.recordOutbound(p3);
        assertEquals(3L, window.snapshot().sent());

        // Start replay on epoch 2, flush S(1) and p1, then STALL on p2.
        ReplayTestHarness.ScriptedWriter writer2 = new ReplayTestHarness.ScriptedWriter(false);
        CompletionStage<ReplayPump.ReplayOutcome> resumeStage = pump.startReplay(2L, writer2);
        writer2.flush(0); // S(1)
        writer2.flush(1); // p1
        assertEquals(3, writer2.sends().size()); // S(1), p1, p2 (in-flight)

        // While stalled on p2:
        // 1. Submit 4 -> queued behind barrier WITHOUT numbering early.
        ReplayPump.OutboundSubmission sub4 = pump.submitOutboundTrackable(p4);
        assertFalse(sub4.isNumbered(), "Must not allocate sequence number while replay is active");
        assertEquals(3L, window.snapshot().sent());
        assertEquals(1, pump.pumpSnapshot().queuedPostReplayWrites());

        // 2. Ping is suppressed during replay.
        assertFalse(pump.trySendPing(2L, ping));

        // 3. Peer sends Sequence(1) and Ack(3) -> Ack(3) is deferred, entries 1..3 remain retained!
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, 1L));
        ReplayWindow.AckResult.Deferred deferred =
                assertInstanceOf(ReplayWindow.AckResult.Deferred.class, pump.onPeerAck(2L, 3L));
        assertEquals(3L, deferred.pendingDeferredAck());
        assertEquals(0L, window.snapshot().acked(), "Ack(3) must be deferred until snapshot finishes");
        assertEquals(3, window.snapshot().entryCount());

        // 4. Inbound frames arrive and 1s tick fires -> local Ack(2) armed as pending, NOT interleaved!
        assertInstanceOf(ReplayWindow.InboundDecision.Accept.class, window.classifyInbound(true, true));
        assertInstanceOf(ReplayWindow.InboundDecision.Accept.class, window.classifyInbound(true, true));
        clock.advanceMillis(1_000L);
        pump.sendDueAckIfReady(2L);
        assertEquals(3, writer2.sends().size(), "Due Ack must not interleave during snapshot replay");

        // Now flush p2 and p3 -> S(1), 1, 2, 3 complete, credit applies, THEN due Ack(2), THEN 4!
        writer2.flush(2); // p2
        assertEquals(4, writer2.sends().size()); // p3 sent next
        assertArrayEquals(p3.toByteArray(), writer2.sends().get(3).bytes());

        writer2.flush(3); // p3 finishes snapshot!
        assertEquals(ReplayPump.ReplayOutcome.COMPLETED, resumeStage.toCompletableFuture().get());

        // Credit for A(3) is applied immediately after snapshot flush; no retained prefix 1..3 survives.
        assertEquals(3L, window.snapshot().acked());

        // Next frame on wire MUST be due Ack(2), while 4 waits behind it!
        assertEquals(5, writer2.sends().size());
        assertArrayEquals(
                ReplayTestHarness.encode(codec, new WireMessage.Ack(2L)).toByteArray(),
                writer2.sends().get(4).bytes());

        // Flush Ack(2) -> advertised advances to 2, then queued frame 4 is numbered #4 and sent!
        writer2.flush(4);
        assertEquals(2L, window.snapshot().advertised());
        assertEquals(6, writer2.sends().size());
        assertArrayEquals(p4.toByteArray(), writer2.sends().get(5).bytes());
        assertTrue(sub4.isNumbered());
        assertEquals(4L, sub4.sequenceId());

        writer2.flush(5);
        assertTrue(sub4.stage().toCompletableFuture().isDone());
        assertEquals(4L, window.snapshot().sent());
        assertEquals(3L, window.snapshot().acked());
        assertEquals(p4.length(), window.snapshot().bytes());
        assertEquals(1, window.snapshot().entryCount());
        assertEquals(0, window.snapshot().activeLeases());
        assertEquals(0, scheduler.activeCount());
        assertTrue(failures.isEmpty());

        // Decode entire wire stream and verify exact sequence S(1), 1, 2, 3, A(2), 4.
        List<WireMessage> decoded = writer2.decodeAll(codec);
        assertEquals(6, decoded.size());
        assertEquals(new WireMessage.Sequence(1L), decoded.get(0));
        assertEquals("1", assertInstanceOf(WireMessage.Invocation.class, decoded.get(1)).invocationId().orElseThrow());
        assertEquals("2", assertInstanceOf(WireMessage.Invocation.class, decoded.get(2)).invocationId().orElseThrow());
        assertEquals("3", assertInstanceOf(WireMessage.Invocation.class, decoded.get(3)).invocationId().orElseThrow());
        assertEquals(new WireMessage.Ack(2L), decoded.get(4));
        assertEquals("4", assertInstanceOf(WireMessage.Invocation.class, decoded.get(5)).invocationId().orElseThrow());
    }

    /**
     * ACK-09: stalls writer acquisition, Sequence flush, replay frame flush, peer Sequence arrival, and Ack flush
     * independently, proving no timeout at 4,999 ms, terminal {@code TIMEOUT} at 5,000 ms, spurious early wakeup
     * safety, partial progress non-reset, and 3x 4 s valid progress resets.
     */
    @Test
    void ack09MonotonicDeadlinesBoundariesProgressResetAndInjectedFailures() throws Exception {
        // 1. Writer acquisition stall: 4,999 ms alive, 5,000 ms TIMEOUT.
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);

            CompletableFuture<ReplayPump.TransportWriter> writerFuture = new CompletableFuture<>();
            CompletionStage<ReplayPump.ReplayOutcome> stage = pump.startReplay(2L, writerFuture);
            ReplayPump.OutboundSubmission queued =
                    pump.submitOutboundTrackable(ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "q", "w"));

            clock.advanceMillis(4_999L);
            scheduler.fireDue();
            assertFalse(stage.toCompletableFuture().isDone());
            assertTrue(failures.isEmpty());

            // Spurious premature wakeup at 4,999 ms must NOT expire early.
            assertTrue(scheduler.fireEarliestPrematurely());
            assertFalse(stage.toCompletableFuture().isDone());
            assertTrue(failures.isEmpty());

            clock.advanceMillis(1L);
            scheduler.fireDue();
            assertTimeoutFailure(stage);
            assertFailureCode(queued.stage(), HubFailure.Code.TIMEOUT);
            assertEquals(List.of(HubFailure.Code.TIMEOUT), failures);
            assertEquals(0, scheduler.activeCount());
            assertTrue(window.isClosed());
        }

        // 2. Sequence(floor) flush stall: 4,999 ms alive, 5,000 ms TIMEOUT.
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);
            ReplayTestHarness.ScriptedWriter writer = new ReplayTestHarness.ScriptedWriter(false);

            CompletionStage<ReplayPump.ReplayOutcome> stage = pump.startReplay(2L, writer);
            assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, 1L));
            clock.advanceMillis(4_999L);
            scheduler.fireDue();
            assertFalse(stage.toCompletableFuture().isDone());

            clock.advanceMillis(1L);
            scheduler.fireDue();
            assertTimeoutFailure(stage);
            assertEquals(List.of(HubFailure.Code.TIMEOUT), failures);
            assertEquals(0, scheduler.activeCount());
        }

        // 3. Replay frame flush stall (partial callback at 3 s does NOT reset 5 s clock).
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            window.recordOutbound(ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "1", "a"));
            window.recordOutbound(ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "2", "b"));
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);
            ReplayTestHarness.ScriptedWriter writer = new ReplayTestHarness.ScriptedWriter(false);

            CompletionStage<ReplayPump.ReplayOutcome> stage = pump.startReplay(2L, writer);
            assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, 1L));
            writer.flush(0); // S(1)
            writer.flush(1); // frame 1
            // Now stalled on frame 2.
            clock.advanceMillis(3_000L);
            pump.onPartialProgress(2L); // Must NOT restart the 5s timer!
            scheduler.fireDue();
            assertFalse(stage.toCompletableFuture().isDone());

            clock.advanceMillis(1_999L);
            scheduler.fireDue();
            assertFalse(stage.toCompletableFuture().isDone());

            clock.advanceMillis(1L);
            scheduler.fireDue();
            assertTimeoutFailure(stage);
            assertEquals(List.of(HubFailure.Code.TIMEOUT), failures);
            assertEquals(0, scheduler.activeCount());
        }

        // 4. Peer Sequence arrival stall: 4,999 ms alive, 5,000 ms TIMEOUT even after outbound snapshot finishes!
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);
            ReplayTestHarness.ScriptedWriter writer = new ReplayTestHarness.ScriptedWriter(true);

            CompletionStage<ReplayPump.ReplayOutcome> stage = pump.startReplay(2L, writer);
            assertEquals(ReplayPump.ReplayOutcome.COMPLETED, stage.toCompletableFuture().get());
            assertTrue(window.isExpectingSequence());

            clock.advanceMillis(4_999L);
            scheduler.fireDue();
            assertTrue(failures.isEmpty());
            assertFalse(window.isClosed());

            clock.advanceMillis(1L);
            scheduler.fireDue();
            assertEquals(List.of(HubFailure.Code.TIMEOUT), failures);
            assertTrue(window.isClosed());
            assertEquals(0, scheduler.activeCount());
        }

        // 5. Ack flush stall: 4,999 ms alive, 5,000 ms TIMEOUT.
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);
            ReplayTestHarness.ScriptedWriter writer = new ReplayTestHarness.ScriptedWriter(false);
            pump.attachInitial(1L, writer);

            window.classifyInbound(true, true);
            clock.advanceMillis(1_000L);
            CompletionStage<Void> ackStage = pump.sendDueAckIfReady(1L);
            assertEquals(1, writer.sends().size());
            assertFalse(ackStage.toCompletableFuture().isDone());

            clock.advanceMillis(4_999L);
            scheduler.fireDue();
            assertFalse(ackStage.toCompletableFuture().isDone());
            assertTrue(failures.isEmpty());

            clock.advanceMillis(1L);
            scheduler.fireDue();
            assertFailureCode(ackStage, HubFailure.Code.TIMEOUT);
            assertEquals(List.of(HubFailure.Code.TIMEOUT), failures);
            assertEquals(0, scheduler.activeCount());
        }

        // 6. Three successful replay flushes 4 s apart remain valid (12 s total!).
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            for (int i = 1; i <= 3; i++) {
                window.recordOutbound(ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, String.valueOf(i), "m" + i));
            }
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);
            ReplayTestHarness.ScriptedWriter writer = new ReplayTestHarness.ScriptedWriter(false);

            CompletionStage<ReplayPump.ReplayOutcome> stage = pump.startReplay(2L, writer);
            assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, 1L));
            writer.flush(0); // S(1)

            for (int i = 1; i <= 3; i++) {
                clock.advanceMillis(4_000L);
                scheduler.fireDue();
                assertFalse(stage.toCompletableFuture().isDone());
                assertTrue(failures.isEmpty());
                writer.flush(i);
            }
            assertEquals(ReplayPump.ReplayOutcome.COMPLETED, stage.toCompletableFuture().get());
            assertTrue(failures.isEmpty());
            assertEquals(0, scheduler.activeCount());
        }

        // 7. Cancelled, prematurely closed, failed, null-stage, and synchronously throwing writers abort and unblock writes.
        for (int mode = 0; mode < 5; mode++) {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            window.recordOutbound(ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "1", "a"));
            window.recordOutbound(ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "2", "b"));
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);
            ReplayTestHarness.ScriptedWriter writer = new ReplayTestHarness.ScriptedWriter(true);

            switch (mode) {
                case 0 -> writer.forceOutcomeAt(1, ReplayPump.WriteOutcome.CANCELLED);
                case 1 -> writer.forceOutcomeAt(1, ReplayPump.WriteOutcome.CLOSED);
                case 2 -> writer.forceFailureAt(1, new CancellationException("cancelled"));
                case 3 -> writer.returnNullOnNext();
                case 4 -> writer.throwSynchronouslyOnNext(new IllegalStateException("writer boom"));
                default -> throw new AssertionError();
            }

            CompletionStage<ReplayPump.ReplayOutcome> stage = pump.startReplay(2L, writer);
            assertTrue(stage.toCompletableFuture().isCompletedExceptionally(), "mode " + mode + " must fail resume");
            assertEquals(1, failures.size(), "mode " + mode + " must report one terminal failure");
            assertEquals(HubFailure.Code.DISCONNECTED, failures.get(0));
            assertTrue(window.isClosed());
            assertEquals(0, scheduler.activeCount());
            assertTrue(writer.sends().size() <= 2, "Replay loop must stop immediately after failure in mode " + mode);
        }
    }

    /**
     * Delivers each progress event before the timer queue runs. A late event must not cancel an
     * expired deadline, and an on-time event must not be invalidated by a late alarm.
     *
     * @param elapsedMillis time since the operation began, bracketing its five-second deadline
     */
    @ParameterizedTest
    @ValueSource(longs = {4_999L, 5_000L, 5_001L})
    void delayedSchedulerCannotExtendProgressDeadlines(long elapsedMillis) {
        enum Step { ACQUIRE, PEER_SEQUENCE, SEQUENCE_FLUSH, DATA_FLUSH, ACK_FLUSH, CREDIT, DEFERRED_CREDIT }
        for (Step step : Step.values()) {
            var clock = new ReplayTestHarness.FakeClock();
            var scheduler = new ReplayTestHarness.FakeScheduler(clock);
            var failures = new ArrayList<HubFailure.Code>();
            var window = ReplayWindow.enabled(1, clock);
            var pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);
            var writer = new ReplayTestHarness.ScriptedWriter(false);
            var immediate = new ReplayTestHarness.ScriptedWriter(true);
            var payload = ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "1", "value");
            CompletionStage<?> receipt;
            Runnable progress;
            long elapsedBeforeProgress = 0L;
            switch (step) {
                case ACQUIRE -> {
                    var acquired = new CompletableFuture<ReplayPump.TransportWriter>();
                    receipt = pump.startReplay(2L, acquired);
                    pump.onPeerSequence(2L, 1L);
                    progress = () -> acquired.complete(immediate);
                }
                case PEER_SEQUENCE -> {
                    pump.startReplay(2L, immediate);
                    receipt = null;
                    progress = () -> pump.onPeerSequence(2L, 1L);
                }
                case SEQUENCE_FLUSH, DATA_FLUSH -> {
                    if (step == Step.DATA_FLUSH) {
                        window.recordOutbound(payload);
                    }
                    receipt = pump.startReplay(2L, writer);
                    pump.onPeerSequence(2L, 1L);
                    if (step == Step.DATA_FLUSH) {
                        writer.flush(0);
                    }
                    progress = () -> writer.flush(step == Step.DATA_FLUSH ? 1 : 0);
                }
                case ACK_FLUSH -> {
                    pump.attachInitial(1L, writer);
                    window.classifyInbound(true, true);
                    clock.advanceMillis(1_000);
                    receipt = pump.sendDueAckIfReady(1L);
                    progress = () -> writer.flush(0);
                }
                case CREDIT -> {
                    pump.attachInitial(1L, immediate);
                    pump.submitOutboundTrackable(payload);
                    receipt = pump.submitOutboundTrackable(payload).stage();
                    progress = () -> pump.onPeerAck(1L, 1L);
                }
                case DEFERRED_CREDIT -> {
                    pump.attachInitial(1L, immediate);
                    pump.submitOutboundTrackable(payload);
                    receipt = pump.submitOutboundTrackable(payload).stage();
                    elapsedBeforeProgress = 1_000L;
                    clock.advanceMillis(elapsedBeforeProgress);
                    pump.startReplay(2L, writer);
                    pump.onPeerSequence(2L, 1L);
                    assertInstanceOf(ReplayWindow.AckResult.Deferred.class, pump.onPeerAck(2L, 1L));
                    writer.flush(0);
                    progress = () -> {
                        writer.flush(1);
                        if (writer.sends().size() == 3) {
                            writer.flush(2);
                        }
                    };
                }
                default -> throw new AssertionError(step);
            }
            clock.advanceMillis(elapsedMillis - elapsedBeforeProgress);
            progress.run();
            clock.advanceMillis(2L);
            scheduler.fireDue();
            boolean expired = elapsedMillis >= 5_000L;
            assertEquals(expired ? List.of(HubFailure.Code.TIMEOUT) : List.of(), failures, step.name());
            assertEquals(expired, window.isClosed(), step.name());
            if (receipt != null) {
                assertTrue(receipt.toCompletableFuture().isDone(), step.name());
                if (expired) {
                    assertTimeoutFailure(receipt);
                } else {
                    receipt.toCompletableFuture().join();
                }
            }
            assertEquals(0, scheduler.activeCount(), step.name());
            assertEquals(0, window.snapshot().activeLeases(), step.name());
            pump.close();
        }
    }

    /**
     * ACK-10: races two replacements and stale detaches, proves mid-replay detach fences old epoch without failing
     * session and applies deferred Ack before the next snapshot, and rejects attachment after close with zero bytes.
     */
    @Test
    void ack10EpochRacesMidReplayDetachDeferredCreditAndClosedRejection() throws Exception {
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
        List<HubFailure.Code> failures = new ArrayList<>();
        ReplayWindow window = ReplayWindow.enabled(100_000, clock);
        ReplayPump pump = new ReplayPump(window, MessagePackBodyCodec.INSTANCE, scheduler, clock, failures::add);

        FramedPayload p1 = ReplayTestHarness.echoInvocation(MessagePackBodyCodec.INSTANCE, "1", "one");
        FramedPayload p2 = ReplayTestHarness.echoInvocation(MessagePackBodyCodec.INSTANCE, "2", "two");
        FramedPayload p3 = ReplayTestHarness.echoInvocation(MessagePackBodyCodec.INSTANCE, "3", "three");
        window.recordOutbound(p1);
        window.recordOutbound(p2);
        window.recordOutbound(p3);

        // Epoch 2 starts replay and stalls on frame 1; peer sends Sequence(1) and Ack(1) (deferred).
        ReplayTestHarness.ScriptedWriter writer2 = new ReplayTestHarness.ScriptedWriter(false);
        CompletionStage<ReplayPump.ReplayOutcome> stage2 = pump.startReplay(2L, writer2);
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, 1L));
        assertInstanceOf(ReplayWindow.AckResult.Deferred.class, pump.onPeerAck(2L, 1L));
        writer2.flush(0); // S(1)
        assertEquals(2, writer2.sends().size()); // S(1), p1 in-flight

        // Stale detach(1) and stale startReplay(1) are ignored with zero bytes to rejected peer.
        assertFalse(pump.detach(1L));
        ReplayTestHarness.ScriptedWriter staleWriter = new ReplayTestHarness.ScriptedWriter(true);
        CompletionStage<ReplayPump.ReplayOutcome> staleStage = pump.startReplay(1L, staleWriter);
        assertTrue(staleStage.toCompletableFuture().isCompletedExceptionally());
        assertTrue(staleWriter.sends().isEmpty(), "Zero replay bytes to rejected stale peer");
        assertFalse(stage2.toCompletableFuture().isDone());

        // Epoch 3 races in while epoch 2 is mid-replay: fences epoch 2 cleanly (DETACHED, no session failure),
        // applies deferred Ack(1) BEFORE epoch 3's snapshot so epoch 3 sends S(2), p2, p3 (NOT p1!).
        ReplayTestHarness.ScriptedWriter writer3 = new ReplayTestHarness.ScriptedWriter(true);
        CompletionStage<ReplayPump.ReplayOutcome> stage3 = pump.startReplay(3L, writer3);
        assertEquals(ReplayPump.ReplayOutcome.DETACHED, stage2.toCompletableFuture().get());
        assertEquals(ReplayPump.ReplayOutcome.COMPLETED, stage3.toCompletableFuture().get());
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(3L, 1L));
        assertTrue(failures.isEmpty(), "Mid-replay replacement must not fail the logical session");

        List<WireMessage> epoch3Decoded = writer3.decodeAll(MessagePackBodyCodec.INSTANCE);
        assertEquals(3, epoch3Decoded.size());
        assertEquals(new WireMessage.Sequence(2L), epoch3Decoded.get(0));
        assertEquals("2", assertInstanceOf(WireMessage.Invocation.class, epoch3Decoded.get(1)).invocationId().orElseThrow());
        assertEquals("3", assertInstanceOf(WireMessage.Invocation.class, epoch3Decoded.get(2)).invocationId().orElseThrow());

        // Stale writer2 completion only retires its lease and never harms epoch 3.
        assertEquals(1, window.snapshot().activeLeases());
        writer2.flush(1);
        assertEquals(0, window.snapshot().activeLeases());
        assertFalse(window.isClosed());

        // After close, new attachment is rejected with zero bytes emitted.
        pump.close();
        ReplayTestHarness.ScriptedWriter afterCloseWriter = new ReplayTestHarness.ScriptedWriter(true);
        CompletionStage<ReplayPump.ReplayOutcome> afterClose = pump.startReplay(4L, afterCloseWriter);
        assertTrue(afterClose.toCompletableFuture().isCompletedExceptionally());
        assertTrue(afterCloseWriter.sends().isEmpty());
    }

    /**
     * ACK-11: places ordinary calls, upload stream items, a completion result, a stream invocation, and a stream
     * cancellation across a transport cut in both codecs, verifying exact immutable wire messages and deduplication.
     *
     * @param protocol Hub wire protocol under test
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void ack11MixedInvocationFamiliesAcrossDrop(HubProtocol protocol) throws Exception {
        BodyCodec codec = codecFor(protocol);
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
        List<HubFailure.Code> failures = new ArrayList<>();

        ReplayWindow window = ReplayWindow.enabled(100_000, clock);
        ReplayPump pump = new ReplayPump(window, codec, scheduler, clock, failures::add);

        List<WireMessage> outboundMessages = List.of(
                new WireMessage.Invocation(
                        Map.of(), Optional.of("call-1"), "AskClient", List.of(WireValue.of(new HubValue.Int(java.math.BigInteger.valueOf(21)))), List.of()),
                new WireMessage.StreamItem(Map.of(), "stream-1", WireValue.of(new HubValue.Text("item-0"))),
                new WireMessage.Completion(
                        Map.of(), "call-0", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("ok")))),
                new WireMessage.StreamInvocation(Map.of(), "stream-2", "Gate", List.of(), List.of("up-1")),
                new WireMessage.CancelInvocation(Map.of(), "stream-2"));

        for (WireMessage msg : outboundMessages) {
            window.recordOutbound(ReplayTestHarness.encode(codec, msg));
        }

        // Ack first 2 before cut, replay remaining 3 across cut.
        assertInstanceOf(ReplayWindow.AckResult.Applied.class, window.onAck(2L));

        ReplayTestHarness.ScriptedWriter writer = new ReplayTestHarness.ScriptedWriter(true);
        assertEquals(ReplayPump.ReplayOutcome.COMPLETED, pump.startReplay(2L, writer).toCompletableFuture().get());
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, 1L));

        List<WireMessage> decoded = writer.decodeAll(codec);
        assertEquals(4, decoded.size());
        assertEquals(new WireMessage.Sequence(3L), decoded.get(0));
        assertEquals(outboundMessages.get(2), decoded.get(1));
        assertEquals(outboundMessages.get(3), decoded.get(2));
        assertEquals(outboundMessages.get(4), decoded.get(3));

        // Verify inbound mixed types across cut deduplicate cleanly with one effect per logical frame.
        int appEffects = 0;
        for (int i = 0; i < 3; i++) {
            if (window.classifyInbound(true, true) instanceof ReplayWindow.InboundDecision.Accept) {
                appEffects++;
            }
        }
        assertEquals(3, appEffects);

        assertTrue(pump.detach(2L));
        ReplayTestHarness.ScriptedWriter writer3 = new ReplayTestHarness.ScriptedWriter(true);
        assertEquals(ReplayPump.ReplayOutcome.COMPLETED, pump.startReplay(3L, writer3).toCompletableFuture().get());
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(3L, 2L));

        // Peer replays frames 2, 3 (duplicates) and sends new frame 4 (cancel) -> only 4 triggers effect.
        for (int i = 0; i < 3; i++) {
            if (window.classifyInbound(true, true) instanceof ReplayWindow.InboundDecision.Accept) {
                appEffects++;
            }
        }
        assertEquals(4, appEffects);
        assertTrue(failures.isEmpty());
    }

    /**
     * ACK-12: splits an inbound frame across a socket failure so incomplete bytes are discarded and only the complete
     * resent frame is processed, and proves idempotent terminal close mid-replay leaves zero surviving resources.
     *
     * @param protocol Hub wire protocol under test
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void ack12SplitFrameDiscardAndMidReplayTerminalCleanup(HubProtocol protocol) {
        BodyCodec codec = codecFor(protocol);
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
        List<HubFailure.Code> failures = new ArrayList<>();

        ReplayWindow window = ReplayWindow.enabled(100_000, clock);
        ReplayPump pump = new ReplayPump(window, codec, scheduler, clock, failures::add);

        // Feed half of an inbound frame into WireDecoder, then detach and discard partial bytes.
        FramedPayload fullFrame = ReplayTestHarness.echoInvocation(codec, "split-1", "payload-across-cut");
        byte[] raw = fullFrame.toByteArray();
        int cut = raw.length / 2;

        WireDecoder decoder = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        assertEquals(WireDecodeResult.NeedMore.INSTANCE, decoder.feed(ByteBuffer.wrap(raw, 0, cut), false));
        assertEquals(0L, window.snapshot().high());
        assertEquals(1L, window.snapshot().next());

        // Detach discards partial wire bytes and any undecided inbound slot.
        decoder.discardPartialOnDetach();
        window.discardUndecidedOnDetach();
        assertEquals(0L, window.snapshot().high());

        // On replacement, Sequence(1) followed by complete resent frame decodes and advances high=1 once.
        ReplayTestHarness.ScriptedWriter writer2 = new ReplayTestHarness.ScriptedWriter(false);
        window.recordOutbound(fullFrame);
        CompletionStage<ReplayPump.ReplayOutcome> resumeStage = pump.startReplay(2L, writer2);
        ReplayPump.OutboundSubmission queued = pump.submitOutboundTrackable(fullFrame);

        FramedPayload seq1Bytes = ReplayTestHarness.encode(codec, new WireMessage.Sequence(1L));
        WireDecodeResult seqRes = decoder.feed(seq1Bytes.asReadOnlyBuffer(), false);
        WireMessage.Sequence seqMsg =
                assertInstanceOf(WireMessage.Sequence.class, assertInstanceOf(WireDecodeResult.Message.class, seqRes).message());
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, seqMsg.sequenceId()));

        WireDecodeResult msgRes = decoder.feed(fullFrame.asReadOnlyBuffer(), false);
        WireMessage decodedMsg = assertInstanceOf(WireDecodeResult.Message.class, msgRes).message();
        assertEquals(1, decodedMsg.type());
        assertEquals(1L, assertInstanceOf(ReplayWindow.InboundDecision.Accept.class, window.classifyInbound(true, true)).sequenceId());

        // Now inject terminal close mid-replay and verify zero surviving entries, waiters, timers, and queued writes.
        pump.close();
        pump.close(); // Idempotent!

        assertTrue(window.isClosed());
        assertTrue(resumeStage.toCompletableFuture().isCompletedExceptionally());
        assertTrue(queued.stage().toCompletableFuture().isCompletedExceptionally());
        assertEquals(0, window.snapshot().entryCount());
        assertEquals(0L, window.snapshot().bytes());
        assertEquals(0, window.snapshot().activeWaiters());
        assertEquals(0, scheduler.activeCount());
        assertEquals(0, pump.pumpSnapshot().activeTimers());
        assertEquals(0, pump.pumpSnapshot().queuedPostReplayWrites());

        // Retiring the stalled writer2 callback drops activeLeases to 0.
        writer2.flush(0);
        assertEquals(0, window.snapshot().activeLeases());
    }

    /**
     * Verifies iterative trampoline safety when replaying 2,000 synchronously completing frames in a single pass.
     */
    @Test
    void synchronousReplayTrampolineHandlesDeepBacklogWithoutStackOverflow() throws Exception {
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
        List<HubFailure.Code> failures = new ArrayList<>();

        ReplayWindow window = ReplayWindow.enabled(10_000_000, clock);
        FramedPayload item = ReplayTestHarness.echoInvocation(MessagePackBodyCodec.INSTANCE, "s", "ok");
        for (int i = 0; i < 2_000; i++) {
            window.recordOutbound(item);
        }

        ReplayPump pump = new ReplayPump(window, MessagePackBodyCodec.INSTANCE, scheduler, clock, failures::add);
        ReplayTestHarness.ScriptedWriter syncWriter = new ReplayTestHarness.ScriptedWriter(true);
        assertEquals(
                ReplayPump.ReplayOutcome.COMPLETED,
                pump.startReplay(2L, syncWriter).toCompletableFuture().get());
        assertEquals(2_001, syncWriter.sends().size());
        assertEquals(0, window.snapshot().activeLeases());
        assertTrue(failures.isEmpty());
    }

    /**
     * Verifies pump-level outbound credit timeout (4,999 ms vs 5,000 ms), pre-numbering cancellation in replay and
     * credit queues, post-numbering non-withdrawal, deferred Ack waking blocked writes, and SocketWriter adaptation.
     */
    @Test
    void pumpCreditTimeoutCancellationDeferredCreditWakeAndSocketWriterAdapter() throws Exception {
        // 1. Pump-level outbound credit head-waiter timeout at 4,999 ms vs 5,000 ms.
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100, clock);
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);
            ReplayTestHarness.ScriptedWriter writer = new ReplayTestHarness.ScriptedWriter(true);
            pump.attachInitial(1L, writer);

            pump.submitOutboundTrackable(ReplayTestHarness.sizedPayload(40, (byte) 1));
            pump.submitOutboundTrackable(ReplayTestHarness.sizedPayload(60, (byte) 2));
            pump.submitOutboundTrackable(ReplayTestHarness.sizedPayload(40, (byte) 3));
            ReplayPump.OutboundSubmission blocked =
                    pump.submitOutboundTrackable(ReplayTestHarness.sizedPayload(20, (byte) 4));
            assertFalse(blocked.isNumbered());
            assertEquals(1, window.snapshot().activeWaiters());

            // Stale Ack(0) and insufficient Ack(1) leaving 100 do not restart the 5s clock.
            clock.advanceMillis(3_000L);
            assertInstanceOf(ReplayWindow.AckResult.NoOp.class, pump.onPeerAck(1L, 0L));
            assertInstanceOf(ReplayWindow.AckResult.Applied.class, pump.onPeerAck(1L, 1L));
            scheduler.fireDue();
            assertFalse(blocked.stage().toCompletableFuture().isDone());

            clock.advanceMillis(1_999L);
            scheduler.fireDue();
            assertFalse(blocked.stage().toCompletableFuture().isDone());
            assertTrue(failures.isEmpty());

            clock.advanceMillis(1L);
            scheduler.fireDue();
            assertFailureCode(blocked.stage(), HubFailure.Code.TIMEOUT);
            assertEquals(List.of(HubFailure.Code.TIMEOUT), failures);
            assertEquals(0, scheduler.activeCount());
            assertTrue(window.isClosed());
        }

        // 2. Pre-numbering cancellation during replay leaves zero hole; post-numbering cancellation keeps ledger intact.
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            FramedPayload p1 = ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "1", "a");
            FramedPayload p2 = ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "2", "b");
            FramedPayload p3 = ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "3", "c");
            window.recordOutbound(p1);

            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);
            ReplayTestHarness.ScriptedWriter writer2 = new ReplayTestHarness.ScriptedWriter(false);
            CompletionStage<ReplayPump.ReplayOutcome> stage = pump.startReplay(2L, writer2);
            assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, 1L));

            // Queue p2 and p3 behind replay; cancel p2 before numbering!
            ReplayPump.OutboundSubmission sub2 = pump.submitOutboundTrackable(p2);
            ReplayPump.OutboundSubmission sub3 = pump.submitOutboundTrackable(p3);
            assertTrue(sub2.cancel());
            assertFailureCode(sub2.stage(), HubFailure.Code.CANCELLED);

            writer2.flush(0); // S(1)
            writer2.flush(1); // p1
            assertEquals(ReplayPump.ReplayOutcome.COMPLETED, stage.toCompletableFuture().get());

            // p3 gets sequence #2 with no hole; post-numbering cancel returns false and keeps entry intact.
            assertTrue(sub3.isNumbered());
            assertEquals(2L, sub3.sequenceId());
            assertFalse(sub3.cancel());
            writer2.flush(2); // p3
            assertEquals(3, writer2.sends().size());
            assertArrayEquals(p3.toByteArray(), writer2.sends().get(2).bytes());
            assertEquals(2L, window.snapshot().sent());
            assertTrue(failures.isEmpty());
        }

        // 3. SocketWriter adapter and protocol error termination through ReplayPump.
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);

            List<byte[]> socketFrames = new ArrayList<>();
            io.github.izuloom.korda.signalr.spi.SocketWriter socketWriter =
                    new io.github.izuloom.korda.signalr.spi.SocketWriter() {
                        /**
                         * Captures sent bytes and completes immediately.
                         *
                         * @param format transfer format
                         * @param bytes frame bytes
                         * @return completed stage
                         */
                        @Override
                        public CompletionStage<Void> send(io.github.izuloom.korda.signalr.spi.Format format, ByteBuffer bytes) {
                            byte[] copy = new byte[bytes.remaining()];
                            bytes.duplicate().get(copy);
                            socketFrames.add(copy);
                            return CompletableFuture.completedFuture(null);
                        }

                        /**
                         * Completes close immediately.
                         *
                         * @param code close status code
                         * @param reason close reason
                         * @return completed stage
                         */
                        @Override
                        public CompletionStage<Void> close(int code, String reason) {
                            return CompletableFuture.completedFuture(null);
                        }
                    };

            // Empty initial replay emits S(1) via SocketWriter adapter.
            assertEquals(
                    ReplayPump.ReplayOutcome.COMPLETED,
                    pump.startReplay(2L, socketWriter).toCompletableFuture().get());
            assertEquals(1, socketFrames.size());
            assertArrayEquals(
                    ReplayTestHarness.encode(JsonBodyCodec.INSTANCE, new WireMessage.Sequence(1L)).toByteArray(),
                    socketFrames.get(0));

            // Future peer Sequence(99) terminates pump with PROTOCOL.
            ReplayWindow.ControlResult seqRes = pump.onPeerSequence(2L, 99L);
            assertEquals(
                    HubFailure.Code.PROTOCOL,
                    assertInstanceOf(ReplayWindow.ControlResult.Rejected.class, seqRes).code());
            assertEquals(List.of(HubFailure.Code.PROTOCOL), failures);
            assertTrue(window.isClosed());
            assertEquals(0, scheduler.activeCount());
        }
    }

    /**
     * Verifies that ReplayPump never holds its internal lock while settling receipt or credit-waiter stages,
     * handles rejected timer scheduling without leaking activeTimerCount, and drains detached writes after
     * head-waiter cancellation or deferred Ack credit.
     */
    @Test
    void noLockHeldAcrossFutureSettlementSchedulerRejectionAndDetachedDrain() throws Exception {
        // 1. Callback attached to receipt/submission stage runs strictly outside ReplayPump.lock on onPeerAck.
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);
            ReplayTestHarness.ScriptedWriter writer = new ReplayTestHarness.ScriptedWriter(false);
            pump.attachInitial(1L, writer);

            ReplayPump.OutboundSubmission sub =
                    pump.submitOutboundTrackable(ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "1", "a"));
            assertFalse(sub.stage().toCompletableFuture().isDone());

            CompletableFuture<Boolean> crossThreadProbe = new CompletableFuture<>();
            sub.stage().whenComplete((ignored, err) -> {
                Thread probe = new Thread(() -> {
                    ReplayPump.PumpSnapshot snap = pump.pumpSnapshot();
                    crossThreadProbe.complete(snap.currentEpoch() == 1L);
                });
                probe.start();
                try {
                    probe.join(2_000L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });

            // Acknowledging entry 1 settles sub.stage(); if ReplayPump.lock were held, probe thread would deadlock.
            assertInstanceOf(ReplayWindow.AckResult.Applied.class, pump.onPeerAck(1L, 1L));
            assertTrue(crossThreadProbe.getNow(false), "Receipt settlement must run outside ReplayPump.lock");
            assertTrue(failures.isEmpty());
        }

        // 2. RejectedExecutionException from scheduler terminates cleanly with OVERLOADED and zero leaked timers.
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayPump.TimerScheduler rejectingScheduler = (delayNanos, task) -> {
                throw new java.util.concurrent.RejectedExecutionException("scheduler saturated");
            };
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100_000, clock);
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, rejectingScheduler, clock, failures::add);
            ReplayTestHarness.ScriptedWriter writer = new ReplayTestHarness.ScriptedWriter(true);

            CompletionStage<ReplayPump.ReplayOutcome> stage = pump.startReplay(2L, writer);
            assertFailureCode(stage, HubFailure.Code.OVERLOADED);
            assertEquals(List.of(HubFailure.Code.OVERLOADED), failures);
            assertTrue(window.isClosed());
            assertEquals(0, pump.pumpSnapshot().activeTimers());
        }

        // 3. Detached pending writes drain into ledger when deferred Ack frees credit on detach, and re-arm on cancel.
        {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayTestHarness.FakeScheduler scheduler = new ReplayTestHarness.FakeScheduler(clock);
            List<HubFailure.Code> failures = new ArrayList<>();
            ReplayWindow window = ReplayWindow.enabled(100, clock);
            ReplayPump pump = new ReplayPump(window, JsonBodyCodec.INSTANCE, scheduler, clock, failures::add);

            // Fill above B=100 (40 + 60 + 40 = 140), start replay on epoch 2, receive deferred Ack(2) leaving 40 < 100.
            window.recordOutbound(ReplayTestHarness.sizedPayload(40, (byte) 1));
            window.recordOutbound(ReplayTestHarness.sizedPayload(60, (byte) 2));
            window.recordOutbound(ReplayTestHarness.sizedPayload(40, (byte) 3));
            ReplayTestHarness.ScriptedWriter writer2 = new ReplayTestHarness.ScriptedWriter(false);
            CompletionStage<ReplayPump.ReplayOutcome> stage2 = pump.startReplay(2L, writer2);
            assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, pump.onPeerSequence(2L, 1L));
            assertInstanceOf(ReplayWindow.AckResult.Deferred.class, pump.onPeerAck(2L, 2L));

            // Queue write 4 behind replay barrier, then detach epoch 2 mid-replay:
            // deferred Ack(2) frees credit (bytes=40 < 100) so write 4 immediately numbers and buffers while detached!
            ReplayPump.OutboundSubmission sub4 =
                    pump.submitOutboundTrackable(ReplayTestHarness.sizedPayload(30, (byte) 4));
            assertFalse(sub4.isNumbered());
            assertTrue(pump.detach(2L));
            assertEquals(ReplayPump.ReplayOutcome.DETACHED, stage2.toCompletableFuture().get());
            assertTrue(sub4.isNumbered(), "Detached write should drain into ledger once credit opens");
            assertEquals(4L, sub4.sequenceId());
            assertTrue(sub4.stage().toCompletableFuture().isDone());
            assertEquals(70L, window.snapshot().bytes());
            assertTrue(failures.isEmpty());
        }
    }

    /**
     * Asserts that {@code stage} completed exceptionally with a {@link ReplayException} carrying {@code TIMEOUT}.
     *
     * @param stage replay stage to inspect
     */
    private static void assertTimeoutFailure(CompletionStage<?> stage) {
        assertFailureCode(stage, HubFailure.Code.TIMEOUT);
    }

    /**
     * Asserts that {@code stage} completed exceptionally with a {@link ReplayException} carrying {@code expectedCode}.
     *
     * @param stage completion stage to inspect
     * @param expectedCode expected {@link HubFailure.Code}
     */
    private static void assertFailureCode(CompletionStage<?> stage, HubFailure.Code expectedCode) {
        ExecutionException ex = assertThrows(ExecutionException.class, () -> stage.toCompletableFuture().get());
        ReplayException replayEx = assertInstanceOf(ReplayException.class, ex.getCause());
        assertEquals(expectedCode, replayEx.code());
    }
}
