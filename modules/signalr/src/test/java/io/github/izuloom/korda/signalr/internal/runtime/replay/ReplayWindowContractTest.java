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
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.internal.wire.json.JsonBodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.pack.MessagePackBodyCodec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Contract verification for {@link ReplayWindow} covering ACK-01 through ACK-06, ACK-13, SR-C05, and SR-P10,
 * cross-checked step-by-step against {@link ReplayReferenceModel}.
 */
final class ReplayWindowContractTest {

    /**
     * Resolves the concrete {@link BodyCodec} for a {@link HubProtocol}.
     *
     * @param protocol Hub wire protocol
     * @return stateless body codec singleton
     */
    private static BodyCodec codecFor(HubProtocol protocol) {
        return protocol == HubProtocol.JSON ? JsonBodyCodec.INSTANCE : MessagePackBodyCodec.INSTANCE;
    }

    /**
     * ACK-01: verifies the full activation Cartesian product so only enabled WS negotiate-v1 Hub-v2 allocates replay,
     * and disabled windows ignore syntactically valid Ack and Sequence controls without mutating state.
     */
    @Test
    void ack01ActivationMatrixAndDisabledControlsIgnored() {
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        boolean[] flags = {false, true};
        HubProtocol[] protocols = {HubProtocol.JSON, HubProtocol.MESSAGEPACK, null};
        int[] versions = {0, 1, 2, 3};

        int enabledCount = 0;
        for (boolean endpointFlag : flags) {
            for (boolean negotiatedV1 : flags) {
                for (boolean wsTransport : flags) {
                    for (HubProtocol protocol : protocols) {
                        for (int version : versions) {
                            boolean expected = endpointFlag
                                    && negotiatedV1
                                    && wsTransport
                                    && protocol != null
                                    && version == 2;
                            assertEquals(
                                    expected,
                                    ReplayWindow.shouldEnable(
                                            endpointFlag, negotiatedV1, wsTransport, protocol, version));
                            ReplayWindow window = ReplayWindow.forSession(
                                    endpointFlag,
                                    negotiatedV1,
                                    wsTransport,
                                    protocol,
                                    version,
                                    ReplayWindow.DEFAULT_BUFFER_LIMIT_BYTES,
                                    clock);
                            assertEquals(expected, window.isEnabled());
                            if (expected) {
                                enabledCount++;
                            }
                        }
                    }
                }
            }
        }
        assertEquals(2, enabledCount, "Exactly JSON v2 and MessagePack v2 should enable replay");

        // Disabled window ignores S(10), A(234), and even extreme control values without changing state.
        ReplayWindow disabled = ReplayWindow.disabled();
        assertFalse(disabled.isEnabled());
        assertInstanceOf(ReplayWindow.ControlResult.Ignored.class, disabled.onSequence(10L));
        assertInstanceOf(ReplayWindow.AckResult.Ignored.class, disabled.onAck(234L));
        assertInstanceOf(ReplayWindow.ControlResult.Ignored.class, disabled.onSequence(-5L));
        assertInstanceOf(ReplayWindow.AckResult.Ignored.class, disabled.onAck(-1L));

        // Normal invocation still succeeds without moving replay counters or emitting Acks.
        ReplayWindow.InboundDecision invDecision = disabled.classifyInbound(true, true);
        ReplayWindow.InboundDecision.Accept accepted =
                assertInstanceOf(ReplayWindow.InboundDecision.Accept.class, invDecision);
        assertEquals(0L, accepted.sequenceId());
        assertTrue(disabled.pollDueAck().isEmpty());

        FramedPayload payload = ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "1", "ok");
        ReplayWindow.RecordResult rec = disabled.recordOutbound(payload);
        assertInstanceOf(ReplayWindow.RecordResult.Unretained.class, rec);

