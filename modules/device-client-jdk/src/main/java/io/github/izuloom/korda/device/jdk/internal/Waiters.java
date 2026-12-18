package io.github.izuloom.korda.device.jdk.internal;

import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

/**
 * Per-connection waiter table keyed by {@code (connectionId, epoch, direction, requestId)}
 * enforcing DEV-C01 identity-checked removal, single-release capacity accounting, coalesced
 * latest-sample progress delivery, monotonic deadlines without implicit cancellation, and
 * independent explicit cancel staging.
 */
public final class Waiters {

    /**
     * Exact four-tuple waiter correlation key.
     *
     * @param connectionId owning connection ID
     * @param epoch owning lease epoch
     * @param direction wire direction ({@code "up"} or {@code "down"})
     * @param requestId originating attempt ID
     */
    public record Key(String connectionId, long epoch, String direction, String requestId) {}

    /**
     * Exact method key used to enforce per-method concurrency bounds.
     *
     * @param service capability service name
     * @param methodId capability method ID
     * @param version capability version
     */
    public record MethodKey(String service, String methodId, int version) {}

    private final int maxCalls;
    private final ScheduledExecutorService timers;
    private final Executor workers;
    private final Object quotaLock = new Object();
    private final ConcurrentHashMap<Key, PendingCall<?>> calls = new ConcurrentHashMap<>();
    private final Map<MethodKey, Integer> activeByMethod = new HashMap<>();
    private int activeTotal;

    /**
     * Creates a waiter table bounded to {@code maxCalls} active calls.
     *
     * @param maxCalls maximum simultaneous logical calls ({@code 1..64})
     * @param timers borrowed scheduler for monotonic deadline timers
     * @param workers borrowed executor for delivering subscriber callbacks off transport threads
     */
    public Waiters(int maxCalls, ScheduledExecutorService timers, Executor workers) {
        if (maxCalls < 1 || maxCalls > 64) {
            throw new IllegalArgumentException("maxCalls must be in 1..64");
        }
        this.maxCalls = maxCalls;
        this.timers = Objects.requireNonNull(timers, "timers");
        this.workers = Objects.requireNonNull(workers, "workers");
    }

