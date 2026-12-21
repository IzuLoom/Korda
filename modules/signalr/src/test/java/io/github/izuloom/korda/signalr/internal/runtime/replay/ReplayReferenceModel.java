package io.github.izuloom.korda.signalr.internal.runtime.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Independent list-based two-sequence-space reference model for SR-ACK verification.
 *
 * <p>Maintains outbound and inbound sequence counters in plain lists without sharing implementation
 * data structures with {@link ReplayWindow} or {@link ReplayPump}.
 */
final class ReplayReferenceModel {

    /** Maximum safe JavaScript integer reserved as the final next-position sentinel. */
    static final long MAX_SAFE_SEQUENCE = 9_007_199_254_740_991L;

    /** Hard cap on retained unacknowledged outbound entries. */
    static final int MAX_RETAINED_ENTRIES = 65_536;

    /** Monotonic progress timeout in nanoseconds (5 seconds). */
    static final long PROGRESS_TIMEOUT_NANOS = 5_000_000_000L;

    /** Cumulative Ack tick interval in nanoseconds (1 second). */
    static final long ACK_TICK_NANOS = 1_000_000_000L;

    /**
     * Retained outbound frame entry tracked by the independent model.
     *
     * @param sequenceId one-based outbound sequence number
     * @param payload immutable framed bytes
     */
    record ModelEntry(long sequenceId, FramedPayload payload) {}

    /**
     * Blocked outbound credit waiter tracked by the independent model.
     *
     * @param blockedAtNanos monotonic timestamp when the waiter first blocked
     * @param byteLatched whether the waiter blocked due to exceeding the byte threshold
     */
    record ModelWaiter(long blockedAtNanos, boolean byteLatched) {}

    private final boolean enabled;
    private final int bufferLimitBytes;
    private final LongSupplier clock;
    private final List<ModelEntry> entries = new ArrayList<>();
    private final Deque<ModelWaiter> waiters = new ArrayDeque<>();

    private boolean closed;
    private long sent;
    private long acked;
    private long bytes;
    private long next;
    private long high;
    private long advertised;
    private boolean repeatAck;
    private long repeatGeneration;
    private boolean expectingSequence;
    private boolean replayActive;
    private long replayCeiling;
    private long pendingDeferredAck = -1L;
    private boolean detached;
    private boolean hasUndecidedInbound;
    private long currentEpoch = 1L;
    private long nextAckTickNanos;
    private boolean ackInFlight;
    private boolean pendingAckAfterReplay;

    /**
     * Creates an enabled reference model initialized to the canonical SR-ACK starting state.
     *
     * @param bufferLimitBytes positive byte backpressure threshold
     * @param clock monotonic nanosecond clock
     */
    ReplayReferenceModel(int bufferLimitBytes, LongSupplier clock) {
        this(true, bufferLimitBytes, 0L, 0L, 1L, 0L, 0L, clock);
    }

    /**
     * Creates a reference model with explicit initial counters for boundary and sentinel testing.
     *
     * @param enabled whether stateful replay is enabled
     * @param bufferLimitBytes byte backpressure threshold
     * @param sent initial last-assigned outbound sequence number
     * @param acked initial highest acknowledged outbound sequence number
     * @param next initial next expected inbound sequence number
     * @param high initial highest accepted inbound sequence number
     * @param advertised initial highest flushed inbound Ack sequence number
     * @param clock monotonic nanosecond clock
     */
    ReplayReferenceModel(
            boolean enabled,
            int bufferLimitBytes,
            long sent,
            long acked,
            long next,
            long high,
            long advertised,
            LongSupplier clock) {
        this.enabled = enabled;
        this.bufferLimitBytes = bufferLimitBytes;
        this.sent = sent;
        this.acked = acked;
        this.next = next;
        this.high = high;
        this.advertised = advertised;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.nextAckTickNanos = clock.getAsLong() + ACK_TICK_NANOS;
    }

