package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.AdmissionPolicy;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.Cursor;
import io.github.izuloom.korda.execution.EventPage;
import io.github.izuloom.korda.execution.ExecutionEvent;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionJournal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Single-subscriber {@link Flow.Publisher} streaming authorized {@link ExecutionEvent} pages with
 * saturating positive demand, per-page reauthorization, attach-floor preservation, 64-event page
 * ceiling, serial callback execution, and 100 ms live-tail wakeups (XA-F / XA-G / XA-N).
 */
public final class EventSubscription implements Flow.Publisher<ExecutionEvent> {
    /** Maximum durable events fetched per subscriber page read. */
    public static final int MAX_SUBSCRIBER_PAGE = 64;

    /** Live-tail poll interval in milliseconds when waiting for new events. */
    public static final long POLL_INTERVAL_MS = 100L;

    private final ExecutionId executionId;
    private final Cursor floor;
    private final Cursor initialAfter;
    private final CallContext ctx;
    private final ExecutionJournal journal;
    private final AdmissionPolicy policy;
    private final Clock utc;
    private final Executor io;
    private final ScheduledExecutorService timers;
    private final Consumer<Runnable> registerWakeup;
    private final Consumer<Runnable> unregisterWakeup;
    private final AtomicBoolean subscribed = new AtomicBoolean();

    /**
     * Constructs a single-subscriber event publisher bound to an immutable attach floor and
     * starting cursor.
     *
     * @param executionId owning execution identifier
     * @param floor immutable lower-bound replay floor cursor
     * @param initialAfter caller-requested initial position cursor
     * @param ctx attenuated caller context
     * @param journal durable execution journal
     * @param policy host admission policy
     * @param utc UTC wall clock
     * @param io bounded worker executor
     * @param timers lightweight wakeup timer scheduler
     * @param registerWakeup registers a live wakeup hook on the coordinator
     * @param unregisterWakeup removes the live wakeup hook on completion or cancellation
     */
    public EventSubscription(
            ExecutionId executionId,
            Cursor floor,
            Cursor initialAfter,
            CallContext ctx,
            ExecutionJournal journal,
            AdmissionPolicy policy,
            Clock utc,
            Executor io,
            ScheduledExecutorService timers,
            Consumer<Runnable> registerWakeup,
            Consumer<Runnable> unregisterWakeup) {
        this.executionId = Objects.requireNonNull(executionId, "executionId");
        this.floor = Objects.requireNonNull(floor, "floor");
        this.initialAfter = Objects.requireNonNull(initialAfter, "initialAfter");
        this.ctx = Objects.requireNonNull(ctx, "ctx");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.utc = Objects.requireNonNull(utc, "utc");
        this.io = Objects.requireNonNull(io, "io");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.registerWakeup = Objects.requireNonNull(registerWakeup, "registerWakeup");
        this.unregisterWakeup = Objects.requireNonNull(unregisterWakeup, "unregisterWakeup");
    }

    /**
     * Subscribes at most one subscriber to this publisher; any subsequent subscriber receives an
     * inert subscription followed immediately by {@link IllegalStateException}.
     *
     * @param subscriber downstream event subscriber
     * @throws NullPointerException if {@code subscriber} is null
     */
    @Override
    public void subscribe(Flow.Subscriber<? super ExecutionEvent> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber");
        if (!subscribed.compareAndSet(false, true)) {
            subscriber.onSubscribe(new InertSubscription());
            subscriber.onError(new IllegalStateException("publisher permits at most one subscriber"));
            return;
        }
        ActiveSubscription active = new ActiveSubscription(subscriber);
        registerWakeup.accept(active.wakeupHook);
        active.start();
    }

    /** No-op subscription delivered to a rejected competing subscriber. */
    private static final class InertSubscription implements Flow.Subscription {
        /** Creates an inert subscription. */
        private InertSubscription() {}

        /** Ignores demand requests on a rejected subscription. */
        @Override
        public void request(long n) {}

        /** Ignores cancellation on a rejected subscription. */
        @Override
        public void cancel() {}
    }

    /** Serialized single-subscriber state machine driving paged event delivery. */
    private final class ActiveSubscription implements Flow.Subscription {
        private final Flow.Subscriber<? super ExecutionEvent> subscriber;
        private final AtomicLong demand = new AtomicLong();
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean terminated = new AtomicBoolean();
        private final AtomicBoolean running = new AtomicBoolean();
        private final AtomicBoolean pendingSignal = new AtomicBoolean();
        private final Runnable wakeupHook = this::scheduleDrain;

        private volatile Cursor currentAfter = initialAfter;
        private volatile Throwable pendingError;
        private volatile ScheduledFuture<?> pollTask;

        /** Creates an active subscription for {@code subscriber}. */
        private ActiveSubscription(Flow.Subscriber<? super ExecutionEvent> subscriber) {
            this.subscriber = subscriber;
        }

        /** Delivers {@code onSubscribe} on the worker lane before processing any demand. */
        private void start() {
            io.execute(() -> {
                if (cancelled.get()) {
                    cleanup();
                    return;
                }
                try {
                    subscriber.onSubscribe(this);
                } catch (Throwable ex) {
                    cancelled.set(true);
                    cleanup();
                    return;
                }
                scheduleDrain();
            });
        }

