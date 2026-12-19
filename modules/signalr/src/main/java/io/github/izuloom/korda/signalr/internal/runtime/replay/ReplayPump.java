package io.github.izuloom.korda.signalr.internal.runtime.replay;

import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Coordinates serialized outbound replay, monotonic 5-second progress deadlines, Ack flushing, and post-replay FIFO
 * write draining over a {@link ReplayWindow} and {@link BodyCodec}.
 *
 * <p>Guarantees that {@code Sequence(floor)} is always emitted first on every replacement epoch, followed by every
 * frozen snapshot entry in ascending order without re-numbering, double-charging, or interleaving Ping, Ack, or new
 * application frames. Never holds an internal lock across transport sends, timer scheduling, or stage completion, and
 * uses an iterative trampoline so synchronous writers never overflow the call stack.
 */
public final class ReplayPump {

    /**
     * Outcome of a single transport frame write operation.
     */
    public enum WriteOutcome {
        /** The complete frame flushed successfully on the transport writer. */
        FLUSHED,
        /** The transport flush was cancelled prior to completion. */
        CANCELLED,
        /** The transport writer completed or closed prematurely. */
        CLOSED
    }

    /**
     * Non-failing outcome of an epoch's outbound replay pass.
     */
    public enum ReplayOutcome {
        /** {@code Sequence(floor)} and all frozen snapshot entries flushed on the epoch. */
        COMPLETED,
        /** The epoch was fenced by a distinct transport detach or newer replacement without failing the session. */
        DETACHED
    }

    /**
     * Simplified frame send function compatible with {@link SocketWriter#send(Format, ByteBuffer)}.
     */
    @FunctionalInterface
    public interface FrameWriter {
        /**
         * Sends one complete framed Hub message using {@code format} and the remaining bytes of {@code payload}.
         *
         * @param format payload transfer format
         * @param payload read-only buffer containing one complete framed message
         * @return completion stage settling when the send completes or fails
         */
        CompletionStage<Void> send(Format format, ByteBuffer payload);
    }

    /**
     * Transport frame writer surfacing explicit {@link WriteOutcome} signals including cancellation and premature close.
     */
    @FunctionalInterface
    public interface TransportWriter {
        /**
         * Sends one complete framed Hub message using {@code format} and the remaining bytes of {@code payload}.
         *
         * @param format payload transfer format
         * @param payload read-only buffer containing one complete framed message
         * @return completion stage settling with {@link WriteOutcome} or an exception
         */
        CompletionStage<WriteOutcome> send(Format format, ByteBuffer payload);

        /**
         * Adapts a {@link SocketWriter} into a {@link TransportWriter}, mapping normal completion to
         * {@link WriteOutcome#FLUSHED} and {@link CancellationException} to {@link WriteOutcome#CANCELLED}.
         *
         * @param writer host socket writer
         * @return adapted transport writer
         */
        static TransportWriter fromSocketWriter(SocketWriter writer) {
            Objects.requireNonNull(writer, "writer");
            return fromFrameWriter(writer::send);
        }

        /**
         * Adapts a {@link FrameWriter} into a {@link TransportWriter}.
         *
         * @param writer frame send function
         * @return adapted transport writer
         */
        static TransportWriter fromFrameWriter(FrameWriter writer) {
            Objects.requireNonNull(writer, "writer");
            return (format, payload) -> {
                CompletionStage<Void> stage = writer.send(format, payload);
                if (stage == null) {
                    return null;
                }
                return stage.handle((ignored, error) -> {
                    if (error == null) {
                        return WriteOutcome.FLUSHED;
                    }
                    Throwable unwrapped = unwrapCompletion(error);
                    if (unwrapped instanceof CancellationException) {
                        return WriteOutcome.CANCELLED;
                    }
                    throw new ReplayException(HubFailure.Code.DISCONNECTED, "Transport write failed", unwrapped);
                });
            };
        }
    }

    /**
     * Cancellation handle for a scheduled monotonic alarm.
     */
    @FunctionalInterface
    public interface TimerRegistration {
        /**
         * Cancels the scheduled alarm idempotently.
         */
        void cancel();
    }

    /**
     * Monotonic alarm scheduler used for 5-second progress deadlines.
     */
    @FunctionalInterface
    public interface TimerScheduler {
        /**
         * Schedules {@code task} to execute after {@code delayNanos} monotonic nanoseconds.
         *
         * @param delayNanos positive delay in nanoseconds
         * @param task callback to execute when the delay elapses
         * @return cancellation handle for the scheduled alarm
         */
        TimerRegistration schedule(long delayNanos, Runnable task);
    }

    /**
     * Diagnostic snapshot of {@link ReplayPump} runtime state for lifecycle and cleanup assertions.
     *
     * @param currentEpoch currently active transport epoch
     * @param closed whether the pump has been terminally closed
     * @param replaying whether an outbound replay pass is currently in progress
     * @param activeTimers number of currently armed monotonic timer registrations
     * @param queuedPostReplayWrites number of outbound writes queued behind the replay/writer barrier
     * @param awaitingPeerSequence whether the 5-second peer Sequence deadline timer is armed
     * @param ackFlushInFlight whether an outbound Ack flush is currently in flight
     * @param activeLeases number of live payload leases tracked by the underlying window
     */
    public record PumpSnapshot(
            long currentEpoch,
            boolean closed,
            boolean replaying,
            int activeTimers,
            int queuedPostReplayWrites,
            boolean awaitingPeerSequence,
            boolean ackFlushInFlight,
            int activeLeases) {}

    /**
     * Handle for an outbound frame submitted through {@link ReplayPump}, supporting pre-numbering cancellation and
     * sequence inspection.
     */
    public static final class OutboundSubmission {

        private final ReplayPump owner;
        private final FramedPayload payload;
        private final boolean trackable;
        private final CompletableFuture<Void> stage = new CompletableFuture<>();
        private final AtomicBoolean cancelled = new AtomicBoolean();

        private volatile ReplayWindow.RetainedEntry entry;
        private ReplayWindow.CreditWaiter creditWaiter;

        /**
         * Creates an outbound submission record.
         *
         * @param owner owning replay pump
         * @param payload immutable framed payload
         * @param trackable whether the payload is a trackable invocation-family message
         */
        private OutboundSubmission(ReplayPump owner, FramedPayload payload, boolean trackable) {
            this.owner = owner;
            this.payload = payload;
            this.trackable = trackable;
        }

        /**
         * Returns the completion stage settling when the submission flushes, buffers while detached,
         * is cumulatively acknowledged, is replayed, is cancelled prior to numbering, or fails terminally.
         *
         * @return submission completion stage
         */
        public CompletionStage<Void> stage() {
            return stage;
        }

        /**
         * Reports whether this submission has already been assigned a sequence number in the replay ledger.
         *
         * @return {@code true} once numbered in {@link ReplayWindow}
         */
        public boolean isNumbered() {
            return entry != null;
        }

        /**
         * Returns the assigned one-based sequence number, or {@code 0} if not yet numbered or non-trackable.
         *
         * @return assigned sequence number or {@code 0}
         */
        public long sequenceId() {
            ReplayWindow.RetainedEntry e = entry;
            return e == null ? 0L : e.sequenceId();
        }

        /**
         * Cancels this submission prior to numbering, removing it from the barrier queue or credit wait without
         * allocating a sequence number or leaving a hole. Once numbered, cancellation has no effect on the ledger.
         *
         * @return {@code true} if cancelled before numbering, {@code false} if already numbered or settled
         */
        public boolean cancel() {
            if (entry != null || stage.isDone()) {
                return false;
            }
            if (!cancelled.compareAndSet(false, true)) {
                return false;
            }
            return owner.cancelSubmissionBeforeNumbering(this);
        }

        /**
         * Binds this submission to its retained ledger entry and mirrors receipt completion to {@link #stage()}.
         *
         * @param retainedEntry immutable ledger entry
         */
        private void bindEntry(ReplayWindow.RetainedEntry retainedEntry) {
            this.entry = retainedEntry;
            retainedEntry.receipt().whenComplete((ignored, error) -> {
                if (error != null) {
                    stage.completeExceptionally(error);
                } else {
                    stage.complete(null);
                }
            });
        }
    }

