package io.github.izuloom.korda.signalr.internal.transport;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cancellable timer registration that tracks exact active timer counts in {@link TransportSnapshot#scheduledTimers()}
 * without double-decrementing across concurrent firing and cancellation. Never executes rejection handlers inline;
 * callers observe {@code null} on {@link RejectedExecutionException} and handle rejection outside locks.
 */
final class EngineTimer {

    private final AtomicInteger activeCounter;
    private final AtomicBoolean settled = new AtomicBoolean(false);
    private final AtomicReference<ScheduledFuture<?>> futureRef = new AtomicReference<>();

    /**
     * Creates a timer handle tied to the engine's active timer counter.
     *
     * @param activeCounter shared active timer counter
     */
    private EngineTimer(AtomicInteger activeCounter) {
        this.activeCounter = activeCounter;
    }

    /**
     * Schedules a one-shot task on {@code scheduler} after {@code delayNanos} nanoseconds and accounts for it in
     * {@code activeCounter}. Returns {@code null} without invoking callbacks if the scheduler rejects submission.
     *
     * @param scheduler borrowed scheduled executor
     * @param activeCounter engine timer counter
     * @param delayNanos non-negative delay in nanoseconds
     * @param action task to execute when the timer fires
     * @return cancellable timer handle, or {@code null} if submission was rejected
     */
    static EngineTimer tryScheduleNanos(
            ScheduledExecutorService scheduler,
            AtomicInteger activeCounter,
            long delayNanos,
            Runnable action) {
        EngineTimer timer = new EngineTimer(activeCounter);
        activeCounter.incrementAndGet();
        long safeDelay = Math.max(0L, delayNanos);
        try {
            ScheduledFuture<?> future = scheduler.schedule(
                    () -> {
                        if (!timer.claimSettlement()) {
                            return;
                        }
                        try {
                            action.run();
                        } catch (Throwable t) {
                            TransportConstants.rethrowIfFatal(t);
                        }
                    },
                    safeDelay,
                    TimeUnit.NANOSECONDS);
            timer.futureRef.set(future);
            if (timer.settled.get()) {
                future.cancel(false);
            }
            return timer;
        } catch (RejectedExecutionException rejected) {
            timer.claimSettlement();
            return null;
        }
    }

    /**
     * Schedules a one-shot task on {@code scheduler} after {@code delayMillis} milliseconds and accounts for it in
     * {@code activeCounter}. Returns {@code null} without invoking callbacks if the scheduler rejects submission.
     *
     * @param scheduler borrowed scheduled executor
     * @param activeCounter engine timer counter
     * @param delayMillis non-negative delay in milliseconds
     * @param action task to execute when the timer fires
     * @return cancellable timer handle, or {@code null} if submission was rejected
     */
    static EngineTimer tryScheduleMillis(
            ScheduledExecutorService scheduler,
            AtomicInteger activeCounter,
            long delayMillis,
            Runnable action) {
        EngineTimer timer = new EngineTimer(activeCounter);
        activeCounter.incrementAndGet();
        long safeDelay = Math.max(0L, delayMillis);
        try {
            ScheduledFuture<?> future = scheduler.schedule(
                    () -> {
                        if (!timer.claimSettlement()) {
                            return;
                        }
                        try {
                            action.run();
                        } catch (Throwable t) {
                            TransportConstants.rethrowIfFatal(t);
                        }
                    },
                    safeDelay,
                    TimeUnit.MILLISECONDS);
            timer.futureRef.set(future);
            if (timer.settled.get()) {
                future.cancel(false);
            }
            return timer;
        } catch (RejectedExecutionException rejected) {
            timer.claimSettlement();
            return null;
        }
    }

    /**
     * Idempotently cancels this timer and releases its active counter slot exactly once.
     */
    void cancel() {
        claimSettlement();
        ScheduledFuture<?> future = futureRef.getAndSet(null);
        if (future != null) {
            future.cancel(false);
        }
    }

    /**
     * Atomically marks this timer settled and decrements the shared counter once.
     *
     * @return {@code true} if this caller won settlement
     */
    private boolean claimSettlement() {
        if (settled.compareAndSet(false, true)) {
            activeCounter.decrementAndGet();
            return true;
        }
        return false;
    }
}
