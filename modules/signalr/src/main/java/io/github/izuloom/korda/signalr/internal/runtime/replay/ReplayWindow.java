package io.github.izuloom.korda.signalr.internal.runtime.replay;

import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Per-session SR-ACK stateful reconnect replay window maintaining two independent one-based sequence spaces,
 * a lazy chunked ledger of immutable framed outbound payloads, hysteresis-bounded credit accounting,
 * 1-second cumulative Ack scheduling, and deferred Ack eviction across replay passes.
 *
 * <p>All external futures are settled outside the internal state lock so callbacks never re-enter under a lock.
 */
public final class ReplayWindow {

    /** Maximum safe JavaScript integer ({@code 2^53 - 1}) reserved as the final next-position sentinel. */
    public static final long MAX_SAFE_SEQUENCE = 9_007_199_254_740_991L;

    /** Maximum number of retained unacknowledged outbound entries per session. */
    public static final int MAX_RETAINED_ENTRIES = 65_536;

    /** Monotonic progress deadline for backpressure waiters, replay flushes, and controls (5 seconds). */
    public static final long PROGRESS_TIMEOUT_NANOS = 5_000_000_000L;

    /** Cumulative Ack evaluation cadence from handshake activation (1 second). */
    public static final long ACK_TICK_NANOS = 1_000_000_000L;

    /** Default per-session outbound replay byte threshold ({@code B = 100,000} bytes). */
    public static final int DEFAULT_BUFFER_LIMIT_BYTES = 100_000;

    /** Number of entries per lazily allocated ledger chunk. */
    private static final int CHUNK_SIZE = 64;

    private final Object lock = new Object();
    private final boolean enabled;
    private final int bufferLimitBytes;
    private final LongSupplier nanoClock;
    private final ChunkedLedger ledger = new ChunkedLedger();
    private final Deque<CreditWaiter> waiters = new ArrayDeque<>();
    private final AtomicInteger activeLeases = new AtomicInteger();

    private boolean closed;
    private long sent;
    private long acked;
    private long bytes;
    private long next;
    private long high;
    private long advertised;
    private boolean repeatAck;
    private long repeatGeneration;

    private long currentEpoch = 1L;
    private boolean expectingSequence;
    private boolean replayActive;
    private long replayCeiling;
    private long pendingDeferredAck = -1L;
    private boolean detached;
    private boolean hasUndecidedInbound;

    private long nextAckTickNanos;
    private boolean ackInFlight;
    private boolean pendingAckAfterReplay;

    /**
     * Creates a replay window with explicit configuration and starting counters.
     *
     * @param enabled whether stateful reconnect replay is enabled
     * @param bufferLimitBytes byte backpressure threshold (positive when enabled)
     * @param sent initial last-assigned outbound sequence number
     * @param acked initial highest cumulatively acknowledged outbound sequence number
     * @param next initial expected next inbound sequence number
     * @param high initial highest accepted inbound sequence number
     * @param advertised initial highest flushed inbound Ack sequence number
     * @param nanoClock monotonic nanosecond clock
     */
    private ReplayWindow(
            boolean enabled,
            int bufferLimitBytes,
            long sent,
            long acked,
            long next,
            long high,
            long advertised,
            LongSupplier nanoClock) {
        this.enabled = enabled;
        this.bufferLimitBytes = bufferLimitBytes;
        this.sent = sent;
        this.acked = acked;
        this.next = next;
        this.high = high;
        this.advertised = advertised;
        this.nanoClock = nanoClock;
        this.nextAckTickNanos = nanoClock.getAsLong() + ACK_TICK_NANOS;
    }

    /**
     * Creates a disabled replay window that consumes syntactically valid Ack and Sequence controls as no-ops
     * without allocating replay storage or changing counters.
     *
     * @return disabled replay window
     */
    public static ReplayWindow disabled() {
        return new ReplayWindow(false, 0, 0L, 0L, 1L, 0L, 0L, System::nanoTime);
    }

    /**
     * Creates an enabled replay window initialized to the canonical SR-ACK starting counters.
     *
     * @param bufferLimitBytes positive byte backpressure threshold {@code B}
     * @param nanoClock monotonic nanosecond clock
     * @return enabled replay window
     * @throws NullPointerException if {@code nanoClock} is null
     * @throws IllegalArgumentException if {@code bufferLimitBytes < 1}
     */
    public static ReplayWindow enabled(int bufferLimitBytes, LongSupplier nanoClock) {
        return withInitialState(true, bufferLimitBytes, 0L, 0L, 1L, 0L, 0L, nanoClock);
    }

    /**
     * Creates a replay window with explicit initial counters for boundary and safe-integer sentinel verification.
     *
     * @param enabled whether replay is active
     * @param bufferLimitBytes byte backpressure threshold (must be positive when enabled, non-negative when disabled)
     * @param sent initial outbound last-assigned sequence number ({@code 0 <= sent < MAX_SAFE_SEQUENCE})
     * @param acked initial outbound cumulatively acknowledged sequence number (must equal {@code sent} for an empty ledger)
     * @param next initial next inbound sequence number ({@code 1 <= next <= high + 1})
     * @param high initial highest accepted inbound sequence number ({@code 0 <= high < MAX_SAFE_SEQUENCE})
     * @param advertised initial highest flushed inbound Ack number ({@code 0 <= advertised <= high})
     * @param nanoClock monotonic nanosecond clock
     * @return configured replay window
     * @throws NullPointerException if {@code nanoClock} is null
     * @throws IllegalArgumentException if any counter or threshold violates SR-ACK invariants
     */
    public static ReplayWindow withInitialState(
            boolean enabled,
            int bufferLimitBytes,
            long sent,
            long acked,
            long next,
            long high,
            long advertised,
            LongSupplier nanoClock) {
        Objects.requireNonNull(nanoClock, "nanoClock");
        if (enabled && bufferLimitBytes < 1) {
            throw new IllegalArgumentException("bufferLimitBytes must be at least 1 when replay is enabled");
        }
        if (!enabled && bufferLimitBytes < 0) {
            throw new IllegalArgumentException("bufferLimitBytes must not be negative");
        }
        if (sent < 0L || sent >= MAX_SAFE_SEQUENCE) {
            throw new IllegalArgumentException("sent out of range: " + sent);
        }
        if (acked < 0L || acked != sent) {
            throw new IllegalArgumentException("acked must equal sent for initial empty ledger");
        }
        if (high < 0L || high >= MAX_SAFE_SEQUENCE) {
            throw new IllegalArgumentException("high out of range: " + high);
        }
        if (next < 1L || next > high + 1L) {
            throw new IllegalArgumentException("next out of range: " + next);
        }
        if (advertised < 0L || advertised > high) {
            throw new IllegalArgumentException("advertised out of range: " + advertised);
        }
        return new ReplayWindow(enabled, bufferLimitBytes, sent, acked, next, high, advertised, nanoClock);
    }

    /**
     * Evaluates the SR-ACK activation rule: replay enables only when endpoint policy permits it, negotiate v1
     * established a private token with an affirmative stateful response, WebSockets is selected, and the Hub
     * handshake selected JSON or MessagePack version 2.
     *
     * @param endpointStatefulReconnectEnabled endpoint policy flag
     * @param negotiatedV1WithStatefulAck whether negotiate v1 established a stateful private token
     * @param webSocketTransport whether the active transport is WebSockets
     * @param protocol negotiated Hub wire protocol, or null if none
     * @param hubProtocolVersion negotiated Hub protocol version
     * @return {@code true} if and only if stateful replay must be enabled
     */
    public static boolean shouldEnable(
            boolean endpointStatefulReconnectEnabled,
            boolean negotiatedV1WithStatefulAck,
            boolean webSocketTransport,
            HubProtocol protocol,
            int hubProtocolVersion) {
        return endpointStatefulReconnectEnabled
                && negotiatedV1WithStatefulAck
                && webSocketTransport
                && (protocol == HubProtocol.JSON || protocol == HubProtocol.MESSAGEPACK)
                && hubProtocolVersion == 2;
    }