    /**
     * State for a single epoch's outbound replay pass driven by an iterative trampoline.
     */
    private static final class ReplayRun {
        private final long epoch;
        private final CompletableFuture<ReplayOutcome> resumeStage = new CompletableFuture<>();
        private final ReplayWindow.ReplaySnapshot snapshot;

        private TransportWriter writer;
        private int nextIndex = -1;
        private boolean pumping;
        private boolean hasPendingResult;
        private WriteOutcome pendingOutcome;
        private Throwable pendingError;
        private TimerHandle stepTimer;
        private boolean done;

        /**
         * Creates a replay run for {@code epoch} over the frozen {@code snapshot}.
         *
         * @param epoch replacement transport epoch
         * @param snapshot frozen replay snapshot
         */
        private ReplayRun(long epoch, ReplayWindow.ReplaySnapshot snapshot) {
            this.epoch = epoch;
            this.snapshot = snapshot;
        }
    }

    /**
     * Tracked monotonic timer binding a deadline to a cancellable {@link TimerRegistration}.
     */
    private static final class TimerHandle {
        private final long deadlineNanos;
        private TimerRegistration registration;
        private boolean active = true;

        /**
         * Creates an active timer handle targeting {@code deadlineNanos}.
         *
         * @param deadlineNanos monotonic expiration timestamp
         */
        private TimerHandle(long deadlineNanos) {
            this.deadlineNanos = deadlineNanos;
        }
    }

    private final Object lock = new Object();
    private final ReplayWindow window;
    private final BodyCodec codec;
    private final Format format;
    private final TimerScheduler scheduler;
    private final LongSupplier nanoClock;
    private final Consumer<HubFailure.Code> onTerminalFailure;
    private final Deque<OutboundSubmission> pendingWrites = new ArrayDeque<>();

    private boolean closed;
    private boolean terminalNotified;
    private long currentEpoch;
    private TransportWriter activeWriter;
    private boolean detached;
    private ReplayRun activeReplay;
    private boolean writerBusy;
    private boolean drainingWriter;
    private boolean pendingWriterDrain;
    private boolean ackFlushInFlight;
    private CompletableFuture<Void> activeAckStage;
    private TimerHandle peerSequenceTimer;
    private TimerHandle ackFlushTimer;
    private TimerHandle creditWaitTimer;
    private int activeTimerCount;

    /**
     * Creates a replay pump coordinating outbound replay and deadlines over {@code window} and {@code codec}.
     *
     * @param window per-session replay window
     * @param codec active Hub body codec used to encode {@code Sequence} and {@code Ack} frames
     * @param scheduler monotonic timer scheduler
     * @param nanoClock monotonic nanosecond clock
     * @param onTerminalFailure callback invoked at most once when a current-epoch fatal timeout or write error occurs
     */
    public ReplayPump(
            ReplayWindow window,
            BodyCodec codec,
            TimerScheduler scheduler,
            LongSupplier nanoClock,
            Consumer<HubFailure.Code> onTerminalFailure) {
        this.window = Objects.requireNonNull(window, "window");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.format = codec.protocol().transferFormat();
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.onTerminalFailure = Objects.requireNonNull(onTerminalFailure, "onTerminalFailure");
    }

    /**
     * Attaches the initial transport epoch on a fresh connection without emitting a {@code Sequence} control frame.
     *
     * @param epoch initial positive transport epoch (typically {@code 1})
     * @param writer active transport writer for this initial attachment
     * @throws NullPointerException if {@code writer} is null
     * @throws IllegalArgumentException if {@code epoch < 1}
     */
    public void attachInitial(long epoch, TransportWriter writer) {
        Objects.requireNonNull(writer, "writer");
        if (epoch < 1L) {
            throw new IllegalArgumentException("epoch must be positive");
        }
        synchronized (lock) {
            if (closed) {
                return;
            }
            if (epoch < currentEpoch) {
                return;
            }
            currentEpoch = epoch;
            activeWriter = writer;
            detached = false;
            writerBusy = false;
        }
        drainWriterLane();
    }

    /**
     * Attaches the initial transport epoch using a {@link FrameWriter}.
     *
     * @param epoch initial positive transport epoch
     * @param writer frame send function
     */
    public void attachInitialFrameWriter(long epoch, FrameWriter writer) {
        attachInitial(epoch, TransportWriter.fromFrameWriter(writer));
    }

    /**
     * Attaches the initial transport epoch using a {@link SocketWriter}.
     *
     * @param epoch initial positive transport epoch
     * @param writer host socket writer
     */
    public void attachInitial(long epoch, SocketWriter writer) {
        attachInitial(epoch, TransportWriter.fromSocketWriter(writer));
    }

    /**
     * Starts an outbound replay pass on replacement {@code epoch} using an immediate {@link TransportWriter}.
     *
     * @param epoch strictly increasing replacement transport epoch
     * @param writer acquired replacement transport writer
     * @return stage completing with {@link ReplayOutcome#COMPLETED} after snapshot flush,
     *     {@link ReplayOutcome#DETACHED} on mid-replay fence, or exceptionally on current-epoch failure
     */
    public CompletionStage<ReplayOutcome> startReplay(long epoch, TransportWriter writer) {
        Objects.requireNonNull(writer, "writer");
        return startReplay(epoch, CompletableFuture.completedFuture(writer));
    }

    /**
     * Starts an outbound replay pass on replacement {@code epoch} using an immediate {@link FrameWriter}.
     *
     * @param epoch strictly increasing replacement transport epoch
     * @param writer replacement frame writer
     * @return replay completion stage
     */
    public CompletionStage<ReplayOutcome> startReplayWithFrameWriter(long epoch, FrameWriter writer) {
        return startReplay(epoch, TransportWriter.fromFrameWriter(writer));
    }

    /**
     * Starts an outbound replay pass on replacement {@code epoch} using an immediate {@link SocketWriter}.
     *
     * @param epoch strictly increasing replacement transport epoch
     * @param writer host socket writer
     * @return replay completion stage
     */
    public CompletionStage<ReplayOutcome> startReplay(long epoch, SocketWriter writer) {
        return startReplay(epoch, TransportWriter.fromSocketWriter(writer));
    }

    /**
     * Starts an outbound replay pass on replacement {@code epoch} with asynchronous writer acquisition guarded by a
     * 5-second monotonic progress deadline.
     *
     * <p>Fences any previous active epoch without failing the logical session, applies any deferred Ack from an
     * interrupted replay before freezing the new snapshot, arms the 5-second peer {@code Sequence} arrival deadline,
     * and emits {@code Sequence(floor)} followed by all frozen snapshot frames in ascending order.
     *
     * @param epoch strictly increasing replacement transport epoch
     * @param writerAcquisition completion stage supplying the replacement transport writer
     * @return replay completion stage
     */
    public CompletionStage<ReplayOutcome> startReplay(long epoch, CompletionStage<TransportWriter> writerAcquisition) {
        Objects.requireNonNull(writerAcquisition, "writerAcquisition");

        List<TimerRegistration> toCancel = new ArrayList<>();
        ReplayRun previousRun;
        CompletableFuture<Void> previousAckStage;
        ReplayRun run;
        TimerHandle seqArrivalHandle = null;
        TimerHandle acqHandle;
        boolean armPeerSeqTimer;
        ReplayWindow.DeferredEffects replacementEffects = ReplayWindow.DeferredEffects.NONE;

        synchronized (lock) {
            if (closed || window.isClosed()) {
                return CompletableFuture.failedFuture(
                        new ReplayException(HubFailure.Code.DISCONNECTED, "Replay session is already closed"));
            }
            if (epoch <= currentEpoch) {
                return CompletableFuture.failedFuture(
                        new ReplayException(HubFailure.Code.DISCONNECTED, "Stale replacement epoch rejected"));
            }

            // Fence any previous epoch and cancel its timers before freezing the new snapshot.
            previousRun = activeReplay;
            if (previousRun != null) {
                previousRun.done = true;
                cancelTimerLocked(previousRun.stepTimer, toCancel);
                previousRun.stepTimer = null;
                activeReplay = null;
            }
            cancelTimerLocked(peerSequenceTimer, toCancel);
            peerSequenceTimer = null;
            cancelTimerLocked(ackFlushTimer, toCancel);
            ackFlushTimer = null;
            previousAckStage = activeAckStage;
            activeAckStage = null;
            ackFlushInFlight = false;
            writerBusy = false;
            activeWriter = null;
            detached = false;
            currentEpoch = epoch;

            // Advance window epoch (which also applies any deferred Ack credit from an interrupted replay pass).
            if (window.currentEpoch() < epoch) {
                replacementEffects = window.beginReplacementDeferred(epoch).effects();
            }
            ReplayWindow.ReplaySnapshot snapshot = window.freezeSnapshot();
            run = new ReplayRun(epoch, snapshot);
            activeReplay = run;

            armPeerSeqTimer = window.isExpectingSequence();
            if (armPeerSeqTimer) {
                seqArrivalHandle = createTimerLocked();
                peerSequenceTimer = seqArrivalHandle;
            }
            acqHandle = createTimerLocked();
            run.stepTimer = acqHandle;
        }

        // Release all external side effects outside lock.
        cancelRegistrations(toCancel);
        replacementEffects.settle();
        if (previousRun != null) {
            previousRun.resumeStage.complete(ReplayOutcome.DETACHED);
        }
        if (previousAckStage != null) {
            previousAckStage.complete(null);
        }

        if (armPeerSeqTimer) {
            final TimerHandle handle = seqArrivalHandle;
            scheduleTimer(handle, () -> onPeerSequenceTimeout(epoch));
        }

        final TimerHandle acquisitionTimer = acqHandle;
        scheduleTimer(acquisitionTimer, () -> onWriterAcquisitionTimeout(run));

        writerAcquisition.whenComplete((writer, error) -> onWriterAcquired(run, acquisitionTimer, writer, error));
        return run.resumeStage;
    }