    /**
     * Records an outbound trackable frame in the list model when credit and sequence guards allow it.
     *
     * @param payload immutable framed bytes
     * @return assigned sequence number, or {@code -1} if rejected by the sentinel guard
     */
    long recordOutbound(FramedPayload payload) {
        if (!enabled) {
            return 0L;
        }
        if (closed || sent + 1L >= MAX_SAFE_SEQUENCE) {
            return -1L;
        }
        sent++;
        bytes += payload.length();
        entries.add(new ModelEntry(sent, payload));
        return sent;
    }

    /**
     * Reports whether an unblocked outbound write can enter the list model immediately.
     *
     * @return {@code true} when below or equal to byte threshold, below entry cap, not replaying, and no waiters
     */
    boolean canAdmitOutbound() {
        if (closed) {
            return false;
        }
        if (!enabled) {
            return true;
        }
        return !replayActive && waiters.isEmpty() && bytes <= bufferLimitBytes && entries.size() < MAX_RETAINED_ENTRIES;
    }

    /**
     * Registers a blocked outbound waiter in the list model using the current clock timestamp.
     */
    void enqueueWaiter() {
        waiters.addLast(new ModelWaiter(clock.getAsLong(), bytes > bufferLimitBytes));
    }

    /**
     * Cancels the most recently enqueued waiter in the list model before numbering.
     */
    void cancelLastWaiter() {
        waiters.pollLast();
    }

    /**
     * Processes an inbound Ack in the list model, deferring eviction while replay is active.
     *
     * @param ackId peer-reported cumulative acknowledgment number
     * @return {@code true} if syntactically valid in the current state, {@code false} on protocol violation
     */
    boolean onAck(long ackId) {
        if (!enabled) {
            return true;
        }
        if (closed || expectingSequence) {
            return false;
        }
        long upper = replayActive ? replayCeiling : sent;
        if (ackId < 0L || ackId > upper) {
            return false;
        }
        if (replayActive) {
            if (ackId > acked && ackId > pendingDeferredAck) {
                pendingDeferredAck = ackId;
            }
            return true;
        }
        applyEviction(ackId);
        wakeEligibleWaiter();
        return true;
    }

    /**
     * Arms the replacement inbound Sequence gate and advances the model epoch.
     */
    void beginReplacement() {
        if (!enabled || closed) {
            return;
        }
        if (replayActive) {
            abortReplayOnDetach();
        }
        currentEpoch++;
        detached = false;
        expectingSequence = true;
        hasUndecidedInbound = false;
        if (ackInFlight) {
            ackInFlight = false;
            if (isAckNeeded()) {
                pendingAckAfterReplay = true;
            }
        }
    }

    /**
     * Validates and applies a peer Sequence control frame in the list model.
     *
     * @param sequenceId peer-announced next inbound sequence number
     * @return {@code true} if accepted, {@code false} on protocol violation
     */
    boolean onSequence(long sequenceId) {
        if (!enabled) {
            return true;
        }
        if (closed || !expectingSequence || sequenceId < 1L || sequenceId > next) {
            return false;
        }
        next = sequenceId;
        expectingSequence = false;
        return true;
    }