        /** Adds positive demand with saturating signed 64-bit arithmetic, rejecting {@code n <= 0}. */
        @Override
        public void request(long n) {
            if (cancelled.get() || terminated.get()) {
                return;
            }
            if (n <= 0L) {
                pendingError = new IllegalArgumentException("demand must be positive");
                scheduleDrain();
                return;
            }
            addDemandSaturating(n);
            scheduleDrain();
        }

        /** Detaches this subscriber cleanly without emitting any further terminal signals. */
        @Override
        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                cleanup();
            }
        }

        /** Adds {@code n > 0} to {@code demand} without signed 64-bit wraparound. */
        private void addDemandSaturating(long n) {
            while (true) {
                long cur = demand.get();
                long next = (Long.MAX_VALUE - cur <= n) ? Long.MAX_VALUE : cur + n;
                if (demand.compareAndSet(cur, next)) {
                    return;
                }
            }
        }

        /** Schedules the serial drain loop on the borrowed worker executor. */
        private void scheduleDrain() {
            pendingSignal.set(true);
            if (cancelled.get() || terminated.get()) {
                return;
            }
            if (running.compareAndSet(false, true)) {
                try {
                    io.execute(this::drainLoop);
                } catch (Throwable ex) {
                    running.set(false);
                    fail(Errors.sanitize(ex, "BUSY", ctx.traceId()));
                }
            }
        }

        /** Serialized page-read and delivery loop preserving single-thread subscriber signaling. */
        private void drainLoop() {
            try {
                while (true) {
                    pendingSignal.set(false);
                    if (cancelled.get() || terminated.get()) {
                        cleanup();
                        return;
                    }
                    Throwable err = pendingError;
                    if (err != null) {
                        fail(err);
                        return;
                    }
                    long remaining = demand.get();
                    if (remaining <= 0L) {
                        if (!pendingSignal.get()) {
                            return;
                        }
                        continue;
                    }
                    int pageLimit = (int) Math.min(MAX_SUBSCRIBER_PAGE, remaining);
                    EventPage page;
                    try {
                        Instant now = Instant.ofEpochMilli(utc.millis());
                        page = CursorAccess.readEvents(
                                journal, policy, executionId, floor, currentAfter, pageLimit, ctx, now);
                    } catch (Throwable ex) {
                        fail(Errors.sanitize(ex, "CURSOR_EXPIRED", ctx.traceId()));
                        return;
                    }

                    List<ExecutionEvent> events = page.events();
                    if (events.isEmpty()) {
                        currentAfter = page.next();
                        if (page.complete()) {
                            complete();
                            return;
                        }
                        schedulePoll();
                        if (!pendingSignal.get()) {
                            return;
                        }
                        continue;
                    }

                    cancelPoll();
                    for (ExecutionEvent event : events) {
                        if (cancelled.get() || terminated.get()) {
                            cleanup();
                            return;
                        }
                        Throwable midErr = pendingError;
                        if (midErr != null) {
                            fail(midErr);
                            return;
                        }
                        try {
                            subscriber.onNext(event);
                        } catch (Throwable userEx) {
                            cancelled.set(true);
                            cleanup();
                            return;
                        }
                        currentAfter = event.cursor();
                        decrementDemand();
                    }

                    if (page.complete()) {
                        complete();
                        return;
                    }
                    if (!page.more() && demand.get() > 0L) {
                        schedulePoll();
                        if (!pendingSignal.get()) {
                            return;
                        }
                    }
                }
            } finally {
                running.set(false);
                if (pendingSignal.get() && !cancelled.get() && !terminated.get()) {
                    scheduleDrain();
                }
            }
        }

        /** Decrements demand by one unless saturated at {@link Long#MAX_VALUE} or zero. */
        private void decrementDemand() {
            while (true) {
                long cur = demand.get();
                if (cur <= 0L || cur == Long.MAX_VALUE) {
                    return;
                }
                if (demand.compareAndSet(cur, cur - 1L)) {
                    return;
                }
            }
        }

        /** Signals {@code onComplete} at most once and cleans up resources. */
        private void complete() {
            if (terminated.compareAndSet(false, true) && !cancelled.get()) {
                cleanup();
                try {
                    subscriber.onComplete();
                } catch (Throwable ignored) {
                    // Subscriber exception during onComplete does not affect execution
                }
            }
        }

        /** Signals {@code onError} at most once and cleans up resources. */
        private void fail(Throwable error) {
            if (terminated.compareAndSet(false, true) && !cancelled.get()) {
                cleanup();
                try {
                    subscriber.onError(error);
                } catch (Throwable ignored) {
                    // Subscriber exception during onError does not affect execution
                }
            }
        }

        /** Schedules a lightweight 100 ms poll wakeup when parked on a live empty tail. */
        private void schedulePoll() {
            ScheduledFuture<?> existing = pollTask;
            if (existing != null && !existing.isDone()) {
                return;
            }
            if (cancelled.get() || terminated.get()) {
                return;
            }
            try {
                pollTask = timers.schedule(this::scheduleDrain, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
                // Timer shutdown handled on next wakeup or cancel
            }
        }

        /** Cancels any pending live-tail poll timer. */
        private void cancelPoll() {
            ScheduledFuture<?> existing = pollTask;
            if (existing != null) {
                pollTask = null;
                existing.cancel(false);
            }
        }

        /** Unregisters wakeup hooks and cancels timers. */
        private void cleanup() {
            cancelPoll();
            unregisterWakeup.accept(wakeupHook);
        }
    }
}