    /**
     * Fences {@code epoch} on an eligible unexpected transport detach without failing the logical session.
     *
     * <p>Cancels all timers for {@code epoch}, applies any deferred Ack credit from an interrupted replay pass,
     * completes any in-progress replay stage with {@link ReplayOutcome#DETACHED}, and ignores stale epochs.
     *
     * @param epoch transport epoch being detached
     * @return {@code true} if {@code epoch} was current and detached, {@code false} if stale or closed
     */
    public boolean detach(long epoch) {
        List<TimerRegistration> toCancel = new ArrayList<>();
        ReplayRun fencedRun;
        CompletableFuture<Void> fencedAckStage;
        synchronized (lock) {
            if (closed || epoch != currentEpoch) {
                return false;
            }
            detached = true;
            activeWriter = null;
            writerBusy = false;
            ackFlushInFlight = false;
            fencedAckStage = activeAckStage;
            activeAckStage = null;
            fencedRun = activeReplay;
            if (fencedRun != null) {
                fencedRun.done = true;
                cancelTimerLocked(fencedRun.stepTimer, toCancel);
                fencedRun.stepTimer = null;
                activeReplay = null;
            }
            cancelTimerLocked(peerSequenceTimer, toCancel);
            peerSequenceTimer = null;
            cancelTimerLocked(ackFlushTimer, toCancel);
            ackFlushTimer = null;
        }

        cancelRegistrations(toCancel);
        window.detach(epoch);
        if (fencedRun != null) {
            fencedRun.resumeStage.complete(ReplayOutcome.DETACHED);
        }
        if (fencedAckStage != null) {
            fencedAckStage.complete(null);
        }
        drainWriterLane();
        return true;
    }

    /**
     * Delivers a peer {@code Sequence(sequenceId)} received on {@code epoch}, cancelling the 5-second peer Sequence
     * deadline on acceptance. A late Sequence fails with {@link HubFailure.Code#TIMEOUT} even when
     * the scheduler has not delivered its alarm. Invalid controls fail with {@link HubFailure.Code#PROTOCOL}.
     *
     * @param epoch transport epoch on which the Sequence frame arrived
     * @param sequenceId peer-announced starting inbound sequence number
     * @return window control result, or {@link ReplayWindow.ControlResult.Ignored#INSTANCE} for stale epochs
     */
    public ReplayWindow.ControlResult onPeerSequence(long epoch, long sequenceId) {
        TimerRegistration cancelledTimer = null;
        ReplayWindow.ControlResult result;
        synchronized (lock) {
            if (closed) {
                return new ReplayWindow.ControlResult.Rejected(HubFailure.Code.DISCONNECTED, "Replay pump is closed");
            }
            if (detached || epoch != currentEpoch) {
                return ReplayWindow.ControlResult.Ignored.INSTANCE;
            }
            result = deadlineReachedLocked(peerSequenceTimer)
                    ? new ReplayWindow.ControlResult.Rejected(
                            HubFailure.Code.TIMEOUT, "Peer Sequence arrived after the replay deadline")
                    : window.onSequence(sequenceId);
            if (result instanceof ReplayWindow.ControlResult.Accepted) {
                List<TimerRegistration> list = new ArrayList<>(1);
                cancelTimerLocked(peerSequenceTimer, list);
                peerSequenceTimer = null;
                if (!list.isEmpty()) {
                    cancelledTimer = list.get(0);
                }
            }
        }
        if (cancelledTimer != null) {
            cancelledTimer.cancel();
        }
        if (result instanceof ReplayWindow.ControlResult.Rejected rejected) {
            terminate(rejected.code(), rejected.reason());
        }
        return result;
    }

    /**
     * Delivers a peer {@code Ack(ackId)} received on {@code epoch}, terminating the session on protocol
     * violations or expired credit waits and draining writers when credit becomes available in time.
     *
     * @param epoch transport epoch on which the Ack arrived
     * @param ackId peer-reported cumulative acknowledgment number
     * @return window Ack result, or {@link ReplayWindow.AckResult.Ignored#INSTANCE} for stale epochs
     */
    public ReplayWindow.AckResult onPeerAck(long epoch, long ackId) {
        ReplayWindow.AckResult result;
        ReplayWindow.DeferredEffects effects = ReplayWindow.DeferredEffects.NONE;
        synchronized (lock) {
            if (closed) {
                return new ReplayWindow.AckResult.Rejected(HubFailure.Code.DISCONNECTED, "Replay pump is closed");
            }
            if (detached || epoch != currentEpoch) {
                return ReplayWindow.AckResult.Ignored.INSTANCE;
            }
            if (deadlineReachedLocked(creditWaitTimer)) {
                result = new ReplayWindow.AckResult.Rejected(
                        HubFailure.Code.TIMEOUT, "Outbound credit wait timed out after 5 seconds");
            } else {
                ReplayWindow.AckOutcome outcome = window.onAckDeferred(ackId);
                result = outcome.result();
                effects = outcome.effects();
            }
        }
        effects.settle();
        if (result instanceof ReplayWindow.AckResult.Rejected rejected) {
            terminate(rejected.code(), rejected.reason());
        } else if (result instanceof ReplayWindow.AckResult.Applied applied && applied.waiterWoken()) {
            drainWriterLane();
        }
        return result;
    }

    /**
     * Records a partial transport callback notification on {@code epoch}.
     *
     * <p>Per SR-ACK, partial progress NEVER restarts any 5-second progress deadline.
     *
     * @param epoch transport epoch reporting partial progress
     */
    public void onPartialProgress(long epoch) {
        // Intentionally does not restart any monotonic progress deadline.
    }