    /**
     * Allocates either an enabled or disabled {@link ReplayWindow} according to {@link #shouldEnable}.
     *
     * @param endpointStatefulReconnectEnabled endpoint policy flag
     * @param negotiatedV1WithStatefulAck whether negotiate v1 established a stateful private token
     * @param webSocketTransport whether the active transport is WebSockets
     * @param protocol negotiated Hub wire protocol, or null if none
     * @param hubProtocolVersion negotiated Hub protocol version
     * @param bufferLimitBytes positive byte backpressure threshold when enabled
     * @param nanoClock monotonic nanosecond clock
     * @return enabled window when all activation criteria hold, or a disabled window otherwise
     */
    public static ReplayWindow forSession(
            boolean endpointStatefulReconnectEnabled,
            boolean negotiatedV1WithStatefulAck,
            boolean webSocketTransport,
            HubProtocol protocol,
            int hubProtocolVersion,
            int bufferLimitBytes,
            LongSupplier nanoClock) {
        if (shouldEnable(
                endpointStatefulReconnectEnabled,
                negotiatedV1WithStatefulAck,
                webSocketTransport,
                protocol,
                hubProtocolVersion)) {
            return enabled(bufferLimitBytes, nanoClock);
        }
        return disabled();
    }

    /**
     * Returns whether stateful reconnect replay is enabled on this window.
     *
     * @return {@code true} when enabled, {@code false} when disabled
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Returns whether this replay window has been terminally closed.
     *
     * @return {@code true} after {@link #close()} has been invoked
     */
    public boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    /**
     * Returns whether the inbound replacement Sequence gate is currently armed.
     *
     * @return {@code true} while awaiting the peer's initial replacement Sequence message
     */
    public boolean isExpectingSequence() {
        synchronized (lock) {
            return expectingSequence;
        }
    }

    /**
     * Returns whether an outbound replay pass is currently active.
     *
     * @return {@code true} between {@link #freezeSnapshot()} and replay completion or abort
     */
    public boolean isReplayActive() {
        synchronized (lock) {
            return replayActive;
        }
    }

    /**
     * Returns whether the logical session is currently detached from a physical transport.
     *
     * @return {@code true} while detached
     */
    public boolean isDetached() {
        synchronized (lock) {
            return detached;
        }
    }

    /**
     * Returns the current monotonic transport epoch recognized by this window.
     *
     * @return current epoch number
     */
    public long currentEpoch() {
        synchronized (lock) {
            return currentEpoch;
        }
    }

    /**
     * Returns the configured outbound byte backpressure threshold {@code B}.
     *
     * @return byte threshold in octets, or {@code 0} when disabled
     */
    public int bufferLimitBytes() {
        return bufferLimitBytes;
    }

    /**
     * Returns the monotonic nanosecond timestamp of the next scheduled 1-second Ack tick.
     *
     * @return next Ack tick timestamp in nanoseconds
     */
    public long nextAckTickNanos() {
        synchronized (lock) {
            return nextAckTickNanos;
        }
    }

    /**
     * Returns the monotonic deadline of the current head outbound credit waiter, if any.
     *
     * @return head waiter deadline in nanoseconds, or empty when no waiter is queued
     */
    public OptionalLong headWaiterDeadlineNanos() {
        synchronized (lock) {
            CreditWaiter head = waiters.peekFirst();
            return head == null ? OptionalLong.empty() : OptionalLong.of(head.deadlineNanos());
        }
    }

    /**
     * Captures a consistent point-in-time snapshot of all seven SR-ACK fields, entry count, waiter count,
     * active lease count, and lifecycle flags.
     *
     * @return immutable replay window snapshot
     */
    public Snapshot snapshot() {
        synchronized (lock) {
            return new Snapshot(
                    enabled,
                    closed,
                    sent,
                    acked,
                    bytes,
                    next,
                    high,
                    advertised,
                    repeatAck,
                    ledger.size(),
                    waiters.size(),
                    activeLeases.get(),
                    currentEpoch,
                    expectingSequence,
                    replayActive,
                    detached,
                    hasUndecidedInbound,
                    pendingDeferredAck);
        }
    }

    /**
     * Advances the transport epoch by one, applies any deferred Ack from an interrupted replay pass,
     * discards any held undecided inbound frame, and arms the inbound replacement Sequence gate.
     *
     * @return new active epoch number, or the unchanged epoch when disabled or closed
     */
    public long beginReplacement() {
        List<RetainedEntry> evicted = null;
        CreditWaiter woken = null;
        long newEpoch;
        synchronized (lock) {
            if (!enabled || closed) {
                return currentEpoch;
            }
            if (replayActive) {
                evicted = applyDeferredAckLocked();
                replayActive = false;
            }
            currentEpoch++;
            newEpoch = currentEpoch;
            detached = false;
            expectingSequence = true;
            hasUndecidedInbound = false;
            if (ackInFlight) {
                ackInFlight = false;
                if (isAckNeededLocked()) {
                    pendingAckAfterReplay = true;
                }
            }
            woken = pollEligibleWaiterLocked();
        }
        completeEvictedReceipts(evicted);
        completeWaiter(woken);
        return newEpoch;
    }

    /**
     * Installs an explicit strictly newer replacement epoch, applying any deferred Ack from an interrupted replay
     * pass, discarding any held undecided inbound frame, and arming the inbound replacement Sequence gate.
     *
     * @param newEpoch strictly increasing replacement epoch identifier
     * @return {@code true} if installed, or {@code false} if stale ({@code newEpoch <= currentEpoch}), disabled, or closed
     */
    public boolean beginReplacement(long newEpoch) {
        ReplacementOutcome outcome = beginReplacementDeferred(newEpoch);
        outcome.effects().settle();
        return outcome.installed();
    }

    /**
     * Installs an explicit strictly newer replacement epoch while returning deferred receipt and waiter settlements
     * so callers holding an outer lock can settle all futures outside every lock.
     *
     * @param newEpoch strictly increasing replacement epoch identifier
     * @return installation flag paired with deferred settlements
     */
    ReplacementOutcome beginReplacementDeferred(long newEpoch) {
        List<RetainedEntry> evicted = null;
        CreditWaiter woken = null;
        synchronized (lock) {
            if (!enabled || closed || newEpoch <= currentEpoch) {
                return new ReplacementOutcome(false, DeferredEffects.NONE);
            }
            if (replayActive) {
                evicted = applyDeferredAckLocked();
                replayActive = false;
            }
            currentEpoch = newEpoch;
            detached = false;
            expectingSequence = true;
            hasUndecidedInbound = false;
            if (ackInFlight) {
                ackInFlight = false;
                if (isAckNeededLocked()) {
                    pendingAckAfterReplay = true;
                }
            }
            woken = pollEligibleWaiterLocked();
        }
        return new ReplacementOutcome(true, new DeferredEffects(evicted, woken, null));
    }

    /**
     * Processes an inbound {@code Sequence(sequenceId)} control frame, accepting it once per replacement only when
     * {@code 1 <= sequenceId <= next}.
     *
     * @param sequenceId peer-supplied starting sequence number
     * @return accepted, ignored (when disabled), or rejected with {@link HubFailure.Code#PROTOCOL}
     */
    public ControlResult onSequence(long sequenceId) {
        synchronized (lock) {
            if (!enabled) {
                return ControlResult.Ignored.INSTANCE;
            }
            if (closed) {
                return new ControlResult.Rejected(HubFailure.Code.DISCONNECTED, "Replay window is closed");
            }
            if (!expectingSequence) {
                return new ControlResult.Rejected(
                        HubFailure.Code.PROTOCOL, "Unexpected Sequence message outside replacement gate");
            }
            if (sequenceId < 1L || sequenceId > next) {
                return new ControlResult.Rejected(
                        HubFailure.Code.PROTOCOL, "Sequence ID outside permitted inbound domain");
            }
            next = sequenceId;
            expectingSequence = false;
            return new ControlResult.Accepted(sequenceId);
        }
    }

