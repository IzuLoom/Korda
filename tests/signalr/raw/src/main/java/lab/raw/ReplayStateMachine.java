package lab.raw;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Deterministic SignalR stateful reconnect replay state machine and SR-P10 self-verifier.
 * Implements two independent one-based sequence spaces for HubInvocationMessage descendants (types 1..5),
 * Ping/Ack/Sequence/skipped non-counting, cumulative Ack eviction, duplicate receive prefix suppression
 * with repeat-Ack signaling, replacement Sequence validation, and strict greater-than / less-than
 * byte buffer pressure hysteresis matching SR-ACK and ASP.NET Core MessageBuffer.
 */
public final class ReplayStateMachine {
    /** Default SR-ACK and ASP.NET Core unacknowledged replay buffer threshold in bytes. */
    public static final long DEFAULT_BUFFER_LIMIT_BYTES = 100_000L;
    /** Maximum safe JavaScript integer sentinel reserved by SR-ACK. */
    public static final long MAX_SAFE_SENTINEL = 9_007_199_254_740_991L;

    /** Wire encoding label ({@code json} or {@code messagepack}). */
    private final String encoding;
    /** Byte buffer pressure threshold B (default 100,000 bytes). */
    private final long bufferLimitBytes;
    /** Retained unacknowledged outbound entries ordered by ascending sequence number. */
    private final Deque<RetainedEntry> outboundLedger = new ArrayDeque<>();
    /** Pending blocked writers waiting for unacked bytes to drop strictly below {@link #bufferLimitBytes}. */
    private final Deque<CompletableFuture<Void>> pressureWaiters = new ArrayDeque<>();

    /** Last assigned outbound HubInvocationMessage sequence number. */
    private long sent;
    /** Highest outbound sequence number cumulatively acknowledged by peer. */
    private long acked;
    /** Exact sum of framed byte lengths currently retained in {@link #outboundLedger}. */
    private long bufferedBytes;
    /** Implicit sequence number of the next inbound HubInvocationMessage. */
    private long nextInbound = 1L;
    /** Largest accepted inbound sequence number across attachments. */
    private long highInbound;
    /** Highest inbound sequence number whose Ack was flushed. */
    private long advertisedInbound;
    /** Whether a repeated known prefix requires emitting a fresh Ack. */
    private boolean repeatAck;
    /** True on a replacement attachment until the peer's Sequence frame is validated. */
    private boolean awaitingInboundSequence;
    /** True while an outbound replay snapshot is actively flushing. */
    private boolean replaying;
    /** Frozen replay ceiling while {@link #replaying} is active. */
    private long replayCeiling;
    /** Maximum deferred Ack received mid-replay. */
    private long deferredAckDuringReplay;
    /** Terminal closed state. */
    private boolean closed;

    /**
     * Immutable retained outbound entry pairing a sequence number with its exact framed wire bytes.
     *
     * @param sequenceId one-based outbound sequence number
     * @param framedBytes exact immutable framed wire bytes
     */
    public record RetainedEntry(long sequenceId, byte[] framedBytes) {
        /**
         * Defensively copies framed bytes on construction.
         *
         * @param sequenceId sequence number
         * @param framedBytes exact framed wire bytes
         */
        public RetainedEntry {
            framedBytes = framedBytes.clone();
        }

        /**
         * Returns a defensive copy of the retained framed bytes.
         *
         * @return exact framed bytes
         */
        @Override
        public byte[] framedBytes() {
            return framedBytes.clone();
        }
    }

    /**
     * Result of processing one inbound SignalR frame through the replay state machine.
     *
     * @param deliveredToApp true if this frame should be dispatched to application handlers
     * @param assignedSequence one-based sequence number assigned to a counted frame, or 0 for non-counted frames
     * @param deduplicated true if this frame belonged to an already-accepted prefix and was suppressed
     */
    public record InboundOutcome(boolean deliveredToApp, long assignedSequence, boolean deduplicated) {}