    /**
     * Reserves connection and method concurrency permits and installs a new {@link PendingCall}
     * before sending its {@code Invoke} frame.
     *
     * @param <O> decoded output type
     * @param key four-tuple correlation key
     * @param method method definition supplying output codec, {@code maxParallel} and flags
     * @param traceId sanitized trace ID for error reporting
     * @param timeoutMs monotonic local wait duration in milliseconds
     * @param cancelSender function sending an explicit wire {@code Cancel} frame for a reason
     * @return installed {@link PendingCall}, or {@code null} if capacity is saturated or key exists
     */
    public <O> PendingCall<O> install(
            Key key,
            Method<?, O> method,
            String traceId,
            long timeoutMs,
            BiFunction<Key, String, CompletionStage<CancelAck>> cancelSender) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(traceId, "traceId");
        Objects.requireNonNull(cancelSender, "cancelSender");
        MethodKey mk = new MethodKey(method.service(), method.methodId(), method.version());
        int methodCap = Math.min(method.maxParallel(), maxCalls);
        synchronized (quotaLock) {
            if (activeTotal >= maxCalls) {
                return null;
            }
            int currentMethod = activeByMethod.getOrDefault(mk, 0);
            if (currentMethod >= methodCap) {
                return null;
            }
            PendingCall<O> pending = new PendingCall<>(
                    this, key, mk, method, traceId, cancelSender, workers);
            if (calls.putIfAbsent(key, pending) != null) {
                return null;
            }
            activeTotal++;
            activeByMethod.put(mk, currentMethod + 1);
            pending.armTimeout(timers, Math.max(1L, timeoutMs));
            return pending;
        }
    }

    /**
     * Marks the waiter as having received {@code Accepted} (meaning reservation occurred and
     * subsequent transport loss must resolve {@code UNKNOWN}).
     *
     * @param key correlation key
     */
    public void markAccepted(Key key) {
        PendingCall<?> call = calls.get(key);
        if (call != null) {
            call.markAccepted();
        }
    }

    /**
     * Delivers a validated {@code Progress} frame to the matching live waiter, dropping unknown,
     * stale or non-progress-enabled calls without affecting terminal settlement.
     *
     * @param key correlation key
     * @param progress validated progress payload
     */
    public void deliverProgress(Key key, Progress progress) {
        PendingCall<?> call = calls.get(key);
        if (call != null) {
            call.onProgress(progress);
        }
    }

    /**
     * Settles the matching waiter with a decoded {@code Result} payload.
     *
     * @param key correlation key
     * @param payloadBytes validated UTF-8 JSON result bytes
     */
    public void completeResult(Key key, byte[] payloadBytes) {
        PendingCall<?> call = calls.get(key);
        if (call != null && removeExact(key, call)) {
            call.completeWithPayload(payloadBytes);
        }
    }

    /**
     * Settles the matching waiter with a sanitized {@code Error} problem.
     *
     * @param key correlation key
     * @param problem validated wire problem
     */
    public void completeError(Key key, Problem problem) {
        PendingCall<?> call = calls.get(key);
        if (call != null && removeExact(key, call)) {
            call.completeWithException(new DeviceException(problem));
        }
    }

    /**
     * Delivers a {@code CancelAck} reply to an active call's pending cancellation stage.
     *
     * @param key correlation key
     * @param ack cancellation acknowledgment
     */
    public void completeCancelAck(Key key, CancelAck ack) {
        PendingCall<?> call = calls.get(key);
        if (call != null) {
            call.completeCancelAck(ack);
        }
    }

    /**
     * Fails all remaining waiters on transport loss or shutdown, returning {@code UNKNOWN} for
     * calls that may have been dispatched and releasing every permit and timer exactly once.
     *
     * @param code problem code (typically {@code "UNKNOWN"})
     * @param message sanitized problem message
     */
    public void failAll(String code, String message) {
        List<Map.Entry<Key, PendingCall<?>>> snapshot = new ArrayList<>(calls.entrySet());
        for (Map.Entry<Key, PendingCall<?>> entry : snapshot) {
            if (removeExact(entry.getKey(), entry.getValue())) {
                PendingCall<?> call = entry.getValue();
                call.completeWithException(new DeviceException(new Problem(code, message, false, 0L, call.traceId)));
                call.failPendingCancel(CancelState.UNKNOWN);
            }
        }
    }

    /**
     * Returns the current number of active logical calls in this table.
     *
     * @return active call count
     */
    public int activeCount() {
        synchronized (quotaLock) {
            return activeTotal;
        }
    }

    /**
     * Returns the current active call count for the given method tuple.
     *
     * @param mk method tuple key
     * @return active count for that method
     */
    public int activeForMethod(MethodKey mk) {
        synchronized (quotaLock) {
            return activeByMethod.getOrDefault(mk, 0);
        }
    }

    /** Removes {@code expected} by identity comparison and releases its permits exactly once. */
    boolean removeExact(Key key, PendingCall<?> expected) {
        synchronized (quotaLock) {
            if (!calls.remove(key, expected)) {
                return false;
            }
            activeTotal = Math.max(0, activeTotal - 1);
            int cur = activeByMethod.getOrDefault(expected.methodKey, 0);
            if (cur <= 1) {
                activeByMethod.remove(expected.methodKey);
            } else {
                activeByMethod.put(expected.methodKey, cur - 1);
            }
            return true;
        }
    }

    /**
     * Single active call handle backed by identity-checked removal, coalesced latest-only progress
     * publisher, and monotonic deadline timer.
     *
     * @param <O> decoded output type
     */
    public static final class PendingCall<O> implements CallHandle<O> {
        private final Waiters owner;
        private final Key key;
        final MethodKey methodKey;
        private final Method<?, O> method;
        final String traceId;
        private final BiFunction<Key, String, CompletionStage<CancelAck>> cancelSender;
        private final Executor workers;
        private final CompletableFuture<O> resultFuture = new CompletableFuture<>();
        private final AtomicBoolean settled = new AtomicBoolean();
        private final AtomicBoolean accepted = new AtomicBoolean();
        private final AtomicReference<ScheduledFuture<?>> timeoutTask = new AtomicReference<>();
        private final AtomicReference<CompletableFuture<CancelAck>> cancelStage = new AtomicReference<>();
        private final LatestProgressPublisher progressPublisher;

        /** Creates an installed pending call. */
        PendingCall(
                Waiters owner,
                Key key,
                MethodKey methodKey,
                Method<?, O> method,
                String traceId,
                BiFunction<Key, String, CompletionStage<CancelAck>> cancelSender,
                Executor workers) {
            this.owner = owner;
            this.key = key;
            this.methodKey = methodKey;
            this.method = method;
            this.traceId = traceId;
            this.cancelSender = cancelSender;
            this.workers = workers;
            this.progressPublisher = new LatestProgressPublisher(workers);
        }

        /** Arms the monotonic local deadline timer without ever emitting a physical cancel. */
        void armTimeout(ScheduledExecutorService timers, long timeoutMs) {
            ScheduledFuture<?> future = timers.schedule(this::onTimeout, timeoutMs, TimeUnit.MILLISECONDS);
            if (!timeoutTask.compareAndSet(null, future) || settled.get()) {
                future.cancel(false);
            }
        }

        /** Marks this call as having been reserved by the peer. */
        void markAccepted() {
            accepted.set(true);
        }

        /** Returns whether {@code Accepted} has been observed. */
        public boolean isAccepted() {
            return accepted.get();
        }

        /** Returns the terminal result stage. */
        @Override
        public CompletionStage<O> result() {
            return resultFuture.minimalCompletionStage();
        }

        /** Returns the single-subscriber coalescing progress publisher. */
        @Override
        public Flow.Publisher<Progress> progress() {
            return progressPublisher;
        }

        /**
         * Requests explicit cancellation for this call without cancelling unrelated work.
         *
         * @param reason safe machine reason code matching {@code [A-Za-z0-9_-]{1,128}}
         * @return stage resolving to {@link CancelAck}
         */
        @Override
        public CompletionStage<CancelAck> cancel(String reason) {
            EnvelopeCodec.requirePlainId(reason, "reason");
            if (!method.cancellable()) {
                return CompletableFuture.<CancelAck>failedFuture(new DeviceException(
                        new Problem("UNSUPPORTED", "Method is not cancellable", false, 0L, traceId)))
                        .minimalCompletionStage();
            }
            if (settled.get()) {
                return CompletableFuture.completedFuture(new CancelAck(key.requestId(), CancelState.FINISHED))
                        .minimalCompletionStage();
            }
            CompletableFuture<CancelAck> existing = cancelStage.get();
            if (existing != null) {
                return existing.minimalCompletionStage();
            }
            CompletableFuture<CancelAck> created = new CompletableFuture<>();
            if (!cancelStage.compareAndSet(null, created)) {
                return cancelStage.get().minimalCompletionStage();
            }
            if (settled.get()) {
                created.complete(new CancelAck(key.requestId(), CancelState.FINISHED));
                return created.minimalCompletionStage();
            }
            CompletionStage<CancelAck> sent = cancelSender.apply(key, reason);
            sent.whenComplete((ack, err) -> {
                if (err != null) {
                    created.complete(new CancelAck(key.requestId(), CancelState.UNKNOWN));
                } else if (ack != null) {
                    created.complete(ack);
                }
            });
            return created.minimalCompletionStage();
        }

        /** Decodes payload via registered output codec and settles the waiter once. */
        void completeWithPayload(byte[] payloadBytes) {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            cancelTimer();
            O decoded;
            try {
                decoded = method.outputCodec().decode(payloadBytes.clone());
                if (decoded == null) {
                    throw new IllegalArgumentException("Output codec returned null");
                }
            } catch (Throwable ex) {
                progressPublisher.complete();
                resultFuture.completeExceptionally(new DeviceException(
                        new Problem("INTERNAL", "Output codec decode failed", false, 0L, traceId)));
                failPendingCancel(CancelState.FINISHED);
                return;
            }
            progressPublisher.complete();
            resultFuture.complete(decoded);
            failPendingCancel(CancelState.FINISHED);
        }

        /** Fails the waiter once with a sanitized {@link DeviceException}. */
        public void completeWithException(DeviceException ex) {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            cancelTimer();
            progressPublisher.complete();
            resultFuture.completeExceptionally(ex);
        }

        /** Fails the waiter before transport send if queueing failed, releasing permits once. */
        public void abortBeforeSend(DeviceException ex) {
            if (owner.removeExact(key, this)) {
                completeWithException(ex);
            }
        }

        /** Offers a validated progress sample to the single coalesced slot. */
        void onProgress(Progress progress) {
            if (settled.get() || !method.progress()) {
                return;
            }
            progressPublisher.offer(progress);
        }

        /** Completes any pending cancellation stage with the peer's {@link CancelAck}. */
        void completeCancelAck(CancelAck ack) {
            CompletableFuture<CancelAck> stage = cancelStage.get();
            if (stage != null) {
                stage.complete(ack);
            }
        }

        /** Completes any unresolved cancellation stage on terminal settlement or disconnect. */
        void failPendingCancel(CancelState fallback) {
            CompletableFuture<CancelAck> stage = cancelStage.get();
            if (stage != null && !stage.isDone()) {
                stage.complete(new CancelAck(key.requestId(), fallback));
            }
        }

        /** Handles monotonic deadline expiry without emitting a physical cancellation. */
        private void onTimeout() {
            if (owner.removeExact(key, this)) {
                completeWithException(new DeviceException(
                        new Problem("DEADLINE_EXCEEDED", "Call deadline expired", false, 0L, traceId)));
            }
        }

        /** Cancels the deadline timer if armed. */
        private void cancelTimer() {
            ScheduledFuture<?> f = timeoutTask.getAndSet(null);
            if (f != null) {
                f.cancel(false);
            }
        }
    }

    /**
     * Single-subscriber {@link Flow.Publisher} retaining only the single newest strictly
     * increasing {@link Progress} sample under backpressure.
     */
    private static final class LatestProgressPublisher implements Flow.Publisher<Progress> {
        private final Object lock = new Object();
        private final Executor workers;
        private final AtomicBoolean subscribed = new AtomicBoolean();
        private Flow.Subscriber<? super Progress> subscriber;
        private long demand;
        private long highestSeq;
        private Progress pending;
        private boolean completed;
        private boolean cancelled;
        private boolean draining;

        /** Creates a coalescing progress publisher dispatching callbacks on {@code workers}. */
        LatestProgressPublisher(Executor workers) {
            this.workers = workers;
        }

        /** Admits one subscriber, failing any second subscription with {@link IllegalStateException}. */
        @Override
        public void subscribe(Flow.Subscriber<? super Progress> sub) {
            Objects.requireNonNull(sub, "subscriber");
            if (!subscribed.compareAndSet(false, true)) {
                sub.onSubscribe(new Flow.Subscription() {
                    /** Ignores demand on rejected duplicate subscription. */
                    @Override
                    public void request(long n) {}

                    /** Ignores cancellation on rejected duplicate subscription. */
                    @Override
                    public void cancel() {}
                });
                sub.onError(new IllegalStateException("Progress publisher admits only one subscriber"));
                return;
            }
            Flow.Subscription subscription = new Flow.Subscription() {
                /** Adds positive demand or signals {@link IllegalArgumentException} on nonpositive demand. */
                @Override
                public void request(long n) {
                    if (n <= 0L) {
                        synchronized (lock) {
                            if (cancelled) {
                                return;
                            }
                            cancelled = true;
                            pending = null;
                        }
                        sub.onError(new IllegalArgumentException("Demand must be positive"));
                        return;
                    }
                    synchronized (lock) {
                        if (cancelled) {
                            return;
                        }
                        long updated = demand + n;
                        demand = updated < 0L ? Long.MAX_VALUE : updated;
                    }
                    scheduleDrain();
                }

                /** Cancels observation without cancelling the underlying device invocation. */
                @Override
                public void cancel() {
                    synchronized (lock) {
                        cancelled = true;
                        pending = null;
                    }
                }
            };
            synchronized (lock) {
                this.subscriber = sub;
            }
            sub.onSubscribe(subscription);
            scheduleDrain();
        }

        /** Offers a progress sample, retaining only strictly newer sequence numbers. */
        void offer(Progress sample) {
            synchronized (lock) {
                if (completed || cancelled || sample.seq() <= highestSeq) {
                    return;
                }
                highestSeq = sample.seq();
                pending = sample;
            }
            scheduleDrain();
        }

        /** Marks the progress stream complete once the call reaches a terminal outcome. */
        void complete() {
            synchronized (lock) {
                if (completed) {
                    return;
                }
                completed = true;
            }
            scheduleDrain();
        }

        /** Schedules at most one worker drain loop at a time. */
        private void scheduleDrain() {
            synchronized (lock) {
                if (draining || subscriber == null || cancelled) {
                    return;
                }
                if (pending == null && !completed) {
                    return;
                }
                if (pending != null && demand <= 0L && !completed) {
                    return;
                }
                draining = true;
            }
            workers.execute(this::drainLoop);
        }

        /** Delivers coalesced progress and completion signals sequentially on the worker pool. */
        private void drainLoop() {
            while (true) {
                Progress item = null;
                boolean finish = false;
                Flow.Subscriber<? super Progress> sub;
                synchronized (lock) {
                    sub = subscriber;
                    if (cancelled || sub == null) {
                        draining = false;
                        return;
                    }
                    if (pending != null && demand > 0L) {
                        item = pending;
                        pending = null;
                        if (demand != Long.MAX_VALUE) {
                            demand--;
                        }
                    } else if (completed && (pending == null || demand == 0L)) {
                        // Never block terminal completion on absent subscriber demand.
                        pending = null;
                        finish = true;
                        cancelled = true;
                        draining = false;
                    } else {
                        draining = false;
                        return;
                    }
                }
                if (item != null) {
                    try {
                        sub.onNext(item);
                    } catch (Throwable ex) {
                        synchronized (lock) {
                            cancelled = true;
                            pending = null;
                            draining = false;
                        }
                        return;
                    }
                }
                if (finish) {
                    try {
                        sub.onComplete();
                    } catch (Throwable ignored) {
                        // Isolate subscriber errors on completion.
                    }
                    return;
                }
            }
        }
    }
}