    /**
     * Classifies a decoded non-Close, non-Sequence, non-Ack inbound frame (including Skipped unknown types and Ping).
     *
     * <p>Enforces the replacement Sequence gate, drops duplicates with {@code id <= high} (setting {@code repeatAck}
     * when {@code id == high}), guards against the {@link #MAX_SAFE_SEQUENCE} sentinel before mutation, and holds an
     * undecided frame without advancing counters when {@code canAdmitIngress} is {@code false}.
     *
     * @param trackable {@code true} for Hub invocation-family types 1 through 5, {@code false} for Ping or Skipped
     * @param canAdmitIngress whether bounded session ingress capacity can accept the frame now
     * @return inbound classification decision
     */
    public InboundDecision classifyInbound(boolean trackable, boolean canAdmitIngress) {
        synchronized (lock) {
            if (closed) {
                return new InboundDecision.Reject(HubFailure.Code.DISCONNECTED, "Replay window is closed");
            }
            if (!enabled) {
                if (!trackable) {
                    return InboundDecision.PassThrough.INSTANCE;
                }
                return canAdmitIngress
                        ? new InboundDecision.Accept(0L)
                        : new InboundDecision.HoldUndecided(0L);
            }
            if (expectingSequence) {
                return new InboundDecision.Reject(
                        HubFailure.Code.PROTOCOL, "Expected peer Sequence message as first frame on replacement");
            }
            if (!trackable) {
                return InboundDecision.PassThrough.INSTANCE;
            }
            long id = next;
            if (id <= high) {
                next = id + 1L;
                boolean armedRepeat = false;
                if (id == high) {
                    repeatAck = true;
                    repeatGeneration++;
                    armedRepeat = true;
                }
                return new InboundDecision.DropDuplicate(id, armedRepeat);
            }
            if (id != high + 1L) {
                return new InboundDecision.Reject(
                        HubFailure.Code.PROTOCOL, "Inbound sequence invariant violation");
            }
            if (id >= MAX_SAFE_SEQUENCE) {
                return new InboundDecision.Reject(
                        HubFailure.Code.PROTOCOL, "Inbound sequence counter reached safe-integer sentinel");
            }
            if (!canAdmitIngress) {
                hasUndecidedInbound = true;
                return new InboundDecision.HoldUndecided(id);
            }
            hasUndecidedInbound = false;
            high = id;
            next = id + 1L;
            return new InboundDecision.Accept(id);
        }
    }

    /**
     * Discards any unaccepted undecided inbound frame held across a transport detach without advancing counters.
     *
     * @return {@code true} if an undecided frame was held and discarded, {@code false} otherwise
     */
    public boolean discardUndecidedOnDetach() {
        synchronized (lock) {
            boolean had = hasUndecidedInbound;
            hasUndecidedInbound = false;
            return had;
        }
    }

    /**
     * Evaluates the 1-second cumulative Ack schedule and returns a single coalesced {@link DueAck} when an Ack is
     * eligible to flush now.
     *
     * <p>Skips idle ticks, coalesces updates while an Ack is in flight, and retains a single pending intent while
     * detached or replaying so the Ack sends immediately after snapshot completion.
     *
     * @return due Ack snapshot if one should be transmitted now, or empty otherwise
     */
    public Optional<DueAck> pollDueAck() {
        synchronized (lock) {
            if (!enabled || closed) {
                return Optional.empty();
            }
            long now = nanoClock.getAsLong();
            boolean tickReached = (now - nextAckTickNanos) >= 0L;
            if (tickReached) {
                long steps = (now - nextAckTickNanos) / ACK_TICK_NANOS + 1L;
                nextAckTickNanos += steps * ACK_TICK_NANOS;
            }
            if (!isAckNeededLocked()) {
                pendingAckAfterReplay = false;
                return Optional.empty();
            }
            if (detached || replayActive) {
                if (tickReached) {
                    pendingAckAfterReplay = true;
                }
                return Optional.empty();
            }
            if (ackInFlight) {
                return Optional.empty();
            }
            if (!tickReached && !pendingAckAfterReplay) {
                return Optional.empty();
            }
            ackInFlight = true;
            pendingAckAfterReplay = false;
            return Optional.of(new DueAck(currentEpoch, high, repeatGeneration));
        }
    }

    /**
     * Records a successful outbound Ack flush on {@code epoch}, advancing {@code advertised} and clearing
     * {@code repeatAck} only when the flush belongs to the current epoch and matches the captured repeat generation.
     *
     * @param epoch transport epoch on which the Ack flushed
     * @param ackNumber cumulative sequence number carried by the flushed Ack
     * @param capturedRepeatGeneration repeat generation snapshotted when the Ack was dispatched
     * @return {@code true} if applied to the current epoch, {@code false} if stale, disabled, or closed
     */
    public boolean onAckFlushed(long epoch, long ackNumber, long capturedRepeatGeneration) {
        synchronized (lock) {
            if (!enabled || closed || epoch != currentEpoch) {
                return false;
            }
            ackInFlight = false;
            if (ackNumber > advertised) {
                advertised = ackNumber;
            }
            if (repeatAck && capturedRepeatGeneration == repeatGeneration) {
                repeatAck = false;
            }
            return true;
        }
    }

    /**
     * Clears the in-flight Ack flag when an Ack flush is interrupted by a detach on {@code epoch}, preserving a
     * pending Ack intent if an Ack is still needed.
     *
     * @param epoch detached epoch identifier
     */
    public void onAckAbortedOnDetach(long epoch) {
        synchronized (lock) {
            if (!enabled || closed || epoch != currentEpoch) {
                return;
            }
            if (ackInFlight) {
                ackInFlight = false;
                if (isAckNeededLocked()) {
                    pendingAckAfterReplay = true;
                }
            }
        }
    }

    /**
     * Processes an inbound {@code Ack(ackId)} control frame, validating {@code 0 <= ackId <= sent} (or the frozen
     * replay ceiling during replay), treating stale or equal Acks as no-ops, deferring eviction during active replay,
     * and waking an eligible credit waiter outside the lock.
     *
     * @param ackId peer-reported cumulative acknowledgment number
     * @return acknowledgment processing outcome
     */
    public AckResult onAck(long ackId) {
        AckOutcome outcome = onAckDeferred(ackId);
        outcome.effects().settle();
        return outcome.result();
    }