    /**
     * Attempts to transmit a keep-alive {@code Ping} frame on {@code epoch} when attached and idle,
     * returning {@code false} without writing whenever replay is active, detached, busy, or closed.
     *
     * @param epoch current transport epoch
     * @param pingPayload immutable framed Ping payload
     * @return {@code true} if the Ping was handed to the writer, {@code false} if suppressed
     */
    public boolean trySendPing(long epoch, FramedPayload pingPayload) {
        Objects.requireNonNull(pingPayload, "pingPayload");
        TransportWriter writer;
        ReplayWindow.FrameLease lease;
        synchronized (lock) {
            if (closed
                    || epoch != currentEpoch
                    || detached
                    || activeReplay != null
                    || activeWriter == null
                    || writerBusy
                    || ackFlushInFlight) {
                return false;
            }
            writerBusy = true;
            writer = activeWriter;
            lease = window.acquireLease(pingPayload);
        }
        CompletionStage<WriteOutcome> sendStage;
        try {
            sendStage = writer.send(format, lease.payload().asReadOnlyBuffer());
        } catch (RuntimeException ex) {
            lease.release();
            onNonReplaySendFinished(epoch, WriteOutcome.CLOSED, ex, null);
            return true;
        }
        if (sendStage == null) {
            lease.release();
            onNonReplaySendFinished(
                    epoch, WriteOutcome.CLOSED, new IllegalStateException("Transport writer returned null stage"), null);
            return true;
        }
        sendStage.whenComplete((outcome, error) -> {
            lease.release();
            onNonReplaySendFinished(epoch, outcome, error, null);
        });
        return true;
    }