    /**
     * Classifies an inbound frame in the list model according to SR-ACK duplicate, pause, and sentinel rules.
     *
     * @param trackable {@code true} for Hub types 1 through 5, {@code false} for Ping or Skipped
     * @param canAdmitIngress whether bounded ingress capacity can accept the frame
     * @return model classification label: {@code ACCEPT}, {@code PASS_THROUGH}, {@code DROP_DUPLICATE},
     *     {@code HOLD_UNDECIDED}, or {@code REJECT}
     */
    String classifyInbound(boolean trackable, boolean canAdmitIngress) {
        if (closed) {
            return "REJECT";
        }
        if (!enabled) {
            return trackable ? (canAdmitIngress ? "ACCEPT" : "HOLD_UNDECIDED") : "PASS_THROUGH";
        }
        if (expectingSequence) {
            return "REJECT";
        }
        if (!trackable) {
            return "PASS_THROUGH";
        }
        long id = next;
        if (id <= high) {
            next = id + 1L;
            if (id == high) {
                repeatAck = true;
                repeatGeneration++;
            }
            return "DROP_DUPLICATE";
        }
        if (id != high + 1L || id >= MAX_SAFE_SEQUENCE) {
            return "REJECT";
        }
        if (!canAdmitIngress) {
            hasUndecidedInbound = true;
            return "HOLD_UNDECIDED";
        }
        hasUndecidedInbound = false;
        high = id;
        next = id + 1L;
        return "ACCEPT";
    }

    /**
     * Discards a held undecided inbound frame on transport detach without advancing counters.
     */
    void discardUndecidedOnDetach() {
        hasUndecidedInbound = false;
    }

    /**
     * Evaluates the 1-second cumulative Ack schedule in the list model.
     *
     * @return due Ack sequence number, or {@code -1} if no Ack should be emitted now
     */
    long pollDueAck() {
        if (!enabled || closed) {
            return -1L;
        }
        long now = clock.getAsLong();
        boolean tickReached = (now - nextAckTickNanos) >= 0L;
        if (tickReached) {
            long steps = (now - nextAckTickNanos) / ACK_TICK_NANOS + 1L;
            nextAckTickNanos += steps * ACK_TICK_NANOS;
        }
        if (!isAckNeeded()) {
            pendingAckAfterReplay = false;
            return -1L;
        }
        if (detached || replayActive) {
            if (tickReached) {
                pendingAckAfterReplay = true;
            }
            return -1L;
        }
        if (ackInFlight) {
            return -1L;
        }
        if (!tickReached && !pendingAckAfterReplay) {
            return -1L;
        }
        ackInFlight = true;
        pendingAckAfterReplay = false;
        return high;
    }

    /**
     * Records a flushed Ack on the current epoch in the list model.
     *
     * @param epoch epoch on which the Ack flushed
     * @param ackNumber flushed cumulative Ack number
     * @param capturedRepeatGeneration captured repeat generation at send time
     */
    void onAckFlushed(long epoch, long ackNumber, long capturedRepeatGeneration) {
        if (!enabled || closed || epoch != currentEpoch) {
            return;
        }
        ackInFlight = false;
        if (ackNumber > advertised) {
            advertised = ackNumber;
        }
        if (repeatAck && capturedRepeatGeneration == repeatGeneration) {
            repeatAck = false;
        }
    }

    /**
     * Freezes the current retained suffix for outbound replay.
     *
     * @return immutable list of entries in ascending order from {@code acked + 1} through {@code sent}
     */
    List<ModelEntry> freezeSnapshot() {
        replayActive = true;
        detached = false;
        replayCeiling = sent;
        pendingDeferredAck = -1L;
        return List.copyOf(entries);
    }

    /**
     * Completes an active replay pass and applies any deferred Ack credit.
     */
    void completeReplayPass() {
        replayActive = false;
        if (pendingDeferredAck > acked) {
            applyEviction(pendingDeferredAck);
        }
        pendingDeferredAck = -1L;
        wakeEligibleWaiter();
    }

    /**
     * Aborts an active replay pass on detach and applies any deferred Ack credit.
     */
    void abortReplayOnDetach() {
        replayActive = false;
        detached = true;
        hasUndecidedInbound = false;
        if (ackInFlight) {
            ackInFlight = false;
            if (isAckNeeded()) {
                pendingAckAfterReplay = true;
            }
        }
        if (pendingDeferredAck > acked) {
            applyEviction(pendingDeferredAck);
        }
        pendingDeferredAck = -1L;
        wakeEligibleWaiter();
    }