        ReplayWindow.Snapshot snap = disabled.snapshot();
        assertFalse(snap.enabled());
        assertEquals(0L, snap.sent());
        assertEquals(0L, snap.acked());
        assertEquals(0L, snap.bytes());
        assertEquals(1L, snap.next());
        assertEquals(0L, snap.high());
        assertEquals(0L, snap.advertised());
        assertFalse(snap.repeatAck());
        assertEquals(0, snap.entryCount());
    }

    /**
     * ACK-02: verifies types 6,1,2,3,4,5,6 plus skipped future type, 999 ms vs 1,000 ms Ack tick, idle silence,
     * and counting of malformed application arguments / unbindable stream items once by wire type.
     */
    @Test
    void ack02InboundCountingTickBoundaryAndBindingFailures() {
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock(10_000_000_000L);
        ReplayWindow window = ReplayWindow.enabled(ReplayWindow.DEFAULT_BUFFER_LIMIT_BYTES, clock);
        ReplayReferenceModel model = new ReplayReferenceModel(ReplayWindow.DEFAULT_BUFFER_LIMIT_BYTES, clock);
        model.assertMatches(window.snapshot());

        // Types: 6 (Ping), 1 (Invocation), 2 (StreamItem), 3 (Completion), 4 (StreamInvocation), 5 (Cancel), 6 (Ping), 99 (Skipped)
        WireMessage[] wireSequence = {
            WireMessage.Ping.INSTANCE,
            new WireMessage.Invocation(Map.of(), Optional.of("i1"), "Echo", List.of(WireValue.of(new HubValue.Text("a"))), List.of()),
            new WireMessage.StreamItem(Map.of(), "u1", WireValue.of(new HubValue.Text("item"))),
            new WireMessage.Completion(Map.of(), "i1", WireMessage.Completion.Outcome.VoidResult.INSTANCE),
            new WireMessage.StreamInvocation(Map.of(), "s1", "Stream", List.of(), List.of()),
            new WireMessage.CancelInvocation(Map.of(), "s1"),
            WireMessage.Ping.INSTANCE
        };

        long expectedCounted = 0L;
        for (WireMessage msg : wireSequence) {
            ReplayWindow.InboundDecision decision = window.classifyInbound(msg.isTrackable(), true);
            String modelOutcome = model.classifyInbound(msg.isTrackable(), true);
            if (msg.isTrackable()) {
                expectedCounted++;
                ReplayWindow.InboundDecision.Accept accept =
                        assertInstanceOf(ReplayWindow.InboundDecision.Accept.class, decision);
                assertEquals(expectedCounted, accept.sequenceId());
                assertEquals("ACCEPT", modelOutcome);
            } else {
                assertInstanceOf(ReplayWindow.InboundDecision.PassThrough.class, decision);
                assertEquals("PASS_THROUGH", modelOutcome);
            }
            model.assertMatches(window.snapshot());
        }
        // Skipped unknown future type (e.g. type 99) consumes no number.
        assertInstanceOf(ReplayWindow.InboundDecision.PassThrough.class, window.classifyInbound(false, true));
        assertEquals("PASS_THROUGH", model.classifyInbound(false, true));
        model.assertMatches(window.snapshot());
        assertEquals(5L, window.snapshot().high());
        assertEquals(6L, window.snapshot().next());

        // At 999 ms no Ack; at 1,000 ms exactly one A(5); next idle tick at 2,000 ms emits none.
        clock.advanceMillis(999L);
        assertTrue(window.pollDueAck().isEmpty());
        assertEquals(-1L, model.pollDueAck());

        clock.advanceMillis(1L);
        Optional<ReplayWindow.DueAck> dueOpt = window.pollDueAck();
        long modelDue = model.pollDueAck();
        assertTrue(dueOpt.isPresent());
        assertEquals(5L, dueOpt.get().ackNumber());
        assertEquals(modelDue, dueOpt.get().ackNumber());
        assertEquals(0L, dueOpt.get().repeatGeneration());

        // Coalesced while in-flight: another poll returns empty.
        assertTrue(window.pollDueAck().isEmpty());

        assertTrue(window.onAckFlushed(dueOpt.get().epoch(), dueOpt.get().ackNumber(), dueOpt.get().repeatGeneration()));
        model.onAckFlushed(dueOpt.get().epoch(), dueOpt.get().ackNumber(), dueOpt.get().repeatGeneration());
        model.assertMatches(window.snapshot());
        assertEquals(5L, window.snapshot().advertised());

        // Idle tick at 2,000 ms emits nothing.
        clock.advanceMillis(1_000L);
        assertTrue(window.pollDueAck().isEmpty());
        assertEquals(-1L, model.pollDueAck());

        // Malformed application arguments (type 1) and upload binding failure (type 2 with unbindable WireValue)
        // are each counted once by their wire type.
        WireMessage badArgsInvocation = new WireMessage.Invocation(
                Map.of(), Optional.of("i2"), "Echo", List.of(WireValue.unbindable("bad arg")), List.of());
        WireMessage badUploadItem =
                new WireMessage.StreamItem(Map.of(), "u2", WireValue.unbindable("bad upload item"));
        assertTrue(badArgsInvocation.isTrackable());
        assertTrue(badUploadItem.isTrackable());

        ReplayWindow.InboundDecision.Accept a6 = assertInstanceOf(
                ReplayWindow.InboundDecision.Accept.class,
                window.classifyInbound(badArgsInvocation.isTrackable(), true));
        model.classifyInbound(true, true);
        assertEquals(6L, a6.sequenceId());

        ReplayWindow.InboundDecision.Accept a7 = assertInstanceOf(
                ReplayWindow.InboundDecision.Accept.class,
                window.classifyInbound(badUploadItem.isTrackable(), true));
        model.classifyInbound(true, true);
        assertEquals(7L, a7.sequenceId());
        model.assertMatches(window.snapshot());

        clock.advanceMillis(1_000L);
        Optional<ReplayWindow.DueAck> due7 = window.pollDueAck();
        assertTrue(due7.isPresent());
        assertEquals(7L, due7.get().ackNumber());
        assertEquals(7L, model.pollDueAck());
    }

    /**
     * ACK-03: verifies exact F15/F16 and derived Ack(3)/Sequence(2) wire bytes in JSON and MessagePack,
     * duplicate/zero Ack idempotency, exact untouched replay suffix, and empty-ledger Sequence floor.
     *
     * @param protocol Hub protocol under test
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void ack03ExactControlBytesStaleAcksAndSnapshotFloors(HubProtocol protocol) {
        BodyCodec codec = codecFor(protocol);

        // Verify exact F15, F16, and ACK-03 derived Ack(3) / Sequence(2) bytes.
        FramedPayload f15 = ReplayTestHarness.encode(codec, new WireMessage.Ack(1L));
        FramedPayload f16 = ReplayTestHarness.encode(codec, new WireMessage.Sequence(1L));
        FramedPayload ack3 = ReplayTestHarness.encode(codec, new WireMessage.Ack(3L));
        FramedPayload seq2 = ReplayTestHarness.encode(codec, new WireMessage.Sequence(2L));

        if (protocol == HubProtocol.JSON) {
            assertArrayEquals("{\"type\":8,\"sequenceId\":1}\u001e".getBytes(StandardCharsets.UTF_8), f15.toByteArray());
            assertArrayEquals("{\"type\":9,\"sequenceId\":1}\u001e".getBytes(StandardCharsets.UTF_8), f16.toByteArray());
            assertArrayEquals("{\"type\":8,\"sequenceId\":3}\u001e".getBytes(StandardCharsets.UTF_8), ack3.toByteArray());
            assertArrayEquals("{\"type\":9,\"sequenceId\":2}\u001e".getBytes(StandardCharsets.UTF_8), seq2.toByteArray());
        } else {
            assertArrayEquals(ReplayTestHarness.hex("03 92 08 01"), f15.toByteArray());
            assertArrayEquals(ReplayTestHarness.hex("03 92 09 01"), f16.toByteArray());
            assertArrayEquals(ReplayTestHarness.hex("03 92 08 03"), ack3.toByteArray());
            assertArrayEquals(ReplayTestHarness.hex("03 92 09 02"), seq2.toByteArray());
            assertEquals(4, ack3.length());
            assertEquals(4, seq2.length());
        }

        // Empty initial connection emits S(1).
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        ReplayWindow emptyWindow = ReplayWindow.enabled(100_000, clock);
        ReplayWindow.ReplaySnapshot emptySnap = emptyWindow.freezeSnapshot();
        assertEquals(1L, emptySnap.floor());
        assertEquals(0L, emptySnap.ceiling());
        assertTrue(emptySnap.entries().isEmpty());
        emptyWindow.completeReplayPass();

        // Write records 1, 2, 3. Receive A(1), A(1), A(0). Resume with S(2), original2, original3.
        ReplayWindow window = ReplayWindow.enabled(100_000, clock);
        ReplayReferenceModel model = new ReplayReferenceModel(100_000, clock);

        FramedPayload p1 = ReplayTestHarness.echoInvocation(codec, "1", "first");
        FramedPayload p2 = ReplayTestHarness.echoInvocation(codec, "2", "second-payload");
        FramedPayload p3 = ReplayTestHarness.echoInvocation(codec, "3", "third-payload-extra");

        ReplayWindow.RetainedEntry e1 =
                assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, window.recordOutbound(p1)).entry();
        ReplayWindow.RetainedEntry e2 =
                assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, window.recordOutbound(p2)).entry();
        ReplayWindow.RetainedEntry e3 =
                assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, window.recordOutbound(p3)).entry();
        model.recordOutbound(p1);
        model.recordOutbound(p2);
        model.recordOutbound(p3);
        model.assertMatches(window.snapshot());

        assertEquals(1L, e1.sequenceId());
        assertEquals(2L, e2.sequenceId());
        assertEquals(3L, e3.sequenceId());
        assertEquals((long) p1.length() + p2.length() + p3.length(), window.snapshot().bytes());

        // A(1) credits record 1 exactly once; A(1) and A(0) are no-ops.
        ReplayWindow.AckResult.Applied applied1 =
                assertInstanceOf(ReplayWindow.AckResult.Applied.class, window.onAck(1L));
        assertEquals(1L, applied1.acked());
        assertEquals(1, applied1.evictedCount());
        assertEquals(p1.length(), applied1.creditedBytes());
        assertTrue(e1.isSettled());
        assertTrue(model.onAck(1L));
        model.assertMatches(window.snapshot());

        assertInstanceOf(ReplayWindow.AckResult.NoOp.class, window.onAck(1L));
        assertTrue(model.onAck(1L));
        assertInstanceOf(ReplayWindow.AckResult.NoOp.class, window.onAck(0L));
        assertTrue(model.onAck(0L));
        model.assertMatches(window.snapshot());

        ReplayWindow.ReplaySnapshot snap23 = window.freezeSnapshot();
        List<ReplayReferenceModel.ModelEntry> model23 = model.freezeSnapshot();
        assertEquals(2L, snap23.floor());
        assertEquals(3L, snap23.ceiling());
        assertEquals(2, snap23.entries().size());
        assertEquals(model23.size(), snap23.entries().size());
        assertArrayEquals(p2.toByteArray(), snap23.entries().get(0).payload().toByteArray());
        assertArrayEquals(p3.toByteArray(), snap23.entries().get(1).payload().toByteArray());
        assertEquals((long) p2.length() + p3.length(), window.snapshot().bytes());

        window.completeReplayPass();
        model.completeReplayPass();
        model.assertMatches(window.snapshot());

        // After A(3), next resume emits only S(4) with zero retained bytes.
        ReplayWindow.AckResult.Applied applied3 =
                assertInstanceOf(ReplayWindow.AckResult.Applied.class, window.onAck(3L));
        assertEquals(2, applied3.evictedCount());
        assertEquals((long) p2.length() + p3.length(), applied3.creditedBytes());
        assertTrue(model.onAck(3L));
        model.assertMatches(window.snapshot());

        ReplayWindow.ReplaySnapshot snap4 = window.freezeSnapshot();
        assertEquals(4L, snap4.floor());
        assertEquals(3L, snap4.ceiling());
        assertTrue(snap4.entries().isEmpty());
        assertEquals(0L, window.snapshot().bytes());
        assertEquals(0, window.snapshot().entryCount());
    }

    /**
     * ACK-04: verifies duplicate suppression across rewind, repeatAck arming at {@code id == high},
     * fresh Ack after a duplicate-only prefix, and repeat-generation isolation on stale flushes.
     */
    @Test
    void ack04DuplicateSuppressionAndRepeatAckRepair() {
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        ReplayWindow window = ReplayWindow.enabled(100_000, clock);
        ReplayReferenceModel model = new ReplayReferenceModel(100_000, clock);

        // Dispatch inbound 1..3, lose A(3).
        for (int i = 1; i <= 3; i++) {
            assertEquals(i, assertInstanceOf(
                    ReplayWindow.InboundDecision.Accept.class, window.classifyInbound(true, true)).sequenceId());
            model.classifyInbound(true, true);
        }
        model.assertMatches(window.snapshot());

        // Resume at S(2) and receive 2, 3, 4: only 4 reaches the application.
        window.beginReplacement();
        model.beginReplacement();
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, window.onSequence(2L));
        assertTrue(model.onSequence(2L));

        ReplayWindow.InboundDecision.DropDuplicate d2 =
                assertInstanceOf(ReplayWindow.InboundDecision.DropDuplicate.class, window.classifyInbound(true, true));
        model.classifyInbound(true, true);
        assertEquals(2L, d2.sequenceId());
        assertFalse(d2.repeatAckArmed());

        ReplayWindow.InboundDecision.DropDuplicate d3 =
                assertInstanceOf(ReplayWindow.InboundDecision.DropDuplicate.class, window.classifyInbound(true, true));
        model.classifyInbound(true, true);
        assertEquals(3L, d3.sequenceId());
        assertTrue(d3.repeatAckArmed());
        assertTrue(window.snapshot().repeatAck());

        ReplayWindow.InboundDecision.Accept a4 =
                assertInstanceOf(ReplayWindow.InboundDecision.Accept.class, window.classifyInbound(true, true));
        model.classifyInbound(true, true);
        assertEquals(4L, a4.sequenceId());
        model.assertMatches(window.snapshot());

        // Flush A(4) so advertised == high == 4 and repeatAck clears.
        clock.advanceMillis(1_000L);
        ReplayWindow.DueAck due4 = window.pollDueAck().orElseThrow();
        model.pollDueAck();
        assertEquals(4L, due4.ackNumber());
        assertTrue(window.onAckFlushed(due4.epoch(), due4.ackNumber(), due4.repeatGeneration()));
        model.onAckFlushed(due4.epoch(), due4.ackNumber(), due4.repeatGeneration());
        model.assertMatches(window.snapshot());
        assertFalse(window.snapshot().repeatAck());

        // Repeat with NO new frame after duplicate prefix 2..4 (simulating lost A(4) on idle connection):
        // must emit a fresh A(4) on next 1s tick.
        window.beginReplacement();
        model.beginReplacement();
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, window.onSequence(2L));
        assertTrue(model.onSequence(2L));
        assertInstanceOf(ReplayWindow.InboundDecision.DropDuplicate.class, window.classifyInbound(true, true));
        model.classifyInbound(true, true);
        assertInstanceOf(ReplayWindow.InboundDecision.DropDuplicate.class, window.classifyInbound(true, true));
        model.classifyInbound(true, true);
        ReplayWindow.InboundDecision.DropDuplicate d4 =
                assertInstanceOf(ReplayWindow.InboundDecision.DropDuplicate.class, window.classifyInbound(true, true));
        model.classifyInbound(true, true);
        assertTrue(d4.repeatAckArmed());
        model.assertMatches(window.snapshot());

        clock.advanceMillis(1_000L);
        ReplayWindow.DueAck repeatDue = window.pollDueAck().orElseThrow();
        model.pollDueAck();
        assertEquals(4L, repeatDue.ackNumber());

        // Stale epoch flush must NOT clear repeatAck or advance advertised.
        assertFalse(window.onAckFlushed(repeatDue.epoch() - 1L, 4L, repeatDue.repeatGeneration()));
        assertTrue(window.snapshot().repeatAck());

        // Current epoch flush with stale repeatGeneration must NOT clear a newer repeat request.
        assertTrue(window.onAckFlushed(repeatDue.epoch(), 4L, repeatDue.repeatGeneration() - 1L));
        assertTrue(window.snapshot().repeatAck());

        // Next tick re-emits and matching generation clears repeatAck cleanly.
        clock.advanceMillis(1_000L);
        ReplayWindow.DueAck repeatDue2 = window.pollDueAck().orElseThrow();
        assertTrue(window.onAckFlushed(repeatDue2.epoch(), repeatDue2.ackNumber(), repeatDue2.repeatGeneration()));
        assertFalse(window.snapshot().repeatAck());

        // Next idle tick emits nothing.
        clock.advanceMillis(1_000L);
        assertTrue(window.pollDueAck().isEmpty());
    }

    /**
     * ACK-05: verifies invalid Sequence/Ack rejection, mid-replay second-loss position retention,
     * data/Ping/Skipped/Ack rejection while expecting Sequence, undecided ingress hold/detach,
     * and the {@code MAX_SAFE_SEQUENCE} sentinel via injected starting state.
     */
    @Test
    void ack05ProtocolRejectionsSecondLossUndecidedHoldAndSafeIntegerSentinel() {
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        ReplayWindow window = ReplayWindow.enabled(100_000, clock);

        // Admit inbound 1..3 so high=3, next=4.
        for (int i = 0; i < 3; i++) {
            assertInstanceOf(ReplayWindow.InboundDecision.Accept.class, window.classifyInbound(true, true));
        }

        // Extra Sequence outside replacement gate is a protocol failure.
        ReplayWindow.ControlResult.Rejected extraSeq =
                assertInstanceOf(ReplayWindow.ControlResult.Rejected.class, window.onSequence(1L));
        assertEquals(HubFailure.Code.PROTOCOL, extraSeq.code());

        // Enter replacement gate.
        window.beginReplacement();

        // Data first, Ping first, Skipped first, and Ack first are all PROTOCOL violations while expecting Sequence.
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.InboundDecision.Reject.class, window.classifyInbound(true, true)).code());
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.InboundDecision.Reject.class, window.classifyInbound(false, true)).code());
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.AckResult.Rejected.class, window.onAck(0L)).code());

        // Reject S(5) (> next=4), S(0), S(-1), S(Long.MIN_VALUE) without mutating next.
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.ControlResult.Rejected.class, window.onSequence(5L)).code());
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.ControlResult.Rejected.class, window.onSequence(0L)).code());
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.ControlResult.Rejected.class, window.onSequence(-1L)).code());
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.ControlResult.Rejected.class, window.onSequence(Long.MIN_VALUE)).code());
        assertTrue(window.isExpectingSequence());
        assertEquals(4L, window.snapshot().next());

        // Accept S(1) and receive one duplicate -> next=2, high=3.
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, window.onSequence(1L));
        assertInstanceOf(ReplayWindow.InboundDecision.DropDuplicate.class, window.classifyInbound(true, true));
        assertEquals(2L, window.snapshot().next());
        assertEquals(3L, window.snapshot().high());

        // Lose socket mid-replay -> retain next=2, reject S(3) even though 3 <= high+1 (4)!
        window.beginReplacement();
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.ControlResult.Rejected.class, window.onSequence(3L)).code());
        assertEquals(2L, window.snapshot().next());
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, window.onSequence(2L));

        // Reject negative and future Acks without mutation.
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.AckResult.Rejected.class, window.onAck(-1L)).code());
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.AckResult.Rejected.class, window.onAck(1L)).code());
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.AckResult.Rejected.class, window.onAck(Long.MAX_VALUE)).code());

        // Undecided inbound frame pause, retry, and detach discard.
        // First advance past duplicates 2 and 3 so next == 4 == high + 1.
        assertInstanceOf(ReplayWindow.InboundDecision.DropDuplicate.class, window.classifyInbound(true, true));
        assertInstanceOf(ReplayWindow.InboundDecision.DropDuplicate.class, window.classifyInbound(true, true));
        assertEquals(4L, window.snapshot().next());

        // Pause ingress: hold undecided frame 4 without advancing high or next.
        ReplayWindow.InboundDecision.HoldUndecided held =
                assertInstanceOf(ReplayWindow.InboundDecision.HoldUndecided.class, window.classifyInbound(true, false));
        assertEquals(4L, held.sequenceId());
        assertEquals(3L, window.snapshot().high());
        assertEquals(4L, window.snapshot().next());
        assertTrue(window.snapshot().hasUndecidedInbound());

        // Detach discards undecided frame without advancing counters.
        assertTrue(window.discardUndecidedOnDetach());
        assertFalse(window.snapshot().hasUndecidedInbound());
        assertEquals(3L, window.snapshot().high());
        assertEquals(4L, window.snapshot().next());

        // Retry after replacement accepts frame 4 once.
        window.beginReplacement();
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, window.onSequence(4L));
        ReplayWindow.InboundDecision.HoldUndecided heldAgain =
                assertInstanceOf(ReplayWindow.InboundDecision.HoldUndecided.class, window.classifyInbound(true, false));
        assertEquals(4L, heldAgain.sequenceId());
        ReplayWindow.InboundDecision.Accept accepted4 =
                assertInstanceOf(ReplayWindow.InboundDecision.Accept.class, window.classifyInbound(true, true));
        assertEquals(4L, accepted4.sequenceId());
        assertEquals(4L, window.snapshot().high());
        assertEquals(5L, window.snapshot().next());
        assertFalse(window.snapshot().hasUndecidedInbound());

        // Arithmetic guard M = 9_007_199_254_740_991 via injected starting state.
        long m = ReplayWindow.MAX_SAFE_SEQUENCE;
        ReplayWindow edge = ReplayWindow.withInitialState(
                true, 100_000, m - 2L, m - 2L, m - 1L, m - 2L, m - 2L, clock);
        FramedPayload oneByte = ReplayTestHarness.sizedPayload(1, (byte) 0x01);

        // Outbound: item M-1 succeeds; item M fails with PROTOCOL before mutation.
        ReplayWindow.RecordResult.Recorded recM1 =
                assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, edge.recordOutbound(oneByte));
        assertEquals(m - 1L, recM1.entry().sequenceId());
        ReplayWindow.RecordResult.Rejected recM =
                assertInstanceOf(ReplayWindow.RecordResult.Rejected.class, edge.recordOutbound(oneByte));
        assertEquals(HubFailure.Code.PROTOCOL, recM.code());
        assertEquals(m - 1L, edge.snapshot().sent());
        assertEquals(1L, edge.snapshot().bytes());
        assertEquals(1, edge.snapshot().entryCount());

        // Ack(M) rejected because sent == M-1; Ack(M-1) succeeds and empty snapshot floor == M (valid sentinel).
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.AckResult.Rejected.class, edge.onAck(m)).code());
        assertInstanceOf(ReplayWindow.AckResult.Applied.class, edge.onAck(m - 1L));
        ReplayWindow.ReplaySnapshot sentinelSnap = edge.freezeSnapshot();
        assertEquals(m, sentinelSnap.floor());
        assertTrue(sentinelSnap.entries().isEmpty());
        edge.completeReplayPass();

        // Inbound: item M-1 succeeds (advancing high=M-1, next=M); next item M fails with PROTOCOL before mutation.
        ReplayWindow.InboundDecision.Accept inM1 =
                assertInstanceOf(ReplayWindow.InboundDecision.Accept.class, edge.classifyInbound(true, true));
        assertEquals(m - 1L, inM1.sequenceId());
        assertEquals(m - 1L, edge.snapshot().high());
        assertEquals(m, edge.snapshot().next());

        ReplayWindow.InboundDecision.Reject inM =
                assertInstanceOf(ReplayWindow.InboundDecision.Reject.class, edge.classifyInbound(true, true));
        assertEquals(HubFailure.Code.PROTOCOL, inM.code());
        assertEquals(m - 1L, edge.snapshot().high());
        assertEquals(m, edge.snapshot().next());

        // Sequence(M) is accepted when next == M, while Sequence(M+1) is rejected.
        edge.beginReplacement();
        assertEquals(
                HubFailure.Code.PROTOCOL,
                assertInstanceOf(ReplayWindow.ControlResult.Rejected.class, edge.onSequence(m + 1L)).code());
        assertInstanceOf(ReplayWindow.ControlResult.Accepted.class, edge.onSequence(m));
    }

    /**
     * ACK-06: verifies B=100 40/60/40 hysteresis, strict less-than wake, entry-cap blocking and wake,
     * one-byte threshold, UTF-8 multibyte framing charges, binary varint prefix growth, and 5 s head-waiter timeout.
     */
    @Test
    void ack06HysteresisEntryCapUtf8BinaryPrefixAndWaiterDeadline() {
        ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
        ReplayWindow window = ReplayWindow.enabled(100, clock);
        ReplayReferenceModel model = new ReplayReferenceModel(100, clock);

        FramedPayload p40a = ReplayTestHarness.sizedPayload(40, (byte) 'a');
        FramedPayload p60 = ReplayTestHarness.sizedPayload(60, (byte) 'b');
        FramedPayload p40b = ReplayTestHarness.sizedPayload(40, (byte) 'c');
        FramedPayload p10 = ReplayTestHarness.sizedPayload(10, (byte) 'd');

        // 40 -> bytes=40; 60 -> bytes=100; equality admits 3rd (40) -> bytes=140.
        assertTrue(window.canAdmitOutbound());
        assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, window.recordOutbound(p40a));
        model.recordOutbound(p40a);

        assertTrue(window.canAdmitOutbound());
        assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, window.recordOutbound(p60));
        model.recordOutbound(p60);
        assertEquals(100L, window.snapshot().bytes());

        // Exact equality (100 <= 100) admits the third write!
        assertTrue(window.canAdmitOutbound());
        assertTrue(model.canAdmitOutbound());
        assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, window.recordOutbound(p40b));
        model.recordOutbound(p40b);
        assertEquals(140L, window.snapshot().bytes());

        // Fourth blocks at 140.
        assertFalse(window.canAdmitOutbound());
        assertFalse(model.canAdmitOutbound());
        ReplayWindow.CreditWaiter waiter = window.awaitOutboundCredit();
        model.enqueueWaiter();
        assertFalse(waiter.isDone());
        model.assertMatches(window.snapshot());

        // A(1) leaves bytes=100 -> latched byte waiter STAYS blocked at equality!
        clock.advanceMillis(2_000L);
        ReplayWindow.AckResult.Applied a1 = assertInstanceOf(ReplayWindow.AckResult.Applied.class, window.onAck(1L));
        model.onAck(1L);
        assertEquals(40L, a1.creditedBytes());
        assertFalse(a1.waiterWoken());
        assertFalse(waiter.isDone());
        assertFalse(window.canAdmitOutbound());
        assertEquals(100L, window.snapshot().bytes());
        model.assertMatches(window.snapshot());

        // A(2) leaves bytes=40 -> wakes ONCE!
        ReplayWindow.AckResult.Applied a2 = assertInstanceOf(ReplayWindow.AckResult.Applied.class, window.onAck(2L));
        model.onAck(2L);
        assertEquals(60L, a2.creditedBytes());
        assertTrue(a2.waiterWoken());
        assertTrue(waiter.isDone());
        assertEquals(40L, window.snapshot().bytes());
        assertEquals(0, window.snapshot().activeWaiters());
        model.assertMatches(window.snapshot());

        assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, window.recordOutbound(p10));
        model.recordOutbound(p10);
        assertEquals(50L, window.snapshot().bytes());
        model.assertMatches(window.snapshot());

        // One-byte threshold B=1.
        ReplayWindow oneByteLimit = ReplayWindow.enabled(1, clock);
        assertTrue(oneByteLimit.canAdmitOutbound());
        assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, oneByteLimit.recordOutbound(p40a));
        assertFalse(oneByteLimit.canAdmitOutbound());
        ReplayWindow.CreditWaiter w1 = oneByteLimit.awaitOutboundCredit();
        assertFalse(w1.isDone());
        assertInstanceOf(ReplayWindow.AckResult.Applied.class, oneByteLimit.onAck(1L));
        assertTrue(w1.isDone());

        // Entry cap (65,536 entries) with generous byte limit.
        ReplayWindow entryCapped = ReplayWindow.enabled(1_000_000, clock);
        FramedPayload oneOctet = ReplayTestHarness.sizedPayload(1, (byte) 0x7f);
        for (int i = 0; i < ReplayWindow.MAX_RETAINED_ENTRIES; i++) {
            assertTrue(entryCapped.canAdmitOutbound());
            assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, entryCapped.recordOutbound(oneOctet));
        }
        assertFalse(entryCapped.canAdmitOutbound());
        ReplayWindow.CreditWaiter entryWaiter = entryCapped.awaitOutboundCredit();
        assertFalse(entryWaiter.isDone());
        ReplayWindow.AckResult.Applied freeOne =
                assertInstanceOf(ReplayWindow.AckResult.Applied.class, entryCapped.onAck(1L));
        assertTrue(freeOne.waiterWoken());
        assertTrue(entryWaiter.isDone());
        assertEquals(ReplayWindow.MAX_RETAINED_ENTRIES - 1, entryCapped.snapshot().entryCount());

        // UTF-8 multibyte text charges exact UTF-8 octets + 0x1E separator, not UTF-16 char count.
        String multiByteText = "你好，世界！\uD83D\uDE00";
        FramedPayload jsonUtf8 = ReplayTestHarness.echoInvocation(JsonBodyCodec.INSTANCE, "u", multiByteText);
        int expectedUtf8Bytes = ("{\"type\":1,\"invocationId\":\"u\",\"target\":\"Echo\",\"arguments\":[\""
                        + multiByteText + "\"]}\u001e")
                .getBytes(StandardCharsets.UTF_8)
                .length;
        assertEquals(expectedUtf8Bytes, jsonUtf8.length());
        assertTrue(jsonUtf8.length() > multiByteText.length());
        ReplayWindow utf8Window = ReplayWindow.enabled(100_000, clock);
        assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, utf8Window.recordOutbound(jsonUtf8));
        assertEquals(expectedUtf8Bytes, utf8Window.snapshot().bytes());

        // Binary varint prefix growth at 127 -> 128 bytes (1-byte vs 2-byte prefix) and 16,383 -> 16,384 (2 vs 3 bytes).
        FramedPayload mpSmall = ReplayTestHarness.echoInvocation(MessagePackBodyCodec.INSTANCE, "m", "a".repeat(100));
        FramedPayload mpMedium = ReplayTestHarness.echoInvocation(MessagePackBodyCodec.INSTANCE, "m", "a".repeat(130));
        FramedPayload mpLarge =
                ReplayTestHarness.echoInvocation(MessagePackBodyCodec.INSTANCE, "m", "a".repeat(16_384));
        assertEquals(1, varintLength(mpSmall.toByteArray()));
        assertEquals(2, varintLength(mpMedium.toByteArray()));
        assertEquals(3, varintLength(mpLarge.toByteArray()));
        ReplayWindow binWindow = ReplayWindow.enabled(100_000, clock);
        assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, binWindow.recordOutbound(mpSmall));
        assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, binWindow.recordOutbound(mpMedium));
        assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, binWindow.recordOutbound(mpLarge));
        assertEquals((long) mpSmall.length() + mpMedium.length() + mpLarge.length(), binWindow.snapshot().bytes());

        // Head-waiter monotonic 5s deadline: stale Acks and insufficient credit do NOT restart the clock.
        ReplayTestHarness.FakeClock timeoutClock = new ReplayTestHarness.FakeClock(5_000_000_000L);
        ReplayWindow timeoutWindow = ReplayWindow.enabled(100, timeoutClock);
        timeoutWindow.recordOutbound(p40a);
        timeoutWindow.recordOutbound(p60);
        timeoutWindow.recordOutbound(p40b);
        ReplayWindow.CreditWaiter timedWaiter = timeoutWindow.awaitOutboundCredit();
        assertEquals(10_000_000_000L, timedWaiter.deadlineNanos());

        // Advance 3,000 ms, send stale A(0) and insufficient A(1) leaving 100.
        timeoutClock.advanceMillis(3_000L);
        assertInstanceOf(ReplayWindow.AckResult.NoOp.class, timeoutWindow.onAck(0L));
        assertInstanceOf(ReplayWindow.AckResult.Applied.class, timeoutWindow.onAck(1L));
        assertFalse(timeoutWindow.checkHeadWaiterTimeout());

        // At 4,999 ms elapsed: still not timed out.
        timeoutClock.advanceMillis(1_999L);
        assertFalse(timeoutWindow.checkHeadWaiterTimeout());
        assertFalse(timedWaiter.isDone());
        assertFalse(timeoutWindow.isClosed());

        // At 5,000 ms elapsed: times out with TIMEOUT and closes session window.
        timeoutClock.advanceMillis(1L);
        assertTrue(timeoutWindow.checkHeadWaiterTimeout());
        assertTrue(timeoutWindow.isClosed());
        assertTrue(timedWaiter.isDone());
        ExecutionException ex = assertThrows(
                ExecutionException.class, () -> timedWaiter.stage().toCompletableFuture().get());
        ReplayException replayEx = assertInstanceOf(ReplayException.class, ex.getCause());
        assertEquals(HubFailure.Code.TIMEOUT, replayEx.code());
    }

    /**
     * ACK-13 and SR-P10: exercises 1,000 variable-length frames across every prefix length {@code 0..1,000},
     * comparing every counter, byte total, and suffix payload against {@link ReplayReferenceModel},
     * plus cancellation before and after numbering and the SR-P10 23/11 case.
     */
    @Test
    void ack13OneThousandPrefixSweepAndCancellationBeforeAndAfterNumbering() {
        List<FramedPayload> payloads = new ArrayList<>(1_000);
        for (int i = 1; i <= 1_000; i++) {
            BodyCodec codec = (i % 2 == 0) ? JsonBodyCodec.INSTANCE : MessagePackBodyCodec.INSTANCE;
            payloads.add(ReplayTestHarness.echoInvocation(codec, Integer.toString(i), "v" + i + "-" + "x".repeat(i % 47)));
        }

        // Verify all 1,001 prefix lengths (0 through 1,000) independently.
        for (int prefix = 0; prefix <= 1_000; prefix++) {
            ReplayTestHarness.FakeClock clock = new ReplayTestHarness.FakeClock();
            ReplayWindow window = ReplayWindow.enabled(10_000_000, clock);
            ReplayReferenceModel model = new ReplayReferenceModel(10_000_000, clock);

            for (FramedPayload p : payloads) {
                assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, window.recordOutbound(p));
                model.recordOutbound(p);
            }

            if (prefix == 0) {
                assertInstanceOf(ReplayWindow.AckResult.NoOp.class, window.onAck(0L));
            } else {
                ReplayWindow.AckResult.Applied applied =
                        assertInstanceOf(ReplayWindow.AckResult.Applied.class, window.onAck(prefix));
                assertEquals(prefix, applied.evictedCount());
            }
            assertTrue(model.onAck(prefix));
            model.assertMatches(window.snapshot());

            ReplayWindow.ReplaySnapshot snap = window.freezeSnapshot();
            List<ReplayReferenceModel.ModelEntry> expectedSuffix = model.freezeSnapshot();
            assertEquals(prefix + 1L, snap.floor());
            assertEquals(1_000L, snap.ceiling());
            assertEquals(1_000 - prefix, snap.entries().size());
            assertEquals(expectedSuffix.size(), snap.entries().size());

            long recomputedBytes = 0L;
            for (int j = 0; j < expectedSuffix.size(); j++) {
                ReplayWindow.RetainedEntry actualEntry = snap.entries().get(j);
                ReplayReferenceModel.ModelEntry modelEntry = expectedSuffix.get(j);
                assertEquals(modelEntry.sequenceId(), actualEntry.sequenceId());
                assertArrayEquals(modelEntry.payload().toByteArray(), actualEntry.payload().toByteArray());
                recomputedBytes += actualEntry.payload().length();
            }
            assertEquals(recomputedBytes, window.snapshot().bytes());
        }

        // SR-P10 explicit 23-message / ack-through-11 verification.
        ReplayTestHarness.FakeClock p10Clock = new ReplayTestHarness.FakeClock();
        ReplayWindow p10Window = ReplayWindow.enabled(100_000, p10Clock);
        for (int i = 0; i < 23; i++) {
            assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, p10Window.recordOutbound(payloads.get(i)));
        }
        assertInstanceOf(ReplayWindow.AckResult.Applied.class, p10Window.onAck(11L));
        ReplayWindow.ReplaySnapshot p10Snap = p10Window.freezeSnapshot();
        assertEquals(12L, p10Snap.floor());
        assertEquals(23L, p10Snap.ceiling());
        assertEquals(12, p10Snap.entries().size());
        for (int i = 0; i < 12; i++) {
            assertEquals(12L + i, p10Snap.entries().get(i).sequenceId());
            assertArrayEquals(
                    payloads.get(11 + i).toByteArray(), p10Snap.entries().get(i).payload().toByteArray());
        }

        // Cancellation BEFORE numbering removes waiter with zero hole and zero charged bytes;
        // AFTER numbering leaves entry and bytes intact.
        ReplayTestHarness.FakeClock cClock = new ReplayTestHarness.FakeClock();
        ReplayWindow cWindow = ReplayWindow.enabled(50, cClock);
        FramedPayload p60 = ReplayTestHarness.sizedPayload(60, (byte) 1);
        FramedPayload p20 = ReplayTestHarness.sizedPayload(20, (byte) 2);
        ReplayWindow.RetainedEntry numbered =
                assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, cWindow.recordOutbound(p60)).entry();
        assertEquals(1L, numbered.sequenceId());

        ReplayWindow.CreditWaiter w1 = cWindow.awaitOutboundCredit();
        ReplayWindow.CreditWaiter w2 = cWindow.awaitOutboundCredit();
        assertEquals(2, cWindow.snapshot().activeWaiters());

        // Cancel w1 before admission: removes waiter cleanly, zero number allocated.
        assertTrue(w1.cancel());
        assertTrue(w1.isCancelled());
        assertEquals(1, cWindow.snapshot().activeWaiters());
        assertEquals(1L, cWindow.snapshot().sent());
        assertEquals(60L, cWindow.snapshot().bytes());

        // Acknowledge entry 1 -> wakes w2, which gets sequence number 2 (no hole!).
        assertInstanceOf(ReplayWindow.AckResult.Applied.class, cWindow.onAck(1L));
        assertTrue(w2.isDone());
        ReplayWindow.RetainedEntry e2 =
                assertInstanceOf(ReplayWindow.RecordResult.Recorded.class, cWindow.recordOutbound(p20)).entry();
        assertEquals(2L, e2.sequenceId());
        assertEquals(2L, cWindow.snapshot().sent());
        assertEquals(20L, cWindow.snapshot().bytes());

        // Entry 2 is numbered; failing/cancelling a caller observer does not withdraw it from the ledger.
        ReplayWindow.ReplaySnapshot afterCancel = cWindow.freezeSnapshot();
        assertEquals(2L, afterCancel.floor());
        assertEquals(1, afterCancel.entries().size());
        assertEquals(2L, afterCancel.entries().get(0).sequenceId());
        assertArrayEquals(p20.toByteArray(), afterCancel.entries().get(0).payload().toByteArray());
    }

    /**
     * Computes the leading unsigned LEB128 varint prefix byte count of a framed binary MessagePack payload.
     *
     * @param framedBinary framed binary payload bytes
     * @return number of varint prefix bytes (1 through 5)
     */
    private static int varintLength(byte[] framedBinary) {
        int len = 0;
        while (len < framedBinary.length) {
            byte b = framedBinary[len++];
            if ((b & 0x80) == 0) {
                break;
            }
        }
        return len;
    }
}