    /**
     * Snapshot emitted when replacing the physical transport on an existing logical connection.
     *
     * @param sequenceFrame initial Sequence(floor) wire frame
     * @param replayedEntries ordered retained entries from {@code acked + 1} through {@code sent}
     */
    public record ReplacementSnapshot(byte[] sequenceFrame, List<RetainedEntry> replayedEntries) {
        /**
         * Defensively copies the Sequence frame and freezes the entry list.
         *
         * @param sequenceFrame framed Sequence record
         * @param replayedEntries ordered retained entries
         */
        public ReplacementSnapshot {
            sequenceFrame = sequenceFrame.clone();
            replayedEntries = List.copyOf(replayedEntries);
        }

        /**
         * Returns a defensive copy of the initial Sequence wire frame.
         *
         * @return framed Sequence bytes
         */
        @Override
        public byte[] sequenceFrame() {
            return sequenceFrame.clone();
        }
    }

    /**
     * Creates a new replay state machine with the specified encoding and byte pressure threshold.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param bufferLimitBytes byte threshold B (default 100,000)
     */
    public ReplayStateMachine(String encoding, long bufferLimitBytes) {
        if (bufferLimitBytes <= 0) {
            throw new IllegalArgumentException("bufferLimitBytes must be positive");
        }
        this.encoding = encoding;
        this.bufferLimitBytes = bufferLimitBytes;
    }

    /**
     * Checks whether the next outbound write would block under SR-ACK hysteresis ({@code bufferedBytes > bufferLimitBytes}).
     *
     * @return true if a new outbound counted write must wait for Ack credit
     */
    public boolean isWriteBlocked() {
        return bufferedBytes > bufferLimitBytes;
    }