    /**
     * Processes an inbound {@code Ack(ackId)} control frame and returns deferred receipt and waiter settlements so
     * callers holding an outer lock can settle all futures outside every lock.
     *
     * @param ackId peer-reported cumulative acknowledgment number
     * @return acknowledgment result paired with deferred settlements
     */
    AckOutcome onAckDeferred(long ackId) {
        List<RetainedEntry> evicted = null;
        CreditWaiter woken = null;
        AckResult result;
        synchronized (lock) {
            if (!enabled) {
                return new AckOutcome(AckResult.Ignored.INSTANCE, DeferredEffects.NONE);
            }
            if (closed) {
                return new AckOutcome(
                        new AckResult.Rejected(HubFailure.Code.DISCONNECTED, "Replay window is closed"),
                        DeferredEffects.NONE);
            }
            if (expectingSequence) {
                return new AckOutcome(
                        new AckResult.Rejected(
                                HubFailure.Code.PROTOCOL, "Expected peer Sequence message before Ack on replacement"),
                        DeferredEffects.NONE);
            }
            long upperBound = replayActive ? replayCeiling : sent;
            if (ackId < 0L || ackId > upperBound) {
                return new AckOutcome(
                        new AckResult.Rejected(
                                HubFailure.Code.PROTOCOL, "Ack sequence ID outside permitted outbound domain"),
                        DeferredEffects.NONE);
            }
            if (replayActive) {
                if (ackId <= acked || ackId <= pendingDeferredAck) {
                    return new AckOutcome(AckResult.NoOp.INSTANCE, DeferredEffects.NONE);
                }
                pendingDeferredAck = ackId;
                return new AckOutcome(new AckResult.Deferred(ackId), DeferredEffects.NONE);
            }
            if (ackId <= acked) {
                return new AckOutcome(AckResult.NoOp.INSTANCE, DeferredEffects.NONE);
            }
            long bytesBefore = bytes;
            evicted = evictThroughLocked(ackId);
            long creditedBytes = bytesBefore - bytes;
            woken = pollEligibleWaiterLocked();
            result = new AckResult.Applied(acked, evicted.size(), creditedBytes, woken != null);
        }
        return new AckOutcome(result, new DeferredEffects(evicted, woken, null));
    }