    /**
     * Evaluates {@link ReplayWindow#pollDueAck()} and, if an Ack is due on attached {@code epoch}, transmits it with
     * a 5-second monotonic progress deadline.
     *
     * <p>While replay is active or detached, records the pending Ack intent inside {@link ReplayWindow} without
     * interleaving on the wire so it flushes automatically right after the replay snapshot completes.
     *
     * @param epoch transport epoch evaluating the Ack tick
     * @return completion stage settling when the Ack flush finishes (or immediately if no Ack was emitted now)
     */
    public CompletionStage<Void> sendDueAckIfReady(long epoch) {
        ReplayWindow.DueAck due;
        CompletableFuture<Void> ackStage;
        TransportWriter writer;
        TimerHandle timerHandle;

        synchronized (lock) {
            if (closed || epoch != currentEpoch) {
                return CompletableFuture.completedFuture(null);
            }
            Optional<ReplayWindow.DueAck> dueOpt = window.pollDueAck();
            if (dueOpt.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            if (detached || activeReplay != null || activeWriter == null || writerBusy || ackFlushInFlight) {
                // Re-arm pending intent on detach/busy so writer lane drains it next.
                window.onAckAbortedOnDetach(epoch);
                return CompletableFuture.completedFuture(null);
            }
            due = dueOpt.get();
            ackFlushInFlight = true;
            writerBusy = true;
            ackStage = new CompletableFuture<>();
            activeAckStage = ackStage;
            writer = activeWriter;
            timerHandle = createTimerLocked();
            ackFlushTimer = timerHandle;
        }

        dispatchAckSend(due, writer, ackStage, timerHandle);
        return ackStage;
    }

    /**
     * Submits a trackable outbound invocation-family frame through the serialized replay-aware pipeline.
     *
     * <p>While replay is active, queues the submission in FIFO order behind the replay barrier without numbering it
     * early. While detached, admits and numbers immediately into the ledger when credit permits. While attached,
     * numbers before transport I/O and writes in FIFO order.
     *
     * @param payload immutable framed payload
     * @return submission handle exposing completion stage, numbering state, and pre-numbering cancellation
     */
    public OutboundSubmission submitOutboundTrackable(FramedPayload payload) {
        Objects.requireNonNull(payload, "payload");
        return submitInternal(payload, true);
    }

    /**
     * Submits an outbound frame (trackable or control) through the serialized replay-aware pipeline.
     *
     * @param payload immutable framed payload
     * @param trackable {@code true} for Hub types 1 through 5, {@code false} for non-counted frames
     * @return completion stage settling when the frame flushes, buffers, or fails
     */
    public CompletionStage<Void> submitOutbound(FramedPayload payload, boolean trackable) {
        Objects.requireNonNull(payload, "payload");
        return submitInternal(payload, trackable).stage();
    }

    /**
     * Idempotently closes this replay pump and its underlying {@link ReplayWindow} with
     * {@link HubFailure.Code#DISCONNECTED}, cancelling all scheduled timers and failing pending replay and write stages.
     */
    public void close() {
        close(HubFailure.Code.DISCONNECTED);
    }

    /**
     * Idempotently closes this replay pump and its underlying {@link ReplayWindow} with {@code code}, cancelling all
     * scheduled timers and failing pending replay and write stages without invoking {@code onTerminalFailure}.
     *
     * @param code non-null terminal failure code
     */
    public void close(HubFailure.Code code) {
        Objects.requireNonNull(code, "code");
        shutdownInternal(code, "Replay pump closed (" + code + ")", false);
    }

    /**
     * Returns a point-in-time diagnostic snapshot of this pump's epoch, timer, and queue state.
     *
     * @return immutable pump snapshot
     */
    public PumpSnapshot pumpSnapshot() {
        synchronized (lock) {
            return new PumpSnapshot(
                    currentEpoch,
                    closed,
                    activeReplay != null,
                    activeTimerCount,
                    pendingWrites.size(),
                    peerSequenceTimer != null,
                    ackFlushInFlight,
                    window.snapshot().activeLeases());
        }
    }

    /**
     * Internal entry point for submitting trackable or non-trackable outbound frames.
     *
     * @param payload immutable framed payload
     * @param trackable whether the payload is trackable
     * @return submission handle
     */
    private OutboundSubmission submitInternal(FramedPayload payload, boolean trackable) {
        OutboundSubmission submission = new OutboundSubmission(this, payload, trackable);
        boolean rejectedClosed = false;
        boolean tryDrain = false;
        ReplayWindow.RecordResult detachedRecord = null;
        ReplayWindow.DeferredEffects detachedEffects = ReplayWindow.DeferredEffects.NONE;
        boolean attachWaiter = false;

        synchronized (lock) {
            if (closed || window.isClosed()) {
                rejectedClosed = true;
            } else if (detached && activeReplay == null && trackable && window.isEnabled() && pendingWrites.isEmpty()) {
                if (window.canAdmitOutbound()) {
                    ReplayWindow.RecordOutcome outcome = window.recordOutboundDeferred(payload);
                    detachedRecord = outcome.result();
                    detachedEffects = outcome.effects();
                } else {
                    pendingWrites.addLast(submission);
                    attachWaiter = true;
                }
            } else {
                pendingWrites.addLast(submission);
                tryDrain = !detached && activeReplay == null && activeWriter != null && !writerBusy && !ackFlushInFlight;
            }
        }

        if (rejectedClosed) {
            submission.stage.completeExceptionally(
                    new ReplayException(HubFailure.Code.DISCONNECTED, "Replay pump is closed"));
            return submission;
        }
        if (detachedRecord != null) {
            if (detachedRecord instanceof ReplayWindow.RecordResult.Recorded recorded) {
                submission.bindEntry(recorded.entry());
                detachedEffects.settle();
            } else if (detachedRecord instanceof ReplayWindow.RecordResult.Rejected rejected) {
                detachedEffects.settle();
                submission.stage.completeExceptionally(new ReplayException(rejected.code(), rejected.reason()));
                terminate(rejected.code(), rejected.reason());
            } else {
                detachedEffects.settle();
                submission.stage.complete(null);
            }
            return submission;
        }
        if (attachWaiter) {
            armHeadCreditWaiterIfNeeded();
            return submission;
        }
        if (tryDrain) {
            drainWriterLane();
        }
        return submission;
    }

    /**
     * Removes a submission prior to numbering and fails its stage with {@link HubFailure.Code#CANCELLED}.
     *
     * @param submission submission being cancelled
     * @return {@code true} if removed prior to numbering
     */
    private boolean cancelSubmissionBeforeNumbering(OutboundSubmission submission) {
        boolean removed;
        ReplayWindow.CreditWaiter waiterToCancel = null;
        TimerRegistration cancelledTimer = null;
        synchronized (lock) {
            if (submission.entry != null) {
                return false;
            }
            removed = pendingWrites.remove(submission);
            waiterToCancel = submission.creditWaiter;
            submission.creditWaiter = null;
            if (removed && waiterToCancel != null) {
                List<TimerRegistration> list = new ArrayList<>(1);
                cancelTimerLocked(creditWaitTimer, list);
                creditWaitTimer = null;
                if (!list.isEmpty()) {
                    cancelledTimer = list.get(0);
                }
            }
        }
        if (cancelledTimer != null) {
            cancelledTimer.cancel();
        }
        if (waiterToCancel != null) {
            waiterToCancel.cancel();
        }
        if (removed) {
            submission.stage.completeExceptionally(
                    new ReplayException(HubFailure.Code.CANCELLED, "Outbound write cancelled before numbering"));
            drainWriterLane();
        }
        return removed;
    }

    /**
     * Handles completion of asynchronous writer acquisition for {@code run}.
     *
     * @param run active replay run
     * @param acqTimer acquisition deadline timer handle
     * @param writer acquired transport writer, possibly null on error
     * @param error acquisition failure, possibly null
     */
    private void onWriterAcquired(
            ReplayRun run, TimerHandle acqTimer, TransportWriter writer, Throwable error) {
        List<TimerRegistration> toCancel = new ArrayList<>(1);
        boolean shouldPump = false;
        HubFailure.Code failureCode = null;
        String failReason = null;

        synchronized (lock) {
            if (run.done || closed || activeReplay != run || run.epoch != currentEpoch) {
                return;
            }
            boolean expired = deadlineReachedLocked(acqTimer);
            cancelTimerLocked(acqTimer, toCancel);
            if (run.stepTimer == acqTimer) {
                run.stepTimer = null;
            }
            if (expired) {
                run.done = true;
                failureCode = HubFailure.Code.TIMEOUT;
                failReason = "Replay writer acquisition timed out after 5 seconds";
            } else if (error != null || writer == null) {
                run.done = true;
                failureCode = HubFailure.Code.DISCONNECTED;
                failReason = error != null ? "Replay writer acquisition failed" : "Replay writer acquisition returned null";
            } else {
                run.writer = writer;
                shouldPump = true;
            }
        }

        cancelRegistrations(toCancel);
        if (failureCode != null) {
            terminate(failureCode, failReason);
            return;
        }
        if (shouldPump) {
            pumpReplay(run);
        }
    }

    /**
     * Iteratively pumps {@code Sequence(floor)} and all frozen snapshot frames for {@code run} using a trampoline
     * so synchronous completions execute in constant stack space.
     *
     * @param run active replay run
     */
    private void pumpReplay(ReplayRun run) {
        synchronized (lock) {
            if (run.pumping) {
                return;
            }
            run.pumping = true;
        }

        while (true) {
            List<TimerRegistration> toCancel = new ArrayList<>(1);
            ReplayWindow.RetainedEntry flushedEntry = null;
            FramedPayload nextPayload = null;
            TransportWriter writer = null;
            TimerHandle nextStepTimer = null;
            ReplayWindow.FrameLease lease = null;
            int stepIndex = -1;
            long epoch = run.epoch;
            boolean finishedSnapshot = false;
            boolean failed = false;
            HubFailure.Code failureCode = null;
            String failureDetail = null;

            synchronized (lock) {
                if (run.done || closed || activeReplay != run || run.epoch != currentEpoch) {
                    run.pumping = false;
                    return;
                }

                if (run.hasPendingResult) {
                    run.hasPendingResult = false;
                    WriteOutcome outcome = run.pendingOutcome;
                    Throwable err = run.pendingError;
                    run.pendingOutcome = null;
                    run.pendingError = null;

                    // Deferred acknowledgments cannot release credit after the original wait expired.
                    boolean creditExpired = deadlineReachedLocked(creditWaitTimer);
                    boolean expired = creditExpired || deadlineReachedLocked(run.stepTimer);
                    cancelTimerLocked(run.stepTimer, toCancel);
                    run.stepTimer = null;

                    if (expired || err != null || outcome != WriteOutcome.FLUSHED) {
                        run.done = true;
                        run.pumping = false;
                        failed = true;
                        failureCode = expired ? HubFailure.Code.TIMEOUT : HubFailure.Code.DISCONNECTED;
                        if (creditExpired) {
                            failureDetail = "Outbound credit wait timed out after 5 seconds";
                        } else {
                            failureDetail = expired
                                    ? "Replay frame flush timed out after 5 seconds"
                                    : "Replay frame flush failed, cancelled, or closed prematurely";
                        }
                    } else {
                        if (run.nextIndex >= 0 && run.nextIndex < run.snapshot.entries().size()) {
                            flushedEntry = run.snapshot.entries().get(run.nextIndex);
                        }
                        run.nextIndex++;
                    }
                }

                if (!failed) {
                    if (run.writer == null) {
                        run.pumping = false;
                    } else if (run.nextIndex >= run.snapshot.entries().size()) {
                        run.done = true;
                        run.pumping = false;
                        activeReplay = null;
                        activeWriter = run.writer;
                        finishedSnapshot = true;
                    } else {
                        stepIndex = run.nextIndex;
                        if (stepIndex == -1) {
                            WireEncodeResult encoded = WireEncoder.encode(
                                    codec, new WireMessage.Sequence(run.snapshot.floor()));
                            if (encoded instanceof WireEncodeResult.Encoded ok) {
                                nextPayload = ok.payload();
                            } else {
                                run.done = true;
                                run.pumping = false;
                                failed = true;
                                failureCode = HubFailure.Code.INTERNAL;
                                failureDetail = "Failed to encode Sequence control frame";
                            }
                        } else {
                            nextPayload = run.snapshot.entries().get(stepIndex).payload();
                        }

                        if (!failed) {
                            writer = run.writer;
                            lease = window.acquireLease(nextPayload);
                            nextStepTimer = createTimerLocked();
                            run.stepTimer = nextStepTimer;
                        }
                    }
                }
            }

            // Execute side effects outside lock.
            cancelRegistrations(toCancel);
            if (flushedEntry != null) {
                flushedEntry.markFlushed();
            }

            if (failed) {
                terminate(failureCode, failureDetail);
                return;
            }

            if (finishedSnapshot) {
                window.completeReplayPass(epoch);
                run.resumeStage.complete(ReplayOutcome.COMPLETED);
                drainWriterLane();
                return;
            }

            if (writer == null) {
                return;
            }

            final int currentStep = stepIndex;
            final TimerHandle armedTimer = nextStepTimer;
            final ReplayWindow.FrameLease activeLease = lease;
            // Settling the prior receipt may have detached this epoch and cancelled the next step.
            if (!scheduleTimer(armedTimer, () -> onReplayStepTimeout(run, currentStep, armedTimer))) {
                activeLease.release();
                return;
            }

            CompletionStage<WriteOutcome> sendStage;
            try {
                sendStage = writer.send(format, activeLease.payload().asReadOnlyBuffer());
            } catch (RuntimeException ex) {
                activeLease.release();
                synchronized (lock) {
                    if (run.done || closed || activeReplay != run || run.epoch != currentEpoch) {
                        run.pumping = false;
                        return;
                    }
                    run.hasPendingResult = true;
                    run.pendingOutcome = WriteOutcome.CLOSED;
                    run.pendingError = ex;
                }
                continue;
            }

            if (sendStage == null) {
                activeLease.release();
                synchronized (lock) {
                    if (run.done || closed || activeReplay != run || run.epoch != currentEpoch) {
                        run.pumping = false;
                        return;
                    }
                    run.hasPendingResult = true;
                    run.pendingOutcome = WriteOutcome.CLOSED;
                    run.pendingError = new IllegalStateException("Transport writer returned null stage");
                }
                continue;
            }

            sendStage.whenComplete((outcome, err) -> onReplaySendSettled(run, currentStep, activeLease, outcome, err));

            synchronized (lock) {
                if (!run.hasPendingResult) {
                    run.pumping = false;
                    return;
                }
            }
        }
    }

    /**
     * Handles settlement of a single replay frame or {@code Sequence(floor)} send, always retiring its own lease first.
     *
     * @param run replay run that issued the send
     * @param stepIndex index of the frame ({@code -1} for Sequence, {@code 0..n-1} for snapshot entries)
     * @param lease payload lease owned by this send
     * @param outcome write outcome, possibly null on error
     * @param error send failure, possibly null
     */
    private void onReplaySendSettled(
            ReplayRun run,
            int stepIndex,
            ReplayWindow.FrameLease lease,
            WriteOutcome outcome,
            Throwable error) {
        lease.release();
        boolean invokePump = false;
        synchronized (lock) {
            if (run.done || closed || activeReplay != run || run.epoch != currentEpoch || run.nextIndex != stepIndex) {
                return;
            }
            run.hasPendingResult = true;
            run.pendingOutcome = (error == null && outcome == null) ? WriteOutcome.CLOSED : outcome;
            run.pendingError = error;
            if (!run.pumping) {
                invokePump = true;
            }
        }
        if (invokePump) {
            pumpReplay(run);
        }
    }

    /**
     * Serialized post-replay and attached writer lane drainer prioritizing deferred Ack ahead of queued FIFO writes.
     */
    private void drainWriterLane() {
        synchronized (lock) {
            if (drainingWriter) {
                pendingWriterDrain = true;
                return;
            }
            drainingWriter = true;
        }

        while (true) {
            ReplayWindow.DueAck dueAck = null;
            CompletableFuture<Void> ackStage = null;
            TimerHandle ackTimer = null;
            OutboundSubmission nextWrite = null;
            TransportWriter writer = null;
            long epoch = 0L;
            ReplayWindow.FrameLease writeLease = null;
            ReplayWindow.RecordResult recordResult = null;
            ReplayWindow.DeferredEffects recordEffects = ReplayWindow.DeferredEffects.NONE;
            boolean detachedBuffered = false;
            boolean waitForCredit = false;

            synchronized (lock) {
                pendingWriterDrain = false;
                if (closed || activeReplay != null) {
                    drainingWriter = false;
                    return;
                }
                if (detached) {
                    // While detached, drain any qualifying trackable writes into the replay ledger in FIFO order.
                    while (!pendingWrites.isEmpty()) {
                        OutboundSubmission head = pendingWrites.peekFirst();
                        if (head.cancelled.get() || head.stage.isDone()) {
                            pendingWrites.pollFirst();
                            continue;
                        }
                        if (!head.trackable || !window.isEnabled()) {
                            break;
                        }
                        if (head.creditWaiter != null) {
                            if (!head.creditWaiter.isDone()) {
                                waitForCredit = true;
                                break;
                            }
                            if (head.creditWaiter.stage().toCompletableFuture().isCompletedExceptionally()) {
                                pendingWrites.pollFirst();
                                head.creditWaiter = null;
                                continue;
                            }
                            head.creditWaiter = null;
                        } else if (!window.canAdmitOutbound()) {
                            waitForCredit = true;
                            break;
                        }
                        ReplayWindow.RecordOutcome outcome = window.recordOutboundDeferred(head.payload);
                        recordResult = outcome.result();
                        recordEffects = outcome.effects();
                        nextWrite = pendingWrites.pollFirst();
                        detachedBuffered = true;
                        break;
                    }
                } else if (activeWriter == null || writerBusy || ackFlushInFlight) {
                    drainingWriter = false;
                    return;
                } else {
                    epoch = currentEpoch;
                    writer = activeWriter;

                    // Priority 1: drain any due / deferred cumulative Ack ahead of FIFO application writes.
                    Optional<ReplayWindow.DueAck> dueOpt = window.pollDueAck();
                    if (dueOpt.isPresent()) {
                        dueAck = dueOpt.get();
                        ackFlushInFlight = true;
                        writerBusy = true;
                        ackStage = new CompletableFuture<>();
                        activeAckStage = ackStage;
                        ackTimer = createTimerLocked();
                        ackFlushTimer = ackTimer;
                    } else {
                        // Priority 2: drain queued FIFO outbound writes.
                        while (!pendingWrites.isEmpty()) {
                            OutboundSubmission head = pendingWrites.peekFirst();
                            if (head.cancelled.get() || head.stage.isDone()) {
                                pendingWrites.pollFirst();
                                continue;
                            }
                            if (head.trackable && window.isEnabled() && !head.isNumbered()) {
                                if (head.creditWaiter != null) {
                                    if (!head.creditWaiter.isDone()) {
                                        waitForCredit = true;
                                        break;
                                    }
                                    if (head.creditWaiter.stage().toCompletableFuture().isCompletedExceptionally()) {
                                        pendingWrites.pollFirst();
                                        head.creditWaiter = null;
                                        continue;
                                    }
                                    head.creditWaiter = null;
                                } else if (!window.canAdmitOutbound()) {
                                    waitForCredit = true;
                                    break;
                                }
                                ReplayWindow.RecordOutcome outcome = window.recordOutboundDeferred(head.payload);
                                recordResult = outcome.result();
                                recordEffects = outcome.effects();
                                if (recordResult instanceof ReplayWindow.RecordResult.Rejected) {
                                    pendingWrites.pollFirst();
                                    nextWrite = head;
                                    break;
                                }
                            }
                            nextWrite = pendingWrites.pollFirst();
                            writerBusy = true;
                            writeLease = window.acquireLease(nextWrite.payload);
                            break;
                        }
                    }
                }
            }

            if (dueAck != null) {
                dispatchAckSend(dueAck, writer, ackStage, ackTimer);
            } else if (waitForCredit) {
                armHeadCreditWaiterIfNeeded();
                synchronized (lock) {
                    if (!pendingWriterDrain) {
                        drainingWriter = false;
                        return;
                    }
                }
                continue;
            } else if (detachedBuffered) {
                if (recordResult instanceof ReplayWindow.RecordResult.Rejected rejected) {
                    recordEffects.settle();
                    nextWrite.stage.completeExceptionally(new ReplayException(rejected.code(), rejected.reason()));
                    terminate(rejected.code(), rejected.reason());
                    synchronized (lock) {
                        drainingWriter = false;
                    }
                    return;
                }
                if (recordResult instanceof ReplayWindow.RecordResult.Recorded recorded) {
                    nextWrite.bindEntry(recorded.entry());
                    recordEffects.settle();
                } else {
                    recordEffects.settle();
                    nextWrite.stage.complete(null);
                }
                continue;
            } else if (nextWrite != null) {
                if (recordResult instanceof ReplayWindow.RecordResult.Rejected rejected) {
                    recordEffects.settle();
                    nextWrite.stage.completeExceptionally(new ReplayException(rejected.code(), rejected.reason()));
                    terminate(rejected.code(), rejected.reason());
                    synchronized (lock) {
                        drainingWriter = false;
                    }
                    return;
                }
                if (recordResult instanceof ReplayWindow.RecordResult.Recorded recorded) {
                    nextWrite.bindEntry(recorded.entry());
                }
                recordEffects.settle();
                dispatchNormalWrite(epoch, writer, nextWrite, writeLease);
            } else {
                synchronized (lock) {
                    if (!pendingWriterDrain) {
                        drainingWriter = false;
                        return;
                    }
                }
                continue;
            }

            synchronized (lock) {
                if (!pendingWriterDrain) {
                    drainingWriter = false;
                    return;
                }
            }
        }
    }

    /**
     * Encodes and transmits a due {@code Ack} control message with its 5-second monotonic progress deadline.
     *
     * @param due snapshotted due Ack parameters
     * @param writer active transport writer
     * @param ackStage stage tracking this Ack flush
     * @param timerHandle armed 5-second deadline timer handle
     */
    private void dispatchAckSend(
            ReplayWindow.DueAck due,
            TransportWriter writer,
            CompletableFuture<Void> ackStage,
            TimerHandle timerHandle) {
        WireEncodeResult encoded = WireEncoder.encode(codec, new WireMessage.Ack(due.ackNumber()));
        if (!(encoded instanceof WireEncodeResult.Encoded ok)) {
            onAckSendSettled(
                    due,
                    null,
                    timerHandle,
                    ackStage,
                    WriteOutcome.CLOSED,
                    new IllegalStateException("Failed to encode Ack frame"));
            return;
        }
        ReplayWindow.FrameLease lease = window.acquireLease(ok.payload());
        if (!scheduleTimer(timerHandle, () -> onAckFlushTimeout(due.epoch(), timerHandle, ackStage))) {
            lease.release();
            return;
        }

        CompletionStage<WriteOutcome> sendStage;
        try {
            sendStage = writer.send(format, lease.payload().asReadOnlyBuffer());
        } catch (RuntimeException ex) {
            onAckSendSettled(due, lease, timerHandle, ackStage, WriteOutcome.CLOSED, ex);
            return;
        }
        if (sendStage == null) {
            onAckSendSettled(
                    due,
                    lease,
                    timerHandle,
                    ackStage,
                    WriteOutcome.CLOSED,
                    new IllegalStateException("Transport writer returned null stage for Ack"));
            return;
        }
        sendStage.whenComplete((outcome, error) -> onAckSendSettled(due, lease, timerHandle, ackStage, outcome, error));
    }

    /**
     * Handles settlement of an outbound Ack flush, always releasing its lease and guarding against stale epochs.
     *
     * @param due Ack metadata snapshotted at send
     * @param lease payload lease, possibly null if encoding failed
     * @param timerHandle deadline timer handle
     * @param ackStage completion stage for this Ack
     * @param outcome transport write outcome
     * @param error send exception, if any
     */
    private void onAckSendSettled(
            ReplayWindow.DueAck due,
            ReplayWindow.FrameLease lease,
            TimerHandle timerHandle,
            CompletableFuture<Void> ackStage,
            WriteOutcome outcome,
            Throwable error) {
        if (lease != null) {
            lease.release();
        }
        List<TimerRegistration> toCancel = new ArrayList<>(1);
        boolean current;
        boolean expired;
        synchronized (lock) {
            current = !closed && !detached && due.epoch() == currentEpoch && ackFlushTimer == timerHandle;
            expired = current && deadlineReachedLocked(timerHandle);
            if (current) {
                cancelTimerLocked(timerHandle, toCancel);
                ackFlushTimer = null;
                ackFlushInFlight = false;
                writerBusy = false;
                if (activeAckStage == ackStage) {
                    activeAckStage = null;
                }
            }
        }
        cancelRegistrations(toCancel);
        if (!current) {
            return;
        }
        if (expired || error != null || outcome != WriteOutcome.FLUSHED) {
            HubFailure.Code code = expired ? HubFailure.Code.TIMEOUT : HubFailure.Code.DISCONNECTED;
            String reason = expired ? "Outbound Ack flush timed out after 5 seconds" : "Outbound Ack flush failed";
            ackStage.completeExceptionally(new ReplayException(code, reason, error));
            terminate(code, reason);
            return;
        }
        window.onAckFlushed(due.epoch(), due.ackNumber(), due.repeatGeneration());
        ackStage.complete(null);
        drainWriterLane();
    }

    /**
     * Dispatches a single normal outbound frame on the active writer holding a tracked {@link ReplayWindow.FrameLease}.
     *
     * @param epoch active transport epoch
     * @param writer active transport writer
     * @param submission outbound submission being written
     * @param lease acquired payload lease
     */
    private void dispatchNormalWrite(
            long epoch, TransportWriter writer, OutboundSubmission submission, ReplayWindow.FrameLease lease) {
        CompletionStage<WriteOutcome> sendStage;
        try {
            sendStage = writer.send(format, lease.payload().asReadOnlyBuffer());
        } catch (RuntimeException ex) {
            lease.release();
            onNonReplaySendFinished(epoch, WriteOutcome.CLOSED, ex, submission);
            return;
        }
        if (sendStage == null) {
            lease.release();
            onNonReplaySendFinished(
                    epoch,
                    WriteOutcome.CLOSED,
                    new IllegalStateException("Transport writer returned null stage"),
                    submission);
            return;
        }
        sendStage.whenComplete((outcome, error) -> {
            lease.release();
            onNonReplaySendFinished(epoch, outcome, error, submission);
        });
    }

    /**
     * Handles completion of an attached non-replay write (Ping or ordinary frame), fencing stale epochs cleanly.
     *
     * @param epoch epoch that initiated the write
     * @param outcome write outcome
     * @param error send failure, if any
     * @param submission associated outbound submission, or null for Ping
     */
    private void onNonReplaySendFinished(
            long epoch, WriteOutcome outcome, Throwable error, OutboundSubmission submission) {
        boolean current;
        synchronized (lock) {
            current = !closed && !detached && activeReplay == null && epoch == currentEpoch;
            if (current) {
                writerBusy = false;
            }
        }
        if (!current) {
            return;
        }
        if (error == null && outcome == WriteOutcome.FLUSHED) {
            if (submission != null) {
                ReplayWindow.RetainedEntry entry = submission.entry;
                if (entry != null) {
                    entry.markFlushed();
                } else {
                    submission.stage.complete(null);
                }
            }
            drainWriterLane();
        } else if (submission != null && submission.entry == null) {
            submission.stage.completeExceptionally(
                    new ReplayException(HubFailure.Code.DISCONNECTED, "Outbound write failed", error));
        }
    }

    /**
     * Arms a {@link ReplayWindow.CreditWaiter} and 5-second deadline timer for the head queued write if it is waiting
     * for outbound byte or entry credit.
     */
    private void armHeadCreditWaiterIfNeeded() {
        OutboundSubmission head;
        ReplayWindow.CreditWaiter waiter;
        TimerHandle timerHandle;
        synchronized (lock) {
            if (closed || activeReplay != null || pendingWrites.isEmpty()) {
                return;
            }
            head = pendingWrites.peekFirst();
            if (head == null || head.creditWaiter != null || !head.trackable || head.isNumbered()) {
                return;
            }
            waiter = window.awaitOutboundCredit();
            head.creditWaiter = waiter;
            if (waiter.isDone()) {
                timerHandle = null;
            } else {
                timerHandle = new TimerHandle(waiter.deadlineNanos());
                activeTimerCount++;
                creditWaitTimer = timerHandle;
            }
        }

        if (timerHandle != null) {
            final TimerHandle armed = timerHandle;
            scheduleTimer(armed, () -> onCreditWaitTimeout(armed));
            waiter.stage().whenComplete((ignored, err) -> {
                List<TimerRegistration> toCancel = new ArrayList<>(1);
                synchronized (lock) {
                    if (creditWaitTimer == armed) {
                        cancelTimerLocked(armed, toCancel);
                        creditWaitTimer = null;
                    }
                }
                cancelRegistrations(toCancel);
                if (err == null) {
                    drainWriterLane();
                }
            });
        } else {
            drainWriterLane();
        }
    }

    /**
     * Handles expiry of the 5-second writer acquisition deadline for {@code run}.
     *
     * @param run timed-out replay run
     */
    private void onWriterAcquisitionTimeout(ReplayRun run) {
        boolean shouldTerminate;
        synchronized (lock) {
            shouldTerminate = !run.done && !closed && activeReplay == run && run.writer == null;
        }
        if (shouldTerminate) {
            terminate(HubFailure.Code.TIMEOUT, "Replay writer acquisition timed out after 5 seconds");
        }
    }

    /**
     * Handles expiry of the 5-second Sequence or replay frame flush deadline for {@code run}.
     *
     * @param run timed-out replay run
     * @param expectedStep frame index whose timer fired
     * @param timerHandle timer handle that expired
     */
    private void onReplayStepTimeout(ReplayRun run, int expectedStep, TimerHandle timerHandle) {
        boolean shouldTerminate;
        synchronized (lock) {
            shouldTerminate = !run.done
                    && !closed
                    && activeReplay == run
                    && run.nextIndex == expectedStep
                    && run.stepTimer == timerHandle;
        }
        if (shouldTerminate) {
            terminate(HubFailure.Code.TIMEOUT, "Replay frame flush timed out after 5 seconds");
        }
    }

    /**
     * Handles expiry of the 5-second peer {@code Sequence} arrival deadline after replacement attachment.
     *
     * @param epoch replacement epoch awaiting peer Sequence
     */
    private void onPeerSequenceTimeout(long epoch) {
        boolean shouldTerminate;
        synchronized (lock) {
            shouldTerminate = !closed && !detached && epoch == currentEpoch && window.isExpectingSequence();
        }
        if (shouldTerminate) {
            terminate(HubFailure.Code.TIMEOUT, "Peer Sequence message did not arrive within 5 seconds");
        }
    }

    /**
     * Handles expiry of the 5-second outbound {@code Ack} flush deadline.
     *
     * @param epoch epoch flushing the Ack
     * @param timerHandle timer handle that expired
     * @param ackStage stage tracking the Ack flush
     */
    private void onAckFlushTimeout(long epoch, TimerHandle timerHandle, CompletableFuture<Void> ackStage) {
        boolean shouldTerminate;
        synchronized (lock) {
            shouldTerminate = !closed && !detached && epoch == currentEpoch && ackFlushTimer == timerHandle;
        }
        if (shouldTerminate) {
            ackStage.completeExceptionally(
                    new ReplayException(HubFailure.Code.TIMEOUT, "Outbound Ack flush timed out after 5 seconds"));
            terminate(HubFailure.Code.TIMEOUT, "Outbound Ack flush timed out after 5 seconds");
        }
    }

    /**
     * Handles expiry of the 5-second outbound head credit waiter deadline.
     *
     * @param timerHandle timer handle that expired
     */
    private void onCreditWaitTimeout(TimerHandle timerHandle) {
        boolean shouldTerminate;
        synchronized (lock) {
            shouldTerminate = !closed && creditWaitTimer == timerHandle;
        }
        if (shouldTerminate && window.checkHeadWaiterTimeout()) {
            terminate(HubFailure.Code.TIMEOUT, "Outbound credit wait timed out after 5 seconds");
        }
    }

    /**
     * Terminates the replay pump, closes the window, fails pending replay and queued writes, cancels all timers,
     * and invokes {@code onTerminalFailure} at most once outside the lock.
     *
     * @param code terminal failure code
     * @param reason safe single-line diagnostic summary
     */
    private void terminate(HubFailure.Code code, String reason) {
        shutdownInternal(code, reason, true);
    }

    /**
     * Executes idempotent teardown of all pump resources, cancelling all timers and settling all pending futures
     * outside {@code lock}.
     *
     * @param code terminal failure code
     * @param reason safe diagnostic reason
     * @param notifyCallback {@code true} to invoke {@code onTerminalFailure} if this call won terminal shutdown
     */
    private void shutdownInternal(HubFailure.Code code, String reason, boolean notifyCallback) {
        List<TimerRegistration> toCancel = new ArrayList<>();
        ReplayRun terminatedRun;
        CompletableFuture<Void> failedAckStage;
        List<OutboundSubmission> failedWrites;
        boolean invokeCallback = false;

        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            activeWriter = null;
            writerBusy = false;
            ackFlushInFlight = false;
            terminatedRun = activeReplay;
            if (terminatedRun != null) {
                terminatedRun.done = true;
                cancelTimerLocked(terminatedRun.stepTimer, toCancel);
                terminatedRun.stepTimer = null;
                activeReplay = null;
            }
            cancelTimerLocked(peerSequenceTimer, toCancel);
            peerSequenceTimer = null;
            cancelTimerLocked(ackFlushTimer, toCancel);
            ackFlushTimer = null;
            cancelTimerLocked(creditWaitTimer, toCancel);
            creditWaitTimer = null;

            failedAckStage = activeAckStage;
            activeAckStage = null;
            failedWrites = new ArrayList<>(pendingWrites);
            pendingWrites.clear();

            if (notifyCallback && !terminalNotified) {
                terminalNotified = true;
                invokeCallback = true;
            }
        }

        cancelRegistrations(toCancel);
        window.close(code);

        ReplayException cause = new ReplayException(code, reason);
        if (terminatedRun != null) {
            terminatedRun.resumeStage.completeExceptionally(cause);
        }
        if (failedAckStage != null) {
            failedAckStage.completeExceptionally(cause);
        }
        for (OutboundSubmission write : failedWrites) {
            write.stage.completeExceptionally(cause);
        }
        if (invokeCallback) {
            onTerminalFailure.accept(code);
        }
    }