    /**
     * Registers a waiter future that completes once {@link #bufferedBytes()} drops strictly below {@link #bufferLimitBytes},
     * or fails immediately if the state machine is closed.
     *
     * @return future completing when write pressure clears
     */
    public CompletableFuture<Void> awaitWriteCredit() {
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("Replay state machine closed"));
        }
        if (bufferedBytes <= bufferLimitBytes && pressureWaiters.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> waiter = new CompletableFuture<>();
        pressureWaiters.addLast(waiter);
        return waiter;
    }

    /**
     * Admits an outbound SignalR frame into the replay ledger if it is a HubInvocationMessage descendant (types 1..5).
     * Non-counted frames (Ping, Close, Ack, Sequence, unknown) return 0 without moving {@link #sent()} or charging bytes.
     *
     * @param frame decoded outbound SignalR frame
     * @return assigned sequence number (1..M-1) for counted frames, or 0 for non-counted frames
     * @throws IllegalStateException if closed, buffer pressure is latched, or sequence reaches sentinel M
     */
    public long recordOutbound(SignalRFrame frame) {
        if (closed) {
            throw new IllegalStateException("Cannot send on closed replay state machine");
        }
        if (!frame.isCountedInvocationFamily()) {
            return 0L;
        }
        if (bufferedBytes > bufferLimitBytes) {
            throw new IllegalStateException("Outbound write blocked by unacked buffer pressure: "
                + bufferedBytes + " > " + bufferLimitBytes);
        }
        if (sent + 1 >= MAX_SAFE_SENTINEL) {
            closed = true;
            throw new IllegalStateException("Outbound sequence reached SR-ACK sentinel guard M");
        }
        long id = ++sent;
        byte[] bytes = frame.rawBytes();
        outboundLedger.addLast(new RetainedEntry(id, bytes));
        bufferedBytes += bytes.length;
        return id;
    }

    /**
     * Processes an inbound SignalR frame through the replay receive state machine.
     *
     * @param frame decoded inbound SignalR frame
     * @return {@link InboundOutcome} describing application dispatch vs deduplication
     * @throws IllegalStateException on protocol violation (missing/invalid Sequence, future Ack, etc.)
     */
    public InboundOutcome onInboundFrame(SignalRFrame frame) {
        if (closed) {
            throw new IllegalStateException("Replay state machine is closed");
        }
        if (awaitingInboundSequence) {
            if (frame.messageType() == SignalRFrame.TYPE_CLOSE) {
                close("Peer Close while awaiting Sequence");
                return new InboundOutcome(false, 0L, false);
            }
            if (frame.messageType() != SignalRFrame.TYPE_SEQUENCE) {
                close("Expected Sequence as first frame on replacement connection");
                throw new IllegalStateException("First frame after replacement must be Sequence, got type=" + frame.messageType());
            }
            long seq = frame.sequenceId() == null ? -1L : frame.sequenceId();
            if (seq < 1L || seq > nextInbound || seq >= MAX_SAFE_SENTINEL) {
                close("Invalid inbound Sequence(" + seq + ") with next=" + nextInbound);
                throw new IllegalStateException("Invalid Sequence(" + seq + "): expected 1 <= s <= " + nextInbound);
            }
            nextInbound = seq;
            awaitingInboundSequence = false;
            return new InboundOutcome(false, 0L, false);
        }

        if (frame.messageType() == SignalRFrame.TYPE_SEQUENCE) {
            close("Unexpected duplicate Sequence outside replacement gate");
            throw new IllegalStateException("Unexpected Sequence frame outside replacement gate");
        }
        if (frame.messageType() == SignalRFrame.TYPE_ACK) {
            long ackId = frame.sequenceId() == null ? -1L : frame.sequenceId();
            onInboundAck(ackId);
            return new InboundOutcome(false, 0L, false);
        }
        if (!frame.isCountedInvocationFamily()) {
            return new InboundOutcome(false, 0L, false);
        }

        long id = nextInbound;
        if (id >= MAX_SAFE_SENTINEL) {
            close("Inbound sequence reached SR-ACK sentinel guard M");
            throw new IllegalStateException("Inbound sequence reached sentinel guard");
        }
        if (id <= highInbound) {
            nextInbound = id + 1L;
            if (id == highInbound) {
                repeatAck = true;
            }
            return new InboundOutcome(false, id, true);
        }
        if (id != highInbound + 1L) {
            close("Inbound sequence gap: id=" + id + " high=" + highInbound);
            throw new IllegalStateException("Inbound sequence gap");
        }
        highInbound = id;
        nextInbound = id + 1L;
        return new InboundOutcome(true, id, false);
    }

    /**
     * Processes an inbound cumulative {@code Ack(ackId)}, deferring eviction if outbound replay is in progress.
     *
     * @param ackId peer's cumulative acknowledgement sequence number
     */
    public void onInboundAck(long ackId) {
        long maxValid = replaying ? replayCeiling : sent;
        if (ackId < 0L || ackId > maxValid) {
            close("Invalid Ack(" + ackId + ") outside [0, " + maxValid + "]");
            throw new IllegalStateException("Invalid Ack(" + ackId + "): valid range is 0.." + maxValid);
        }
        if (replaying) {
            deferredAckDuringReplay = Math.max(deferredAckDuringReplay, ackId);
            return;
        }
        applyAckEviction(ackId);
    }

    /**
     * Begins a physical transport replacement by arming the inbound Sequence gate and freezing
     * the outbound replay snapshot ({@code Sequence(acked + 1)} followed by all unacked entries).
     *
     * @return immutable {@link ReplacementSnapshot} to flush on the replacement connection
     */
    public ReplacementSnapshot beginReplacement() {
        if (closed) {
            throw new IllegalStateException("Cannot replace a closed replay session");
        }
        if (replaying && deferredAckDuringReplay > acked) {
            applyAckEviction(deferredAckDuringReplay);
            deferredAckDuringReplay = 0L;
        }
        awaitingInboundSequence = true;
        replaying = true;
        replayCeiling = sent;
        deferredAckDuringReplay = 0L;
        long floor = acked + 1L;
        byte[] seqFrame = SignalRFrame.sequence(encoding, floor);
        List<RetainedEntry> snapshot = new ArrayList<>(outboundLedger);
        return new ReplacementSnapshot(seqFrame, snapshot);
    }

    /**
     * Marks outbound replay snapshot flushing complete and applies any deferred Ack received mid-replay.
     */
    public void finishOutboundReplay() {
        if (!replaying) {
            return;
        }
        replaying = false;
        if (deferredAckDuringReplay > acked) {
            applyAckEviction(deferredAckDuringReplay);
        }
        deferredAckDuringReplay = 0L;
    }

    /**
     * Checks whether a cumulative Ack frame should be emitted on the 1-second Ack tick and returns it if due.
     *
     * @return framed Ack wire bytes, or null when no Ack is due
     */
    public byte[] pollDueAckFrame() {
        if (closed || replaying) {
            return null;
        }
        if (highInbound > 0 && (highInbound > advertisedInbound || repeatAck)) {
            long toAdvertise = highInbound;
            advertisedInbound = toAdvertise;
            repeatAck = false;
            return SignalRFrame.ack(encoding, toAdvertise);
        }
        return null;
    }

    /**
     * Terminates the state machine, releasing all retained entries and cancelling all blocked writers.
     *
     * @param reason diagnostic closure reason
     */
    public void close(String reason) {
        closed = true;
        replaying = false;
        outboundLedger.clear();
        bufferedBytes = 0L;
        IllegalStateException err = new IllegalStateException("Replay closed: " + reason);
        while (!pressureWaiters.isEmpty()) {
            pressureWaiters.pollFirst().completeExceptionally(err);
        }
    }

    /**
     * Returns the last assigned outbound sequence number.
     *
     * @return outbound {@code sent} counter
     */
    public long sent() {
        return sent;
    }

    /**
     * Returns the highest cumulatively acknowledged outbound sequence number.
     *
     * @return outbound {@code acked} counter
     */
    public long acked() {
        return acked;
    }

    /**
     * Returns the exact sum of unacknowledged framed byte lengths currently retained.
     *
     * @return retained byte count
     */
    public long bufferedBytes() {
        return bufferedBytes;
    }

    /**
     * Returns the next expected inbound sequence number.
     *
     * @return inbound {@code next} counter
     */
    public long nextInbound() {
        return nextInbound;
    }

    /**
     * Returns the largest accepted inbound sequence number.
     *
     * @return inbound {@code high} counter
     */
    public long highInbound() {
        return highInbound;
    }

    /**
     * Returns an immutable copy of the currently retained outbound entries.
     *
     * @return retained outbound entries
     */
    public List<RetainedEntry> retainedEntries() {
        return Collections.unmodifiableList(new ArrayList<>(outboundLedger));
    }

    /**
     * Evicts all ledger entries through {@code ackId} inclusive, updates {@link #bufferedBytes},
     * and wakes blocked pressure waiters only once {@code bufferedBytes < bufferLimitBytes}.
     *
     * @param ackId cumulative Ack sequence number
     */
    private void applyAckEviction(long ackId) {
        if (ackId <= acked) {
            return;
        }
        while (!outboundLedger.isEmpty() && outboundLedger.peekFirst().sequenceId() <= ackId) {
            RetainedEntry evicted = outboundLedger.pollFirst();
            bufferedBytes -= evicted.framedBytes().length;
        }
        acked = ackId;
        if (bufferedBytes < bufferLimitBytes) {
            while (!pressureWaiters.isEmpty()) {
                pressureWaiters.pollFirst().complete(null);
            }
        }
    }

    /**
     * Runs the complete deterministic SR-P10 state-machine verification suite across both JSON and MessagePack encodings.
     * Covers numbering, Ping/Ack interleaving, 3-message Ack(1) replacement, all-acked replacement, duplicate receive
     * prefix deduplication + repeat Ack, invalid Sequence rejection, ACK during replay, 23-message / Ack(11) trial,
     * and &gt;100,000-byte unacked buffer pressure block/drain/shutdown checks.
     *
     * @return summary lines of every verified SR-P10 check
     * @throws Exception if any SR-P10 invariant fails
     */
    public static List<String> runDeterministicVerification() throws Exception {
        List<String> summary = new ArrayList<>();
        for (String enc : List.of("json", "messagepack")) {
            // 1. Interleave Ping/Ack without advancing counter; 3 invocations + Ack(1) -> Sequence(2) + exact 2,3 + fresh 4.
            ReplayStateMachine sm = new ReplayStateMachine(enc, DEFAULT_BUFFER_LIMIT_BYTES);
            SignalRFrame ping = parse(enc, SignalRFrame.ping(enc));
            SignalRFrame inv1 = parse(enc, SignalRFrame.invocation(enc, "i1", "Echo", List.of("one"), null));
            SignalRFrame inv2 = parse(enc, SignalRFrame.invocation(enc, "i2", "Echo", List.of("two"), null));
            SignalRFrame inv3 = parse(enc, SignalRFrame.invocation(enc, "i3", "Echo", List.of("three"), null));
            SignalRFrame inv4 = parse(enc, SignalRFrame.invocation(enc, "i4", "Echo", List.of("four"), null));

            check(sm.recordOutbound(ping) == 0L, "Ping must not consume sequence number");
            check(sm.recordOutbound(inv1) == 1L, "First invocation must be #1");
            check(sm.recordOutbound(ping) == 0L, "Interleaved Ping must not advance counter");
            check(sm.recordOutbound(inv2) == 2L, "Second invocation must be #2");
            check(sm.recordOutbound(parse(enc, SignalRFrame.ack(enc, 0))) == 0L, "Ack must not advance counter");
            check(sm.recordOutbound(inv3) == 3L, "Third invocation must be #3");

            sm.onInboundFrame(parse(enc, SignalRFrame.ack(enc, 1)));
            sm.onInboundFrame(parse(enc, SignalRFrame.ack(enc, 1))); // stale duplicate no-op
            sm.onInboundFrame(parse(enc, SignalRFrame.ack(enc, 0))); // stale zero no-op
            check(sm.acked() == 1L && sm.retainedEntries().size() == 2, "Expected 2 unacked entries after Ack(1)");

            ReplacementSnapshot snap1 = sm.beginReplacement();
            SignalRFrame seqFrame = parse(enc, snap1.sequenceFrame());
            check(seqFrame.messageType() == SignalRFrame.TYPE_SEQUENCE && Long.valueOf(2L).equals(seqFrame.sequenceId()),
                "Expected Sequence(2) on replacement");
            check(snap1.replayedEntries().size() == 2
                && Arrays.equals(snap1.replayedEntries().get(0).framedBytes(), inv2.rawBytes())
                && Arrays.equals(snap1.replayedEntries().get(1).framedBytes(), inv3.rawBytes()),
                "Replay bytes for #2 and #3 must match original framed bytes exactly");

            // Test ACK arriving mid-replay: deferred until finishOutboundReplay!
            sm.onInboundFrame(parse(enc, SignalRFrame.sequence(enc, 1)));
            sm.onInboundFrame(parse(enc, SignalRFrame.ack(enc, 3)));
            check(sm.acked() == 1L, "Mid-replay Ack(3) must not evict until snapshot finishes");
            sm.finishOutboundReplay();
            check(sm.acked() == 3L && sm.retainedEntries().isEmpty() && sm.bufferedBytes() == 0L,
                "Deferred Ack(3) must evict once replay completes");

            // All-acked replacement -> Sequence(4) with zero replay, then fresh #4.
            ReplacementSnapshot snapAllAcked = sm.beginReplacement();
            SignalRFrame seq4 = parse(enc, snapAllAcked.sequenceFrame());
            check(Long.valueOf(4L).equals(seq4.sequenceId()) && snapAllAcked.replayedEntries().isEmpty(),
                "All-acked replacement must emit Sequence(4) with zero replay");
            sm.onInboundFrame(parse(enc, SignalRFrame.sequence(enc, 1)));
            sm.finishOutboundReplay();
            check(sm.recordOutbound(inv4) == 4L, "Fresh message after all-acked replacement must be #4");
            summary.add("SR-P10[" + enc + "] 3-msg Ack(1) + mid-replay Ack + all-acked Sequence(4) + fresh #4 passed");

            // 2. Duplicate receive prefix deduplication + repeat Ack + invalid Sequence rejection.
            ReplayStateMachine rx = new ReplayStateMachine(enc, DEFAULT_BUFFER_LIMIT_BYTES);
            check(rx.onInboundFrame(inv1).deliveredToApp(), "Inbound #1 delivered");
            check(rx.onInboundFrame(inv2).deliveredToApp(), "Inbound #2 delivered");
            check(rx.onInboundFrame(inv3).deliveredToApp(), "Inbound #3 delivered");
            check(rx.pollDueAckFrame() != null, "Initial Ack(3) due");
            check(rx.pollDueAckFrame() == null, "Idle tick must emit no duplicate Ack");

            rx.beginReplacement();
            // Reject data before Sequence on replacement.
            expectThrows(() -> {
                ReplayStateMachine bad = new ReplayStateMachine(enc, DEFAULT_BUFFER_LIMIT_BYTES);
                bad.beginReplacement();
                bad.onInboundFrame(inv1);
            }, "Data frame before Sequence must fail");

            // Reject Sequence beyond next receivable ID (next=4 -> reject Sequence(5)).
            expectThrows(() -> {
                ReplayStateMachine bad = new ReplayStateMachine(enc, DEFAULT_BUFFER_LIMIT_BYTES);
                bad.onInboundFrame(inv1);
                bad.onInboundFrame(inv2);
                bad.onInboundFrame(inv3);
                bad.beginReplacement();
                bad.onInboundFrame(parse(enc, SignalRFrame.sequence(enc, 5)));
            }, "Sequence(5) when next=4 must fail");

            // Rewind to Sequence(2): receive 2 and 3 (deduplicated!), verify repeatAck, then receive 4 (delivered!).
            rx.onInboundFrame(parse(enc, SignalRFrame.sequence(enc, 2)));
            rx.finishOutboundReplay();
            InboundOutcome d2 = rx.onInboundFrame(inv2);
            InboundOutcome d3 = rx.onInboundFrame(inv3);
            check(!d2.deliveredToApp() && d2.deduplicated() && !d3.deliveredToApp() && d3.deduplicated(),
                "Replayed prefix #2 and #3 must be deduplicated");
            byte[] repeatAckFrame = rx.pollDueAckFrame();
            check(repeatAckFrame != null && Long.valueOf(3L).equals(parse(enc, repeatAckFrame).sequenceId()),
                "Repeated known prefix must trigger fresh repeat Ack(3)");
            InboundOutcome d4 = rx.onInboundFrame(inv4);
            check(d4.deliveredToApp() && d4.assignedSequence() == 4L, "Fresh #4 after prefix must be delivered");
            summary.add("SR-P10[" + enc + "] duplicate prefix deduplication, repeat Ack(3), and invalid Sequence(5) passed");

            // 3. 23-message / Ack(11) replacement trial.
            ReplayStateMachine batch = new ReplayStateMachine(enc, DEFAULT_BUFFER_LIMIT_BYTES);
            List<byte[]> sentFrames = new ArrayList<>();
            for (int i = 1; i <= 23; i++) {
                byte[] bytes = SignalRFrame.invocation(enc, "m-" + i, "Echo", List.of("payload-" + i), null);
                sentFrames.add(bytes);
                check(batch.recordOutbound(parse(enc, bytes)) == i, "Expected sequential ID " + i);
            }
            batch.onInboundFrame(parse(enc, SignalRFrame.ack(enc, 11)));
            ReplacementSnapshot snap23 = batch.beginReplacement();
            check(Long.valueOf(12L).equals(parse(enc, snap23.sequenceFrame()).sequenceId()),
                "23-msg Ack(11) must emit Sequence(12)");
            check(snap23.replayedEntries().size() == 12, "Expected 12 replayed messages (#12..#23)");
            for (int idx = 0; idx < 12; idx++) {
                RetainedEntry re = snap23.replayedEntries().get(idx);
                check(re.sequenceId() == 12L + idx && Arrays.equals(re.framedBytes(), sentFrames.get(11 + idx)),
                    "Mismatch at replay index " + idx);
            }
            summary.add("SR-P10[" + enc + "] 23-message / Ack(11) replacement trial passed");

            // 4. >100,000-byte unacked buffer pressure block / hysteresis / drain / shutdown checks.
            ReplayStateMachine pressure = new ReplayStateMachine(enc, DEFAULT_BUFFER_LIMIT_BYTES);
            String pad = "x".repeat(25_000);
            int count = 0;
            while (!pressure.isWriteBlocked()) {
                count++;
                pressure.recordOutbound(parse(enc, SignalRFrame.invocation(enc, "p-" + count, "Echo", List.of(pad), null)));
            }
            check(pressure.bufferedBytes() > DEFAULT_BUFFER_LIMIT_BYTES,
                "Buffer must cross 100,000 bytes before blocking: " + pressure.bufferedBytes());
            CompletableFuture<Void> blockedWriter = pressure.awaitWriteCredit();
            check(!blockedWriter.isDone(), "Writer must block once bufferedBytes > 100,000");
            expectThrows(() -> pressure.recordOutbound(inv1), "Direct write while over limit must reject");

            // Exact equality hysteresis check (B=100, sizes 40+60=100 admits 3rd of 40 -> 140 blocks; Ack(1) leaves 100 still blocked; Ack(2) leaves 40 wakes!).
            ReplayStateMachine hyst = new ReplayStateMachine("json", 100L);
            SignalRFrame f40 = parse("json", SignalRFrame.encodeJsonText("{\"type\":1,\"target\":\"E\",\"arguments\":[\"1234\"]}"));
            int f40Len = f40.frameLength();
            ReplayStateMachine exact = new ReplayStateMachine("json", (long) f40Len * 2L);
            exact.recordOutbound(f40); // 1x -> below
            exact.recordOutbound(f40); // 2x -> exact equality (still unblocked for next!)
            check(!exact.isWriteBlocked(), "Exact equality must still allow admitting one more frame");
            exact.recordOutbound(f40); // 3x -> strictly greater than B -> blocks!
            check(exact.isWriteBlocked(), "3x must block");
            CompletableFuture<Void> hystWaiter = exact.awaitWriteCredit();
            exact.onInboundFrame(parse("json", SignalRFrame.ack("json", 1))); // back to exact equality 2x -> waiter stays latched!
            check(!hystWaiter.isDone(), "Latched waiter must remain blocked at exact equality");
            exact.onInboundFrame(parse("json", SignalRFrame.ack("json", 2))); // drops to 1x < B -> wakes!
            hystWaiter.get(1, TimeUnit.SECONDS);

            // Drain pressure buffer on Ack credit.
            pressure.onInboundFrame(parse(enc, SignalRFrame.ack(enc, count)));
            blockedWriter.get(1, TimeUnit.SECONDS);
            check(!pressure.isWriteBlocked() && pressure.bufferedBytes() == 0L, "Pressure waiter must drain on credit");

            // Shutdown cancels a blocked waiter cleanly.
            ReplayStateMachine shutdownSm = new ReplayStateMachine(enc, DEFAULT_BUFFER_LIMIT_BYTES);
            int sc = 0;
            while (!shutdownSm.isWriteBlocked()) {
                sc++;
                shutdownSm.recordOutbound(parse(enc, SignalRFrame.invocation(enc, "s-" + sc, "Echo", List.of(pad), null)));
            }
            CompletableFuture<Void> cancelWaiter = shutdownSm.awaitWriteCredit();
            shutdownSm.close("server-shutdown");
            check(cancelWaiter.isCompletedExceptionally(), "Blocked waiter must fail on shutdown");
            summary.add("SR-P10[" + enc + "] >100,000-byte pressure block, equality hysteresis, drain, and shutdown passed");
        }
        return summary;
    }

    /**
     * Parses raw framed bytes in the specified encoding.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param raw framed bytes
     * @return decoded {@link SignalRFrame}
     */
    private static SignalRFrame parse(String encoding, byte[] raw) {
        return "messagepack".equalsIgnoreCase(encoding)
            ? SignalRFrame.parseMsgPackFrame(raw)
            : SignalRFrame.parseJsonFrame(raw, false);
    }

    /**
     * Asserts an invariant during deterministic verification.
     *
     * @param condition invariant condition
     * @param message diagnostic failure message
     */
    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("SR-P10 assertion failed: " + message);
        }
    }

    /**
     * Asserts that an action throws an exception.
     *
     * @param action action expected to fail
     * @param message diagnostic message if it unexpectedly succeeds
     */
    private static void expectThrows(Runnable action, String message) {
        try {
            action.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new IllegalStateException("SR-P10 expected failure did not occur: " + message);
    }
}