    /**
     * Reports whether an unblocked outbound write can enter the replay ledger immediately without waiting.
     *
     * <p>Follows SR-ACK hysteresis: allows admission at exact byte equality ({@code bytes <= B}) when no waiter is
     * queued, the entry count is below {@link #MAX_RETAINED_ENTRIES}, and no replay pass is active.
     *
     * @return {@code true} if an outbound write can be recorded immediately
     */
    public boolean canAdmitOutbound() {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            if (!enabled) {
                return true;
            }
            return !replayActive
                    && waiters.isEmpty()
                    && bytes <= bufferLimitBytes
                    && ledger.size() < MAX_RETAINED_ENTRIES;
        }
    }

    /**
     * Reports whether current credit satisfies the strict less-than hysteresis wake condition for a latched byte waiter.
     *
     * @return {@code true} when {@code bytes < B}, entry count is below cap, and neither closed nor replaying
     */
    public boolean canWakeWaiter() {
        synchronized (lock) {
            return !closed
                    && (!enabled || (!replayActive && bytes < bufferLimitBytes && ledger.size() < MAX_RETAINED_ENTRIES));
        }
    }

    /**
     * Registers a FIFO outbound credit waiter if admission is currently blocked, or returns an immediately completed
     * waiter if admission is available now.
     *
     * <p>A waiter blocked while {@code bytes > B} latches on byte pressure and wakes only once {@code bytes < B} and
     * {@code entryCount < MAX_RETAINED_ENTRIES}. No sequence number is allocated until admission.
     *
     * @return cancellable credit waiter handle
     */
    public CreditWaiter awaitOutboundCredit() {
        synchronized (lock) {
            long now = nanoClock.getAsLong();
            if (closed) {
                CreditWaiter failed = new CreditWaiter(this, now, false);
                failed.completeExceptionally(new ReplayException(HubFailure.Code.DISCONNECTED, "Replay window is closed"));
                return failed;
            }
            if (!enabled || (!replayActive && waiters.isEmpty() && bytes <= bufferLimitBytes && ledger.size() < MAX_RETAINED_ENTRIES)) {
                CreditWaiter ready = new CreditWaiter(this, now, false);
                ready.completeNormally();
                return ready;
            }
            boolean byteLatched = bytes > bufferLimitBytes;
            CreditWaiter waiter = new CreditWaiter(this, now, byteLatched);
            waiters.addLast(waiter);
            return waiter;
        }
    }

    /**
     * Checks whether the head outbound credit waiter has reached its 5-second monotonic deadline; if expired,
     * closes the window with {@link HubFailure.Code#TIMEOUT} and fails all waiters and pending receipts outside the lock.
     *
     * @return {@code true} if the head waiter expired and terminated the window, {@code false} otherwise
     */
    public boolean checkHeadWaiterTimeout() {
        boolean expired;
        synchronized (lock) {
            if (closed || waiters.isEmpty()) {
                return false;
            }
            CreditWaiter head = waiters.peekFirst();
            expired = (nanoClock.getAsLong() - head.blockedAtNanos()) >= PROGRESS_TIMEOUT_NANOS;
        }
        if (expired) {
            close(HubFailure.Code.TIMEOUT);
            return true;
        }
        return false;
    }

    /**
     * Records an immutable framed outbound payload in the replay ledger before transport I/O, advancing {@code sent}
     * by one and charging {@code payload.length()} octets.
     *
     * <p>Enforces the {@link #MAX_SAFE_SEQUENCE} sentinel before mutation and completes the entry's receipt
     * immediately as buffered when the session is detached.
     *
     * @param payload immutable framed payload ({@code 1 <= length <= 65,536})
     * @return recorded entry, unretained marker when disabled, or rejected failure
     * @throws NullPointerException if {@code payload} is null
     * @throws IllegalArgumentException if {@code payload.length()} is outside {@code 1..65,536}
     * @throws IllegalStateException if called during an active replay pass or while over byte/entry capacity
     */
    public RecordResult recordOutbound(FramedPayload payload) {
        RecordOutcome outcome = recordOutboundDeferred(payload);
        outcome.effects().settle();
        return outcome.result();
    }

    /**
     * Records an immutable framed outbound payload in the replay ledger while returning deferred buffered-receipt and
     * waiter settlements so callers holding an outer lock can settle all futures outside every lock.
     *
     * @param payload immutable framed payload ({@code 1 <= length <= 65,536})
     * @return record result paired with deferred settlements
     */
    RecordOutcome recordOutboundDeferred(FramedPayload payload) {
        Objects.requireNonNull(payload, "payload");
        int length = payload.length();
        if (length < 1 || length > WireEncoder.MAX_OUTBOUND_FRAMED_BYTES) {
            throw new IllegalArgumentException(
                    "Framed payload length must be between 1 and " + WireEncoder.MAX_OUTBOUND_FRAMED_BYTES);
        }
        RetainedEntry entry;
        boolean markBuffered;
        CreditWaiter nextWoken;
        synchronized (lock) {
            if (!enabled) {
                return new RecordOutcome(new RecordResult.Unretained(payload), DeferredEffects.NONE);
            }
            if (closed) {
                return new RecordOutcome(
                        new RecordResult.Rejected(HubFailure.Code.DISCONNECTED, "Replay window is closed"),
                        DeferredEffects.NONE);
            }
            if (replayActive) {
                throw new IllegalStateException("Cannot number new outbound frames while replay is active");
            }
            if (bytes > bufferLimitBytes || ledger.size() >= MAX_RETAINED_ENTRIES) {
                throw new IllegalStateException("Outbound credit unavailable; caller must wait for credit first");
            }
            if (sent + 1L >= MAX_SAFE_SEQUENCE) {
                return new RecordOutcome(
                        new RecordResult.Rejected(
                                HubFailure.Code.PROTOCOL, "Outbound sequence counter reached safe-integer sentinel"),
                        DeferredEffects.NONE);
            }
            sent++;
            bytes += length;
            entry = new RetainedEntry(sent, payload);
            ledger.addLast(entry);
            markBuffered = detached;
            nextWoken = pollEligibleWaiterLocked();
        }
        return new RecordOutcome(
                new RecordResult.Recorded(entry),
                new DeferredEffects(null, nextWoken, markBuffered ? entry : null));
    }

    /**
     * Freezes the current unacknowledged ledger suffix ({@code floor = acked + 1}, {@code ceiling = sent}) into an
     * immutable replay snapshot and activates the replay barrier so concurrent peer Acks defer eviction.
     *
     * @return immutable snapshot of retained entries in ascending sequence order
     * @throws IllegalStateException if replay is disabled or closed
     */
    public ReplaySnapshot freezeSnapshot() {
        synchronized (lock) {
            if (!enabled) {
                throw new IllegalStateException("Cannot freeze replay snapshot when replay is disabled");
            }
            if (closed) {
                throw new IllegalStateException("Cannot freeze replay snapshot on a closed window");
            }
            replayActive = true;
            detached = false;
            long floor = acked + 1L;
            long ceiling = sent;
            replayCeiling = ceiling;
            pendingDeferredAck = -1L;
            List<RetainedEntry> entries = ledger.snapshotEntries();
            return new ReplaySnapshot(currentEpoch, floor, ceiling, entries);
        }
    }

    /**
     * Completes the current active outbound replay pass, applies any deferred Ack credit, and wakes an eligible
     * credit waiter outside the lock.
     *
     * @return completion summary reporting applied credit and whether a local Ack is due
     */
    public ReplayPassCompletion completeReplayPass() {
        return completeReplayPass(currentEpoch());
    }

    /**
     * Completes an active outbound replay pass for {@code epoch}, ignoring stale epochs.
     *
     * @param epoch epoch whose snapshot finished flushing
     * @return completion summary reporting whether the pass applied, credited bytes, waiter wake, and due Ack status
     */
    public ReplayPassCompletion completeReplayPass(long epoch) {
        List<RetainedEntry> evicted = null;
        CreditWaiter woken = null;
        ReplayPassCompletion result;
        synchronized (lock) {
            if (!enabled || closed || epoch != currentEpoch || !replayActive) {
                return new ReplayPassCompletion(false, 0, 0L, false, false);
            }
            replayActive = false;
            long bytesBefore = bytes;
            evicted = applyDeferredAckLocked();
            long creditedBytes = bytesBefore - bytes;
            woken = pollEligibleWaiterLocked();
            boolean ackDue = isAckNeededLocked() && (pendingAckAfterReplay || (nanoClock.getAsLong() - nextAckTickNanos) >= 0L);
            result = new ReplayPassCompletion(
                    true,
                    evicted == null ? 0 : evicted.size(),
                    creditedBytes,
                    woken != null,
                    ackDue);
        }
        completeEvictedReceipts(evicted);
        completeWaiter(woken);
        return result;
    }

    /**
     * Aborts any active outbound replay pass on transport detach for the current epoch, applies any deferred Ack
     * credit before the next snapshot, discards any undecided inbound frame, and marks the window detached.
     *
     * @return abort summary reporting applied deferred credit
     */
    public ReplayPassCompletion abortReplayOnDetach() {
        return abortReplayOnDetach(currentEpoch());
    }

    /**
     * Aborts any active outbound replay pass on transport detach for {@code epoch}, ignoring stale epochs.
     *
     * @param epoch detached transport epoch
     * @return abort summary reporting applied deferred credit
     */
    public ReplayPassCompletion abortReplayOnDetach(long epoch) {
        List<RetainedEntry> evicted = null;
        CreditWaiter woken = null;
        ReplayPassCompletion result;
        synchronized (lock) {
            if (!enabled || closed || epoch != currentEpoch) {
                return new ReplayPassCompletion(false, 0, 0L, false, false);
            }
            detached = true;
            hasUndecidedInbound = false;
            if (ackInFlight) {
                ackInFlight = false;
                if (isAckNeededLocked()) {
                    pendingAckAfterReplay = true;
                }
            }
            boolean wasReplaying = replayActive;
            replayActive = false;
            long bytesBefore = bytes;
            if (wasReplaying) {
                evicted = applyDeferredAckLocked();
            }
            long creditedBytes = bytesBefore - bytes;
            woken = pollEligibleWaiterLocked();
            result = new ReplayPassCompletion(
                    true,
                    evicted == null ? 0 : evicted.size(),
                    creditedBytes,
                    woken != null,
                    pendingAckAfterReplay);
        }
        completeEvictedReceipts(evicted);
        completeWaiter(woken);
        return result;
    }

    /**
     * Marks the current epoch detached, discarding undecided inbound state and applying any deferred replay credit.
     *
     * @return {@code true} if detached on the current epoch
     */
    public boolean detach() {
        return detach(currentEpoch());
    }

    /**
     * Marks {@code epoch} detached if it matches the current epoch, ignoring stale epochs.
     *
     * @param epoch epoch being detached
     * @return {@code true} if {@code epoch} was current and detached, {@code false} if stale or closed
     */
    public boolean detach(long epoch) {
        return abortReplayOnDetach(epoch).applied();
    }

    /**
     * Acquires a tracked immutable payload lease for an in-flight transport write; releasing the lease decrements
     * the live lease counter exactly once.
     *
     * @param payload immutable framed payload held across transport I/O
     * @return tracked lease handle
     */
    public FrameLease acquireLease(FramedPayload payload) {
        Objects.requireNonNull(payload, "payload");
        activeLeases.incrementAndGet();
        return new FrameLease(payload, activeLeases);
    }

    /**
     * Idempotently closes this replay window with {@link HubFailure.Code#DISCONNECTED}, failing all queued waiters
     * and unsettled retained receipts outside the lock and releasing all ledger storage.
     */
    public void close() {
        close(HubFailure.Code.DISCONNECTED);
    }

    /**
     * Idempotently closes this replay window with the supplied failure {@code code}, failing all queued waiters
     * and unsettled retained receipts outside the lock and releasing all ledger storage.
     *
     * @param code non-null terminal failure code
     */
    public void close(HubFailure.Code code) {
        Objects.requireNonNull(code, "code");
        List<CreditWaiter> failedWaiters;
        List<RetainedEntry> releasedEntries;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            replayActive = false;
            expectingSequence = false;
            hasUndecidedInbound = false;
            ackInFlight = false;
            pendingAckAfterReplay = false;
            pendingDeferredAck = -1L;
            failedWaiters = new ArrayList<>(waiters);
            waiters.clear();
            releasedEntries = ledger.clearAndRelease();
            bytes = 0L;
        }
        ReplayException cause = new ReplayException(code, "Replay window closed (" + code + ")");
        for (CreditWaiter waiter : failedWaiters) {
            waiter.completeExceptionally(cause);
        }
        for (RetainedEntry entry : releasedEntries) {
            entry.fail(cause);
        }
    }

    /**
     * Cancels a queued waiter prior to admission, removing it from the waiter queue without allocating a sequence
     * number or charging bytes, and waking the next eligible waiter if credit is available.
     *
     * @param waiter waiter being cancelled
     * @return {@code true} if the waiter was removed while queued
     */
    private boolean cancelWaiter(CreditWaiter waiter) {
        CreditWaiter nextWoken = null;
        boolean removed;
        synchronized (lock) {
            removed = waiters.remove(waiter);
            if (removed) {
                nextWoken = pollEligibleWaiterLocked();
            }
        }
        if (removed) {
            waiter.completeExceptionally(
                    new ReplayException(HubFailure.Code.CANCELLED, "Outbound credit wait cancelled before numbering"));
        }
        completeWaiter(nextWoken);
        return removed;
    }

    /**
     * Applies any deferred Ack recorded during replay while holding {@code lock}.
     *
     * @return list of evicted entries, or null if no deferred eviction applied
     */
    private List<RetainedEntry> applyDeferredAckLocked() {
        long target = pendingDeferredAck;
        pendingDeferredAck = -1L;
        if (target > acked) {
            return evictThroughLocked(target);
        }
        return null;
    }

    /**
     * Evicts all ledger entries through {@code targetAck} inclusive while holding {@code lock}, subtracting each
     * retained framed payload length exactly once.
     *
     * @param targetAck cumulative acknowledged sequence number strictly greater than {@code acked}
     * @return list of evicted entries whose receipts should be settled outside {@code lock}
     */
    private List<RetainedEntry> evictThroughLocked(long targetAck) {
        List<RetainedEntry> evicted = ledger.evictThrough(targetAck);
        for (RetainedEntry entry : evicted) {
            bytes -= entry.payload().length();
        }
        acked = targetAck;
        return evicted;
    }

    /**
     * Removes and returns the head waiter if replay is inactive and credit satisfies hysteresis and entry-cap rules
     * while holding {@code lock}.
     *
     * @return eligible head waiter to complete outside {@code lock}, or null if none can wake
     */
    private CreditWaiter pollEligibleWaiterLocked() {
        if (closed || replayActive || waiters.isEmpty()) {
            return null;
        }
        CreditWaiter head = waiters.peekFirst();
        boolean bytesOk = head.byteLatched ? bytes < bufferLimitBytes : bytes <= bufferLimitBytes;
        if (bytesOk && ledger.size() < MAX_RETAINED_ENTRIES) {
            return waiters.pollFirst();
        }
        return null;
    }

    /**
     * Reports whether a cumulative Ack is currently needed for a positive inbound high-water mark while holding
     * {@code lock}.
     *
     * @return {@code true} when {@code high > 0} and either {@code high > advertised} or {@code repeatAck} is set
     */
    private boolean isAckNeededLocked() {
        return high > 0L && (high > advertised || repeatAck);
    }

    /**
     * Completes receipts of all cumulatively acknowledged entries outside {@code lock}.
     *
     * @param evicted evicted entries, possibly null or empty
     */
    private static void completeEvictedReceipts(List<RetainedEntry> evicted) {
        if (evicted == null) {
            return;
        }
        for (RetainedEntry entry : evicted) {
            entry.markFlushed();
        }
    }

    /**
     * Completes a woken credit waiter normally outside {@code lock}.
     *
     * @param woken woken waiter, possibly null
     */
    private static void completeWaiter(CreditWaiter woken) {
        if (woken != null) {
            woken.completeNormally();
        }
    }

    /**
     * Deferred completion side effects returned to package-local callers so all external futures settle outside every
     * lock.
     */
    static final class DeferredEffects {

        /** Shared no-op deferred effects instance. */
        static final DeferredEffects NONE = new DeferredEffects(null, null, null);

        private final List<RetainedEntry> evicted;
        private final CreditWaiter woken;
        private final RetainedEntry bufferedEntry;

        /**
         * Creates a deferred settlement bundle.
         *
         * @param evicted cumulatively acknowledged entries to mark flushed, possibly null
         * @param woken eligible credit waiter to complete normally, possibly null
         * @param bufferedEntry detached entry to mark buffered, possibly null
         */
        private DeferredEffects(
                List<RetainedEntry> evicted, CreditWaiter woken, RetainedEntry bufferedEntry) {
            this.evicted = evicted;
            this.woken = woken;
            this.bufferedEntry = bufferedEntry;
        }

        /**
         * Settles all deferred receipts and waiter stages outside any synchronization lock.
         */
        void settle() {
            if (bufferedEntry != null) {
                bufferedEntry.markBuffered();
            }
            completeEvictedReceipts(evicted);
            completeWaiter(woken);
        }
    }

    /**
     * Package-local result of {@link #beginReplacementDeferred(long)} bundling installation status and deferred effects.
     *
     * @param installed whether the replacement epoch was installed
     * @param effects deferred receipt and waiter settlements to run outside locks
     */
    record ReplacementOutcome(boolean installed, DeferredEffects effects) {}

    /**
     * Package-local result of {@link #onAckDeferred(long)} bundling the Ack outcome and deferred effects.
     *
     * @param result Ack processing result
     * @param effects deferred receipt and waiter settlements to run outside locks
     */
    record AckOutcome(AckResult result, DeferredEffects effects) {}

    /**
     * Package-local result of {@link #recordOutboundDeferred(FramedPayload)} bundling the record result and deferred
     * effects.
     *
     * @param result outbound recording result
     * @param effects deferred receipt and waiter settlements to run outside locks
     */
    record RecordOutcome(RecordResult result, DeferredEffects effects) {}

    /**
     * Point-in-time snapshot of all seven SR-ACK fields, entry count, waiter count, lease count, and flags.
     *
     * @param enabled whether stateful replay is enabled
     * @param closed whether the window has been terminally closed
     * @param sent last assigned outbound invocation-family number
     * @param acked highest outbound number cumulatively acknowledged by the peer
     * @param bytes exact sum of unacknowledged framed payload lengths
     * @param next implicit number of the next inbound invocation-family frame
     * @param high largest accepted inbound number, monotone across attachments
     * @param advertised highest inbound number whose Ack successfully flushed
     * @param repeatAck whether a repeat cumulative Ack is armed after a duplicate prefix
     * @param entryCount number of retained unacknowledged entries currently in the ledger
     * @param activeWaiters number of queued outbound credit waiters
     * @param activeLeases number of live in-flight transport frame leases
     * @param currentEpoch current active transport epoch
     * @param expectingSequence whether the replacement inbound Sequence gate is armed
     * @param replayActive whether an outbound replay pass is currently in progress
     * @param detached whether the session is currently detached
     * @param hasUndecidedInbound whether an unaccepted inbound frame is held awaiting ingress capacity
     * @param pendingDeferredAck maximum deferred Ack received during replay, or {@code -1} when none
     */
    public record Snapshot(
            boolean enabled,
            boolean closed,
            long sent,
            long acked,
            long bytes,
            long next,
            long high,
            long advertised,
            boolean repeatAck,
            int entryCount,
            int activeWaiters,
            int activeLeases,
            long currentEpoch,
            boolean expectingSequence,
            boolean replayActive,
            boolean detached,
            boolean hasUndecidedInbound,
            long pendingDeferredAck) {}

    /**
     * Snapshotted cumulative Ack intent ready to be transmitted on {@code epoch}.
     *
     * @param epoch transport epoch capturing this Ack
     * @param ackNumber latest positive inbound sequence number to acknowledge
     * @param repeatGeneration repeat-Ack generation captured at send time
     */
    public record DueAck(long epoch, long ackNumber, long repeatGeneration) {}

    /**
     * Outcome of processing an inbound {@code Sequence} control message.
     */
    public sealed interface ControlResult
            permits ControlResult.Accepted, ControlResult.Ignored, ControlResult.Rejected {

        /**
         * Valid peer {@code Sequence} accepted and applied to {@code next}.
         *
         * @param sequenceId accepted sequence number
         */
        record Accepted(long sequenceId) implements ControlResult {}

        /**
         * Control frame ignored because stateful replay is disabled.
         */
        enum Ignored implements ControlResult {
            /** Singleton ignored control outcome. */
            INSTANCE
        }

        /**
         * Control frame rejected due to a protocol violation or closed window.
         *
         * @param code categorized failure code
         * @param reason safe single-line rejection summary
         */
        record Rejected(HubFailure.Code code, String reason) implements ControlResult {
            /**
             * Validates non-null rejection fields.
             *
             * @param code failure code
             * @param reason safe diagnostic reason
             */
            public Rejected {
                Objects.requireNonNull(code, "code");
                Objects.requireNonNull(reason, "reason");
            }
        }
    }

    /**
     * Outcome of classifying an inbound non-Sequence, non-Ack, non-Close Hub frame.
     */
    public sealed interface InboundDecision
            permits InboundDecision.Accept,
                    InboundDecision.PassThrough,
                    InboundDecision.DropDuplicate,
                    InboundDecision.HoldUndecided,
                    InboundDecision.Reject {

        /**
         * Trackable frame admitted into ingress with assigned sequence ID (or {@code 0} when replay is disabled).
         *
         * @param sequenceId assigned inbound sequence number, or {@code 0} when disabled
         */
        record Accept(long sequenceId) implements InboundDecision {}

        /**
         * Non-trackable frame (Ping or Skipped unknown type) passed through without advancing counters.
         */
        enum PassThrough implements InboundDecision {
            /** Singleton pass-through decision. */
            INSTANCE
        }

        /**
         * Replayed duplicate frame dropped before application codecs, authorization, and callbacks.
         *
         * @param sequenceId duplicate sequence number ({@code <= high})
         * @param repeatAckArmed {@code true} when {@code sequenceId == high} armed a repeat Ack
         */
        record DropDuplicate(long sequenceId, boolean repeatAckArmed) implements InboundDecision {}

        /**
         * Trackable frame held in the epoch's undecided input slot without advancing counters while ingress is paused.
         *
         * @param sequenceId candidate sequence number not yet committed
         */
        record HoldUndecided(long sequenceId) implements InboundDecision {}

        /**
         * Inbound frame rejected by the Sequence gate, safe-integer sentinel, or closed window.
         *
         * @param code categorized failure code
         * @param reason safe single-line diagnostic summary
         */
        record Reject(HubFailure.Code code, String reason) implements InboundDecision {
            /**
             * Validates non-null rejection fields.
             *
             * @param code failure code
             * @param reason safe diagnostic reason
             */
            public Reject {
                Objects.requireNonNull(code, "code");
                Objects.requireNonNull(reason, "reason");
            }
        }
    }

    /**
     * Outcome of processing an inbound {@code Ack} control message.
     */
    public sealed interface AckResult
            permits AckResult.Applied, AckResult.Deferred, AckResult.NoOp, AckResult.Ignored, AckResult.Rejected {

        /**
         * Cumulative Ack evicted retained entries immediately and released byte credit.
         *
         * @param acked updated highest acknowledged outbound sequence number
         * @param evictedCount number of entries removed from the ledger
         * @param creditedBytes exact sum of framed byte lengths released
         * @param waiterWoken {@code true} if an outbound credit waiter was woken
         */
        record Applied(long acked, int evictedCount, long creditedBytes, boolean waiterWoken) implements AckResult {}

        /**
         * Valid Ack received during active replay; eviction is deferred until replay finishes or detaches.
         *
         * @param pendingDeferredAck highest pending deferred Ack number
         */
        record Deferred(long pendingDeferredAck) implements AckResult {}

        /**
         * Valid stale or equal Ack (including zero) requiring no state change.
         */
        enum NoOp implements AckResult {
            /** Singleton no-op Ack outcome. */
            INSTANCE
        }

        /**
         * Ack ignored because stateful replay is disabled.
         */
        enum Ignored implements AckResult {
            /** Singleton ignored Ack outcome. */
            INSTANCE
        }

        /**
         * Out-of-domain or prematurely received Ack rejected with a categorized failure code.
         *
         * @param code categorized failure code
         * @param reason safe single-line diagnostic summary
         */
        record Rejected(HubFailure.Code code, String reason) implements AckResult {
            /**
             * Validates non-null rejection fields.
             *
             * @param code failure code
             * @param reason safe diagnostic reason
             */
            public Rejected {
                Objects.requireNonNull(code, "code");
                Objects.requireNonNull(reason, "reason");
            }
        }
    }

    /**
     * Outcome of recording an outbound trackable frame in the replay ledger.
     */
    public sealed interface RecordResult
            permits RecordResult.Recorded, RecordResult.Unretained, RecordResult.Rejected {

        /**
         * Frame numbered, charged, and appended to the replay ledger.
         *
         * @param entry immutable retained ledger entry
         */
        record Recorded(RetainedEntry entry) implements RecordResult {
            /**
             * Validates that {@code entry} is non-null.
             *
             * @param entry retained ledger entry
             */
            public Recorded {
                Objects.requireNonNull(entry, "entry");
            }
        }

        /**
         * Frame passed through unnumbered and unretained because replay is disabled.
         *
         * @param payload original immutable framed payload
         */
        record Unretained(FramedPayload payload) implements RecordResult {
            /**
             * Validates that {@code payload} is non-null.
             *
             * @param payload immutable framed payload
             */
            public Unretained {
                Objects.requireNonNull(payload, "payload");
            }
        }

        /**
         * Outbound recording rejected before mutation due to safe-integer exhaustion or closed window.
         *
         * @param code categorized failure code
         * @param reason safe single-line diagnostic summary
         */
        record Rejected(HubFailure.Code code, String reason) implements RecordResult {
            /**
             * Validates non-null rejection fields.
             *
             * @param code failure code
             * @param reason safe diagnostic reason
             */
            public Rejected {
                Objects.requireNonNull(code, "code");
                Objects.requireNonNull(reason, "reason");
            }
        }
    }

    /**
     * Immutable retained outbound entry pairing its assigned sequence number, original framed bytes, and write receipt.
     */
    public static final class RetainedEntry {

        private final long sequenceId;
        private final FramedPayload payload;
        private final CompletableFuture<Void> receipt = new CompletableFuture<>();

        /**
         * Creates a retained ledger entry.
         *
         * @param sequenceId one-based outbound sequence number
         * @param payload immutable framed payload bytes
         */
        private RetainedEntry(long sequenceId, FramedPayload payload) {
            this.sequenceId = sequenceId;
            this.payload = payload;
        }

        /**
         * Returns the immutable one-based outbound sequence number of this entry.
         *
         * @return one-based sequence number
         */
        public long sequenceId() {
            return sequenceId;
        }

        /**
         * Returns the untouched immutable framed payload bytes originally encoded for this entry.
         *
         * @return immutable framed payload
         */
        public FramedPayload payload() {
            return payload;
        }

        /**
         * Returns the completion stage settling when this entry is flushed, buffered while detached,
         * cumulatively acknowledged, replayed, or terminally failed.
         *
         * @return write receipt completion stage
         */
        public CompletionStage<Void> receipt() {
            return receipt;
        }

        /**
         * Marks this entry flushed or acknowledged, completing its receipt once.
         *
         * @return {@code true} if this call settled the receipt
         */
        public boolean markFlushed() {
            return receipt.complete(null);
        }

        /**
         * Marks this entry buffered while detached, completing its receipt once.
         *
         * @return {@code true} if this call settled the receipt
         */
        public boolean markBuffered() {
            return receipt.complete(null);
        }

        /**
         * Terminally fails this entry's receipt if it has not already settled.
         *
         * @param cause terminal failure cause
         * @return {@code true} if this call settled the receipt exceptionally
         */
        public boolean fail(Throwable cause) {
            return receipt.completeExceptionally(Objects.requireNonNull(cause, "cause"));
        }

        /**
         * Reports whether this entry's receipt has already settled.
         *
         * @return {@code true} if completed normally or exceptionally
         */
        public boolean isSettled() {
            return receipt.isDone();
        }
    }

    /**
     * Cancellable FIFO handle representing an outbound writer waiting for byte or entry-count credit before numbering.
     */
    public static final class CreditWaiter {

        private final ReplayWindow owner;
        private final long blockedAtNanos;
        private final boolean byteLatched;
        private final CompletableFuture<Void> future = new CompletableFuture<>();
        private final AtomicBoolean cancelled = new AtomicBoolean();

        /**
         * Creates a credit waiter bound to {@code owner}.
         *
         * @param owner owning replay window
         * @param blockedAtNanos monotonic timestamp when waiting began
         * @param byteLatched whether the waiter latched on exceeding the byte threshold
         */
        private CreditWaiter(ReplayWindow owner, long blockedAtNanos, boolean byteLatched) {
            this.owner = owner;
            this.blockedAtNanos = blockedAtNanos;
            this.byteLatched = byteLatched;
        }

        /**
         * Returns the completion stage settling when credit opens, cancellation occurs, or the deadline expires.
         *
         * @return waiter completion stage
         */
        public CompletionStage<Void> stage() {
            return future;
        }

        /**
         * Returns the monotonic timestamp recorded when this waiter first blocked.
         *
         * @return monotonic start timestamp in nanoseconds
         */
        public long blockedAtNanos() {
            return blockedAtNanos;
        }

        /**
         * Returns the monotonic 5-second timeout deadline for this waiter.
         *
         * @return monotonic deadline in nanoseconds
         */
        public long deadlineNanos() {
            return blockedAtNanos + PROGRESS_TIMEOUT_NANOS;
        }

        /**
         * Cancels this waiter prior to numbering, removing it from the waiter queue without allocating a sequence ID.
         *
         * @return {@code true} if the waiter was still queued and cancelled
         */
        public boolean cancel() {
            if (!cancelled.compareAndSet(false, true)) {
                return false;
            }
            return owner.cancelWaiter(this);
        }

        /**
         * Reports whether this waiter was cancelled via {@link #cancel()}.
         *
         * @return {@code true} if cancelled
         */
        public boolean isCancelled() {
            return cancelled.get();
        }

        /**
         * Reports whether this waiter's stage has already settled.
         *
         * @return {@code true} if completed, cancelled, or failed
         */
        public boolean isDone() {
            return future.isDone();
        }

        /**
         * Completes this waiter normally when outbound credit becomes available.
         */
        private void completeNormally() {
            future.complete(null);
        }

        /**
         * Completes this waiter exceptionally with {@code cause}.
         *
         * @param cause failure or cancellation cause
         */
        private void completeExceptionally(Throwable cause) {
            future.completeExceptionally(cause);
        }
    }

    /**
     * Frozen immutable outbound replay snapshot covering {@code floor..ceiling}.
     *
     * @param epoch active transport epoch owning this snapshot
     * @param floor first sequence number announced by the leading {@code Sequence(floor)} control frame
     * @param ceiling highest sequence number included in this snapshot (equals {@code floor - 1} when empty)
     * @param entries immutable list of retained entries in strictly ascending sequence order
     */
    public record ReplaySnapshot(long epoch, long floor, long ceiling, List<RetainedEntry> entries) {
        /**
         * Defensively freezes the entries list.
         *
         * @param epoch active transport epoch
         * @param floor starting sequence floor
         * @param ceiling frozen sequence ceiling
         * @param entries snapshot entries in ascending order
         */
        public ReplaySnapshot {
            entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
        }
    }

    /**
     * Summary returned by {@link #completeReplayPass} and {@link #abortReplayOnDetach}.
     *
     * @param applied {@code true} if the operation applied to the current epoch
     * @param evictedCount number of entries evicted by deferred Ack credit
     * @param creditedBytes exact framed bytes credited by deferred Ack eviction
     * @param waiterWoken {@code true} if an outbound credit waiter was woken
     * @param ackDue {@code true} if a deferred local Ack is pending transmission
     */
    public record ReplayPassCompletion(
            boolean applied, int evictedCount, long creditedBytes, boolean waiterWoken, boolean ackDue) {}

    /**
     * Tracked immutable payload lease held across an in-flight transport write and retired idempotently on settlement.
     */
    public static final class FrameLease {

        private volatile FramedPayload payload;
        private final AtomicInteger counter;
        private final AtomicBoolean released = new AtomicBoolean();

        /**
         * Creates a tracked lease referencing {@code payload}.
         *
         * @param payload immutable framed payload
         * @param counter shared live-lease counter
         */
        private FrameLease(FramedPayload payload, AtomicInteger counter) {
            this.payload = payload;
            this.counter = counter;
        }

        /**
         * Returns the leased immutable framed payload while active.
         *
         * @return immutable framed payload
         * @throws IllegalStateException if the lease has already been released
         */
        public FramedPayload payload() {
            FramedPayload current = payload;
            if (current == null || released.get()) {
                throw new IllegalStateException("FrameLease has already been released");
            }
            return current;
        }

        /**
         * Reports whether this lease is still active.
         *
         * @return {@code true} until {@link #release()} is called
         */
        public boolean isActive() {
            return !released.get();
        }

        /**
         * Releases this lease idempotently, clearing its payload reference and decrementing the active lease count once.
         *
         * @return {@code true} if this call performed the release
         */
        public boolean release() {
            if (released.compareAndSet(false, true)) {
                payload = null;
                counter.decrementAndGet();
                return true;
            }
            return false;
        }
    }

    /**
     * Lazily allocated chunked deque backing retained outbound entries, unlinking empty chunks and clearing slots on
     * eviction or terminal teardown.
     */
    private static final class ChunkedLedger {

        /**
         * Single fixed-size node in the chunked deque.
         */
        private static final class Chunk {
            private final RetainedEntry[] items = new RetainedEntry[CHUNK_SIZE];
            private int head;
            private int tail;
            private Chunk next;

            /**
             * Creates an empty ledger chunk.
             */
            private Chunk() {}
        }

        private Chunk headChunk;
        private Chunk tailChunk;
        private int size;

        /**
         * Creates an empty ledger without allocating any backing array until the first append.
         */
        private ChunkedLedger() {}

        /**
         * Returns the exact number of retained entries currently stored.
         *
         * @return retained entry count
         */
        private int size() {
            return size;
        }

        /**
         * Appends {@code entry} to the tail, lazily allocating a new chunk when needed.
         *
         * @param entry retained outbound entry
         */
        private void addLast(RetainedEntry entry) {
            if (tailChunk == null) {
                Chunk first = new Chunk();
                headChunk = first;
                tailChunk = first;
            } else if (tailChunk.tail == CHUNK_SIZE) {
                Chunk next = new Chunk();
                tailChunk.next = next;
                tailChunk = next;
            }
            tailChunk.items[tailChunk.tail++] = entry;
            size++;
        }

        /**
         * Evicts all leading entries with {@code sequenceId <= targetAck}, clearing array references and unlinking
         * empty chunks immediately.
         *
         * @param targetAck cumulative acknowledged sequence number
         * @return evicted entries in ascending sequence order
         */
        private List<RetainedEntry> evictThrough(long targetAck) {
            List<RetainedEntry> evicted = new ArrayList<>();
            while (headChunk != null) {
                Chunk chunk = headChunk;
                while (chunk.head < chunk.tail) {
                    RetainedEntry entry = chunk.items[chunk.head];
                    if (entry.sequenceId() > targetAck) {
                        return evicted;
                    }
                    chunk.items[chunk.head] = null;
                    chunk.head++;
                    size--;
                    evicted.add(entry);
                }
                Chunk next = chunk.next;
                chunk.next = null;
                headChunk = next;
                if (headChunk == null) {
                    tailChunk = null;
                }
            }
            return evicted;
        }

        /**
         * Returns an immutable list of all currently retained entries in ascending sequence order.
         *
         * @return immutable snapshot list
         */
        private List<RetainedEntry> snapshotEntries() {
            if (size == 0) {
                return List.of();
            }
            List<RetainedEntry> result = new ArrayList<>(size);
            for (Chunk c = headChunk; c != null; c = c.next) {
                for (int i = c.head; i < c.tail; i++) {
                    result.add(c.items[i]);
                }
            }
            return List.copyOf(result);
        }

        /**
         * Clears every stored slot, unlinks all chunks, and returns all previously retained entries.
         *
         * @return entries removed during terminal cleanup
         */
        private List<RetainedEntry> clearAndRelease() {
            if (size == 0) {
                headChunk = null;
                tailChunk = null;
                return List.of();
            }
            List<RetainedEntry> released = new ArrayList<>(size);
            Chunk c = headChunk;
            headChunk = null;
            tailChunk = null;
            size = 0;
            while (c != null) {
                for (int i = c.head; i < c.tail; i++) {
                    released.add(c.items[i]);
                    c.items[i] = null;
                }
                Chunk next = c.next;
                c.next = null;
                c = next;
            }
            return released;
        }
    }
}