    /**
     * Checks the elapsed time before a competing event can cancel its alarm. The caller holds
     * {@code lock} and passes the handle still associated with the current operation.
     *
     * @param handle current deadline, or {@code null} when no progress wait is outstanding
     * @return whether the monotonic clock has reached or passed the deadline
     */
    private boolean deadlineReachedLocked(TimerHandle handle) {
        return handle != null && nanoClock.getAsLong() - handle.deadlineNanos >= 0L;
    }

    /**
     * Allocates a new 5-second {@link TimerHandle} and increments {@code activeTimerCount} while holding {@code lock}.
     *
     * @return new active timer handle
     */
    private TimerHandle createTimerLocked() {
        long deadline = nanoClock.getAsLong() + ReplayWindow.PROGRESS_TIMEOUT_NANOS;
        activeTimerCount++;
        return new TimerHandle(deadline);
    }

    /**
     * Schedules {@code handle} on {@code scheduler} outside {@code lock} with elapsed-time re-verification so spurious
     * premature wakeups reschedule for the remaining monotonic delay rather than timing out early.
     *
     * @param handle active timer handle
     * @param onExpired callback executed once the monotonic deadline is actually reached
     * @return whether this deadline remains armed, permitting the associated write to start
     */
    private boolean scheduleTimer(TimerHandle handle, Runnable onExpired) {
        synchronized (lock) {
            if (!handle.active || closed) {
                return false;
            }
        }
        long remaining = handle.deadlineNanos - nanoClock.getAsLong();
        long delay = Math.max(1L, remaining);
        TimerRegistration registration;
        try {
            registration = scheduler.schedule(delay, () -> onTimerFired(handle, onExpired));
        } catch (RuntimeException ex) {
            synchronized (lock) {
                if (!handle.active || closed) {
                    return false;
                }
                handle.active = false;
                handle.registration = null;
                activeTimerCount--;
            }
            terminate(HubFailure.Code.OVERLOADED, "Replay timer scheduling rejected");
            return false;
        }
        boolean cancelImmediately = false;
        synchronized (lock) {
            if (!handle.active || closed) {
                cancelImmediately = true;
            } else {
                handle.registration = registration;
            }
        }
        if (cancelImmediately && registration != null) {
            registration.cancel();
        }
        return !cancelImmediately;
    }

