package io.github.izuloom.korda.mcp.client.internal;

import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolResult;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Single-attempt {@link ToolCall} state machine enforcing an atomic {@code QUEUED -> HANDED_OFF ->
 * TERMINAL} lifecycle, single-subscriber coalescing {@link Flow.Publisher} progress delivery,
 * idempotent cancellation, and guaranteed one-time permit release.
 */
public final class SingleCall implements ToolCall {
    /** Atomic execution phase controlling pre-write vs post-write cancellation semantics. */
    public enum Phase {
        /** Admitted locally before transport handoff; cancellation resolves CANCELLED with zero writes. */
        QUEUED,
        /** Handed off to transport writer; disconnect or ambiguity resolves UNKNOWN. */
        HANDED_OFF,
        /** Terminal outcome recorded and resources released. */
        TERMINAL
    }

    /** Optional transport-level cancellation action invoked after handoff. */
    @FunctionalInterface
    public interface TransportCanceller {
        /**
         * Requests transport-level cancellation for an already handed-off invocation.
         *
         * @return completion stage yielding the resulting {@link CancelStatus}
         */
        CompletionStage<CancelStatus> requestCancel();
    }

    private final Executor executor;
    private final Runnable onFinish;
    private final CompletableFuture<ToolResult> resultFuture = new CompletableFuture<>();
    private final CompletionStage<ToolResult> readOnlyResult = resultFuture.minimalCompletionStage();
    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.QUEUED);
    private final AtomicReference<TransportCanceller> canceller = new AtomicReference<>();
    private final AtomicReference<CompletableFuture<CancelStatus>> cancelFuture = new AtomicReference<>();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicLong invalidProgressCount = new AtomicLong();
    private final ProgressBroker progressBroker;

    /**
     * Creates a new active {@link SingleCall} bound to {@code executor} and an idempotent
     * {@code onFinish} permit-release hook.
     *
     * @param executor host executor used to deliver subscriber signals without blocking SDK threads
     * @param onFinish callback executed exactly once upon terminal transition
     */
    public SingleCall(Executor executor, Runnable onFinish) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.onFinish = Objects.requireNonNull(onFinish, "onFinish");
        this.progressBroker = new ProgressBroker(executor);
    }

    /**
     * Creates an immediately refused {@link SingleCall} that performs zero I/O and releases no
     * transport resources.
     *
     * @param executor host executor
     * @return terminal {@link SingleCall} with {@link Outcome#REFUSED}
     */
    public static SingleCall refused(Executor executor) {
        SingleCall call = new SingleCall(executor, () -> {});
        call.finish(new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty()));
        return call;
    }

    /** Returns the shared read-only completion stage for this call's outcome. */
    @Override
    public CompletionStage<ToolResult> result() {
        return readOnlyResult;
    }

    /** Returns the single-subscriber coalescing progress publisher for this call. */
    @Override
    public Flow.Publisher<Progress> progress() {
        return progressBroker;
    }

    /**
     * Idempotently requests cancellation at most once.
     *
     * <p>If this call is still {@link Phase#QUEUED}, it transitions immediately to
     * {@link Phase#TERMINAL} with {@link Outcome#CANCELLED} and zero writes. If already terminal,
     * returns {@link CancelStatus#ALREADY_TERMINAL}. If handed off, invokes the registered
     * transport canceller at most once and shares that stage until terminal.
     */
    @Override
    public CompletionStage<CancelStatus> cancel() {
        if (phase.get() == Phase.TERMINAL) {
            return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL).minimalCompletionStage();
        }
        CompletableFuture<CancelStatus> existing = cancelFuture.get();
        if (existing != null) {
            return existing.minimalCompletionStage();
        }
        CompletableFuture<CancelStatus> created = new CompletableFuture<>();
        if (!cancelFuture.compareAndSet(null, created)) {
            return cancelFuture.get().minimalCompletionStage();
        }

        if (phase.compareAndSet(Phase.QUEUED, Phase.TERMINAL)) {
            finishInternal(new ToolResult(Outcome.CANCELLED, List.of(), Optional.empty(), Optional.empty()));
            created.complete(CancelStatus.REQUESTED);
            return created.minimalCompletionStage();
        }
        if (phase.get() == Phase.TERMINAL) {
            created.complete(CancelStatus.ALREADY_TERMINAL);
            return created.minimalCompletionStage();
        }
        TransportCanceller tc = canceller.get();
        if (tc == null) {
            created.complete(CancelStatus.UNSUPPORTED);
            return created.minimalCompletionStage();
        }
        try {
            CompletionStage<CancelStatus> stage = tc.requestCancel();
            if (stage == null) {
                created.complete(CancelStatus.UNSUPPORTED);
            } else {
                stage.whenCompleteAsync((status, err) -> {
                    if (err != null || status == null) {
                        created.complete(CancelStatus.UNKNOWN);
                    } else {
                        created.complete(status);
                    }
                }, executor);
            }
        } catch (Throwable t) {
            created.complete(CancelStatus.UNKNOWN);
        }
        return created.minimalCompletionStage();
    }

    /**
     * Attempts to transition atomically from {@link Phase#QUEUED} to {@link Phase#HANDED_OFF}
     * immediately before writing to the transport.
     *
     * @param transportCanceller optional post-handoff canceller
     * @return {@code true} only if this caller won handoff ownership
     */
    public boolean markHandedOff(TransportCanceller transportCanceller) {
        canceller.set(transportCanceller);
        return phase.compareAndSet(Phase.QUEUED, Phase.HANDED_OFF);
    }

    /**
     * Installs or updates the post-handoff transport canceller once the wire request ID is known.
     *
     * @param transportCanceller transport canceller callback
     */
    public void setCanceller(TransportCanceller transportCanceller) {
        canceller.set(transportCanceller);
    }

    /**
     * Returns whether this call has already passed the transport write handoff boundary.
     *
     * @return {@code true} if {@link Phase#HANDED_OFF}
     */
    public boolean isHandedOff() {
        return phase.get() == Phase.HANDED_OFF;
    }

    /**
     * Returns whether this call has reached its terminal phase.
     *
     * @return {@code true} if {@link Phase#TERMINAL}
     */
    public boolean isTerminal() {
        return phase.get() == Phase.TERMINAL;
    }

    /**
     * Records a raw progress observation from the transport layer, validating finite nonnegative
     * strictly increasing progress, positive total bound, and message byte length. Invalid or
     * out-of-order samples are ignored and counted without disturbing active observation.
     *
     * @param value candidate progress value
     * @param total optional positive total upper bound
     * @param message optional sanitized message (at most 256 UTF-8 bytes)
     */
    public void offerProgress(double value, Optional<Double> total, Optional<String> message) {
        if (phase.get() == Phase.TERMINAL) {
            return;
        }
        if (!Double.isFinite(value) || value < 0.0d) {
            invalidProgressCount.incrementAndGet();
            return;
        }
        if (total.isPresent()) {
            double t = total.get();
            if (!Double.isFinite(t) || t <= 0.0d || value > t) {
                invalidProgressCount.incrementAndGet();
                return;
            }
        }
        if (message.isPresent()) {
            String msg = message.get();
            if (ClientChecks.hasUnpairedSurrogate(msg)
                    || ClientChecks.utf8ByteLength(msg) > ClientChecks.MAX_PROGRESS_MESSAGE_BYTES
                    || hasControlChar(msg)) {
                invalidProgressCount.incrementAndGet();
                return;
            }
        }
        if (!progressBroker.offer(value, total, message)) {
            invalidProgressCount.incrementAndGet();
        }
    }

    /**
     * Returns the count of malformed or non-increasing progress samples discarded by this call.
     *
     * @return ignored progress counter
     */
    public long invalidProgressCount() {
        return invalidProgressCount.get();
    }

    /**
     * Transitions this call to {@link Phase#TERMINAL} with {@code result} if still open, releasing
     * permits and terminating progress observation independently of demand.
     *
     * @param result non-null terminal tool result
     * @return {@code true} if this call won the terminal transition
     */
    public boolean finish(ToolResult result) {
        Objects.requireNonNull(result, "result");
        while (true) {
            Phase current = phase.get();
            if (current == Phase.TERMINAL) {
                return false;
            }
            if (phase.compareAndSet(current, Phase.TERMINAL)) {
                finishInternal(result);
                return true;
            }
        }
    }

    /**
     * Finishes this call according to the write boundary: {@link Outcome#REFUSED} if not yet
     * handed off, or {@link Outcome#UNKNOWN} if handed off and the response was lost or ambiguous.
     *
     * @return {@code true} if this call won the terminal transition
     */
    public boolean finishByWriteBoundary() {
        while (true) {
            Phase current = phase.get();
            if (current == Phase.TERMINAL) {
                return false;
            }
            if (phase.compareAndSet(current, Phase.TERMINAL)) {
                Outcome outcome = current == Phase.HANDED_OFF ? Outcome.UNKNOWN : Outcome.REFUSED;
                finishInternal(new ToolResult(outcome, List.of(), Optional.empty(), Optional.empty()));
                return true;
            }
        }
    }

    /** Completes progress, releases permits once, and resolves the shared result stage. */
    private void finishInternal(ToolResult result) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        progressBroker.complete();
        try {
            onFinish.run();
        } finally {
            resultFuture.complete(result);
        }
    }

    /** Checks for ASCII C0/DEL control characters in progress messages. */
    private static boolean hasControlChar(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    /**
     * Single-subscriber, demand-enforcing, latest-value-coalescing {@link Flow.Publisher} for
     * {@link Progress} samples that completes independently of demand upon terminal call finish.
     */
    private static final class ProgressBroker implements Flow.Publisher<Progress> {
        private final Executor executor;
        private final Object lock = new Object();
        private final AtomicBoolean subscribed = new AtomicBoolean();
        private Flow.Subscriber<? super Progress> subscriber;
        private long demand;
        private boolean cancelled;
        private boolean completed;
        private boolean terminalSignalled;
        private boolean draining;
        private long nextSequence = 1L;
        private double lastAcceptedValue = -1.0d;
        private Progress pendingLatest;
        private Throwable pendingError;

        /** Creates a progress broker dispatching subscriber callbacks on {@code executor}. */
        private ProgressBroker(Executor executor) {
            this.executor = executor;
        }

        /** Accepts at most one subscriber, signalling an error to any second subscriber. */
        @Override
        public void subscribe(Flow.Subscriber<? super Progress> s) {
            Objects.requireNonNull(s, "subscriber");
            if (!subscribed.compareAndSet(false, true)) {
                s.onSubscribe(NoopSubscription.INSTANCE);
                s.onError(new IllegalStateException("Progress publisher permits at most one subscriber"));
                return;
            }
            synchronized (lock) {
                this.subscriber = s;
            }
            s.onSubscribe(new BrokerSubscription(this));
            scheduleDrain();
        }

        /** Coalesces a valid strictly increasing progress observation into the single pending slot. */
        private boolean offer(double value, Optional<Double> total, Optional<String> message) {
            synchronized (lock) {
                if (completed || value <= lastAcceptedValue) {
                    return false;
                }
                lastAcceptedValue = value;
                long seq = nextSequence++;
                pendingLatest = new Progress(seq, value, total, message);
            }
            scheduleDrain();
            return true;
        }

        /** Marks the stream complete, discarding any undemanded sample and signalling terminal. */
        private void complete() {
            synchronized (lock) {
                if (completed) {
                    return;
                }
                completed = true;
                if (demand == 0L) {
                    pendingLatest = null;
                }
            }
            scheduleDrain();
        }

        /** Adds positive demand or queues an {@link IllegalArgumentException} error signal. */
        private void request(long n) {
            synchronized (lock) {
                if (cancelled || terminalSignalled) {
                    return;
                }
                if (n <= 0L) {
                    pendingError = new IllegalArgumentException("Flow demand must be strictly positive");
                    pendingLatest = null;
                } else {
                    long updated = demand + n;
                    demand = updated < 0L ? Long.MAX_VALUE : updated;
                }
            }
            scheduleDrain();
        }

        /** Cancels observation without cancelling or affecting the underlying tool call. */
        private void cancelObservation() {
            synchronized (lock) {
                cancelled = true;
                pendingLatest = null;
            }
        }

        /** Ensures a single serialized drain loop runs on the host executor. */
        private void scheduleDrain() {
            synchronized (lock) {
                if (draining || subscriber == null) {
                    return;
                }
                draining = true;
            }
            executor.execute(this::drainLoop);
        }

        /** Drains pending error, demanded latest sample, and completion in strict Flow order. */
        private void drainLoop() {
            while (true) {
                Flow.Subscriber<? super Progress> sub;
                Progress toEmit = null;
                Throwable errorToEmit = null;
                boolean completeNow = false;
                synchronized (lock) {
                    sub = subscriber;
                    if (cancelled || terminalSignalled || sub == null) {
                        draining = false;
                        return;
                    }
                    if (pendingError != null) {
                        errorToEmit = pendingError;
                        pendingError = null;
                        terminalSignalled = true;
                    } else if (pendingLatest != null && demand > 0L) {
                        toEmit = pendingLatest;
                        pendingLatest = null;
                        if (demand != Long.MAX_VALUE) {
                            demand--;
                        }
                    } else if (completed) {
                        pendingLatest = null;
                        completeNow = true;
                        terminalSignalled = true;
                    } else {
                        draining = false;
                        return;
                    }
                }
                try {
                    if (errorToEmit != null) {
                        sub.onError(errorToEmit);
                    } else if (toEmit != null) {
                        sub.onNext(toEmit);
                    } else if (completeNow) {
                        sub.onComplete();
                    }
                } catch (Throwable ignored) {
                    synchronized (lock) {
                        cancelled = true;
                        draining = false;
                    }
                    return;
                }
            }
        }
    }

    /** Active Flow subscription bound to one {@link ProgressBroker}. */
    private static final class BrokerSubscription implements Flow.Subscription {
        private final ProgressBroker broker;

        /** Binds this subscription to {@code broker}. */
        private BrokerSubscription(ProgressBroker broker) {
            this.broker = broker;
        }

        /** Requests {@code n} progress samples. */
        @Override
        public void request(long n) {
            broker.request(n);
        }

        /** Cancels progress observation only. */
        @Override
        public void cancel() {
            broker.cancelObservation();
        }
    }

    /** Inert subscription supplied before signalling an error to a rejected second subscriber. */
    private static final class NoopSubscription implements Flow.Subscription {
        private static final NoopSubscription INSTANCE = new NoopSubscription();

        /** Creates the singleton inert subscription. */
        private NoopSubscription() {}

        /** Ignores demand on an already-rejected subscription. */
        @Override
        public void request(long n) {}

        /** Ignores cancel on an already-rejected subscription. */
        @Override
        public void cancel() {}
    }
}