    /**
     * Closes the list model idempotently and releases all retained entries and waiters.
     */
    void close() {
        closed = true;
        replayActive = false;
        expectingSequence = false;
        hasUndecidedInbound = false;
        ackInFlight = false;
        pendingAckAfterReplay = false;
        pendingDeferredAck = -1L;
        entries.clear();
        waiters.clear();
        bytes = 0L;
    }

    /**
     * Asserts that all seven SR-ACK fields, entry count, waiter count, and lifecycle flags match {@code actual}.
     *
     * @param actual snapshot captured from {@link ReplayWindow#snapshot()}
     */
    void assertMatches(ReplayWindow.Snapshot actual) {
        assertEquals(enabled, actual.enabled(), "enabled mismatch");
        assertEquals(closed, actual.closed(), "closed mismatch");
        assertEquals(sent, actual.sent(), "sent mismatch");
        assertEquals(acked, actual.acked(), "acked mismatch");
        assertEquals(bytes, actual.bytes(), "bytes mismatch");
        assertEquals(next, actual.next(), "next mismatch");
        assertEquals(high, actual.high(), "high mismatch");
        assertEquals(advertised, actual.advertised(), "advertised mismatch");
        assertEquals(repeatAck, actual.repeatAck(), "repeatAck mismatch");
        assertEquals(entries.size(), actual.entryCount(), "entryCount mismatch");
        assertEquals(waiters.size(), actual.activeWaiters(), "activeWaiters mismatch");
        assertEquals(expectingSequence, actual.expectingSequence(), "expectingSequence mismatch");
        assertEquals(replayActive, actual.replayActive(), "replayActive mismatch");
        assertEquals(detached, actual.detached(), "detached mismatch");
        assertEquals(hasUndecidedInbound, actual.hasUndecidedInbound(), "hasUndecidedInbound mismatch");
        assertEquals(pendingDeferredAck, actual.pendingDeferredAck(), "pendingDeferredAck mismatch");
    }

    /**
     * Returns the current repeat generation counter for verifying Ack flush generation matching.
     *
     * @return monotonic repeat generation
     */
    long repeatGeneration() {
        return repeatGeneration;
    }

    /**
     * Returns the current epoch tracked by the model.
     *
     * @return current epoch number
     */
    long currentEpoch() {
        return currentEpoch;
    }

    /**
     * Returns a defensive copy of the retained entries currently held in the list model.
     *
     * @return immutable copy of retained entries
     */
    List<ModelEntry> entries() {
        return List.copyOf(entries);
    }

    /**
     * Evicts all entries with sequence number at most {@code targetAck} and subtracts their exact byte lengths.
     *
     * @param targetAck cumulative acknowledged sequence number
     */
    private void applyEviction(long targetAck) {
        if (targetAck <= acked) {
            return;
        }
        int removeCount = 0;
        for (ModelEntry entry : entries) {
            if (entry.sequenceId() <= targetAck) {
                bytes -= entry.payload().length();
                removeCount++;
            } else {
                break;
            }
        }
        if (removeCount > 0) {
            entries.subList(0, removeCount).clear();
        }
        acked = targetAck;
    }

    /**
     * Pops the head waiter if current credit satisfies hysteresis and entry-cap requirements.
     */
    private void wakeEligibleWaiter() {
        if (closed || replayActive || waiters.isEmpty()) {
            return;
        }
        ModelWaiter head = waiters.peekFirst();
        boolean bytesOk = head.byteLatched() ? bytes < bufferLimitBytes : bytes <= bufferLimitBytes;
        if (bytesOk && entries.size() < MAX_RETAINED_ENTRIES) {
            waiters.pollFirst();
        }
    }

    /**
     * Reports whether an Ack is currently needed for a positive received sequence number.
     *
     * @return {@code true} when {@code high > 0} and either {@code high > advertised} or {@code repeatAck} is armed
     */
    private boolean isAckNeeded() {
        return high > 0L && (high > advertised || repeatAck);
    }
}