    /**
     * Handles scheduler delivery for {@code handle}, verifying elapsed monotonic time against {@code nanoClock}.
     *
     * @param handle fired timer handle
     * @param onExpired expiration handler
     */
    private void onTimerFired(TimerHandle handle, Runnable onExpired) {
        boolean reschedule = false;
        boolean expired = false;
        synchronized (lock) {
            if (!handle.active || closed) {
                return;
            }
            long remaining = handle.deadlineNanos - nanoClock.getAsLong();
            if (remaining > 0L) {
                handle.registration = null;
                reschedule = true;
            } else {
                handle.active = false;
                handle.registration = null;
                activeTimerCount--;
                expired = true;
            }
        }
        if (reschedule) {
            scheduleTimer(handle, onExpired);
        } else if (expired) {
            onExpired.run();
        }
    }

    /**
     * Marks {@code handle} inactive, decrements {@code activeTimerCount}, and collects its {@link TimerRegistration}
     * for cancellation outside {@code lock}.
     *
     * @param handle timer handle to cancel, possibly null
     * @param collector list receiving any underlying {@link TimerRegistration} to cancel outside {@code lock}
     */
    private void cancelTimerLocked(TimerHandle handle, List<TimerRegistration> collector) {
        if (handle == null || !handle.active) {
            return;
        }
        handle.active = false;
        activeTimerCount--;
        if (handle.registration != null) {
            collector.add(handle.registration);
            handle.registration = null;
        }
    }

    /**
     * Cancels all collected timer registrations outside {@code lock}.
     *
     * @param registrations registrations to cancel
     */
    private static void cancelRegistrations(List<TimerRegistration> registrations) {
        for (TimerRegistration registration : registrations) {
            registration.cancel();
        }
    }

    /**
     * Unwraps nested {@link java.util.concurrent.CompletionException} wrappers to inspect the root cause.
     *
     * @param error throwable from a completion stage
     * @return root cause throwable
     */
    private static Throwable unwrapCompletion(Throwable error) {
        Throwable current = error;
        while (current instanceof java.util.concurrent.CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
