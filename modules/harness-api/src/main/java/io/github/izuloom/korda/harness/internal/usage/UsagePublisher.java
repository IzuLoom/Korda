package io.github.izuloom.korda.harness.internal.usage;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.usage.StoreEntry;
import io.github.izuloom.korda.harness.usage.UsageAccess;
import io.github.izuloom.korda.harness.usage.UsageEvent;
import io.github.izuloom.korda.harness.usage.UsageScope;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reactive {@link Flow.Publisher} delivering authorized {@link UsageEvent} notifications strictly
 * after a scope-bound resume cursor.
 *
 * <p>Enforces single-serialized drain per subscriber, bounded queue capacity of at most 256 queued
 * references, batch reads of at most {@code min(demand, 200)}, authorization re-checks before
 * every batch, fresh scope-bound resume cursors on delivery, and complete isolation from
 * {@link io.github.izuloom.korda.harness.usage.UsageStore#acknowledge}.</p>
 */
public final class UsagePublisher {
    /** Maximum queued event references per subscription. */
    public static final int MAX_QUEUED_EVENTS = 256;

    /** Maximum durable entries scanned per batch. */
    public static final int MAX_BATCH_SIZE = 200;

    private final DefaultUsageLedger ledger;
    private final String partition;
    private final UsageAccess access;
    private final Executor worker;
    private final Set<WatchSubscription> active = ConcurrentHashMap.newKeySet();

    /**
     * Creates a publisher manager bound to one {@link DefaultUsageLedger}.
     *
     * @param ledger owning ledger
     * @param partition ledger partition identifier
     * @param access host authorization callback
     * @param worker borrowed worker executor
     */
    public UsagePublisher(
            DefaultUsageLedger ledger,
            String partition,
            UsageAccess access,
            Executor worker) {
        this.ledger = ledger;
        this.partition = partition;
        this.access = access;
        this.worker = worker;
    }

    /**
     * Creates a scoped {@link Flow.Publisher} for {@code scope}, {@code after}, and {@code caller}.
     *
     * @param scope watched scope
     * @param after empty cursor or exclusive scope-bound resume cursor
     * @param caller authenticated caller context
     * @return reactive publisher emitting authorized usage events
     */
    public Flow.Publisher<UsageEvent> watch(UsageScope scope, Cursor after, CallContext caller) {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(after, "after");
        Validation.requireNonNull(caller, "caller");
        return subscriber -> {
            Validation.requireNonNull(subscriber, "subscriber");
            WatchSubscription sub = new WatchSubscription(subscriber, scope, after, caller);
            active.add(sub);
            sub.start();
        };
    }

    /** Signals all active subscriptions that new committed entries are available. */
    public void signalCommitted() {
        for (WatchSubscription sub : active) {
            sub.onNewCommit();
        }
    }

    /** Terminates all active subscriptions when the owning ledger closes. */
    public void closeAll() {
        for (WatchSubscription sub : active) {
            sub.failClosed();
        }
        active.clear();
    }

    /** Serialized, demand-driven subscription for one watcher. */
    private final class WatchSubscription implements Flow.Subscription {
        private final Flow.Subscriber<? super UsageEvent> subscriber;
        private final UsageScope scope;
        private final Cursor initialCursor;
        private final CallContext caller;
        private final AtomicLong demand = new AtomicLong(0L);
        private final AtomicInteger wip = new AtomicInteger(0);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean terminated = new AtomicBoolean(false);
        private final AtomicBoolean authInFlight = new AtomicBoolean(false);
        private final Queue<UsageEvent> queue = new ArrayDeque<>();
        private volatile boolean initialized = false;
        private volatile Throwable pendingError = null;
        private long lastSeq = 0L;

        /**
         * Creates a subscription instance.
         *
         * @param subscriber downstream subscriber
         * @param scope watched scope
         * @param initialCursor resume cursor
         * @param caller authenticated caller context
         */
        private WatchSubscription(
                Flow.Subscriber<? super UsageEvent> subscriber,
                UsageScope scope,
                Cursor initialCursor,
                CallContext caller) {
            this.subscriber = subscriber;
            this.scope = scope;
            this.initialCursor = initialCursor;
            this.caller = caller;
        }

        /** Starts subscription delivery on the borrowed worker executor. */
        private void start() {
            worker.execute(() -> {
                if (cancelled.get()) {
                    active.remove(this);
                    return;
                }
                try {
                    subscriber.onSubscribe(this);
                } catch (Throwable t) {
                    terminateWithError(t);
                    return;
                }
                if (cancelled.get() || terminated.get() || pendingError != null) {
                    return;
                }
                if (ledger.isClosed()) {
                    terminateWithError(UsageProblems.exception("CLOSED", "UsageLedger is closed", caller));
                    return;
                }
                long decodedSeq;
                try {
                    decodedSeq = UsageCodec.decodeWatchCursor(initialCursor, partition, scope, caller);
                } catch (RuntimeException e) {
                    terminateWithError(e);
                    return;
                }
                lastSeq = decodedSeq;
                // Authorize initial subscribe and validate cursor watermark against committed head.
                authInFlight.set(true);
                UsageQueries.authorize(access, scope, false, caller)
                        .thenCompose(ignored -> ledger.ensureCaughtUp())
                        .whenComplete((committed, err) -> worker.execute(() -> {
                            authInFlight.set(false);
                            if (cancelled.get() || terminated.get()) {
                                return;
                            }
                            if (err != null) {
                                terminateWithError(unwrap(err));
                                return;
                            }
                            if (lastSeq > committed) {
                                terminateWithError(UsageProblems.exception(
                                        "CURSOR_EXPIRED",
                                        "Watch cursor sequence exceeds current committed head",
                                        caller));
                                return;
                            }
                            initialized = true;
                            scheduleDrain();
                        }));
            });
        }

        /**
         * Requests up to {@code n} additional authorized {@link UsageEvent} items, failing the
         * subscription once with {@link IllegalArgumentException} if {@code n <= 0}.
         *
         * @param n positive number of requested items
         */
        @Override
        public void request(long n) {
            if (cancelled.get() || terminated.get()) {
                return;
            }
            if (n <= 0L) {
                pendingError = new IllegalArgumentException("Reactive Streams demand must be positive");
                scheduleDrain();
                return;
            }
            addDemand(n);
            scheduleDrain();
        }

        /**
         * Cancels this subscription without affecting the owning ledger or other subscribers.
         */
        @Override
        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                active.remove(this);
                synchronized (queue) {
                    queue.clear();
                }
            }
        }

        /** Notifies this subscription that new committed entries may be available. */
        private void onNewCommit() {
            if (initialized && !cancelled.get() && !terminated.get() && demand.get() > 0L) {
                scheduleDrain();
            }
        }

        /** Terminates this subscription because the ledger closed. */
        private void failClosed() {
            pendingError = UsageProblems.exception("CLOSED", "UsageLedger was closed", caller);
            scheduleDrain();
        }

        /** Adds demand with saturation at {@link Long#MAX_VALUE}. */
        private void addDemand(long n) {
            while (true) {
                long current = demand.get();
                if (current == Long.MAX_VALUE) {
                    return;
                }
                long next = current + n;
                if (next < 0L) {
                    next = Long.MAX_VALUE;
                }
                if (demand.compareAndSet(current, next)) {
                    return;
                }
            }
        }

        /** Schedules a single serialized drain cycle on {@code worker}. */
        private void scheduleDrain() {
            if (wip.getAndIncrement() == 0) {
                worker.execute(this::drainLoop);
            }
        }

        /** Runs the serialized drain loop. */
        private void drainLoop() {
            int missed = 1;
            while (true) {
                if (cancelled.get() || terminated.get()) {
                    synchronized (queue) {
                        queue.clear();
                    }
                    active.remove(this);
                    return;
                }

                Throwable err = pendingError;
                if (err != null) {
                    terminateWithError(err);
                    return;
                }

                if (initialized) {
                    // Deliver any already-authorized queued events while demand > 0.
                    while (!cancelled.get() && !terminated.get() && pendingError == null && demand.get() > 0L) {
                        UsageEvent next;
                        synchronized (queue) {
                            next = queue.poll();
                        }
                        if (next == null) {
                            break;
                        }
                        decrementDemand();
                        try {
                            subscriber.onNext(next);
                        } catch (Throwable t) {
                            terminateWithError(t);
                            return;
                        }
                    }

                    // If more demand remains and queue has capacity, trigger an authorized batch pull.
                    int queuedNow;
                    synchronized (queue) {
                        queuedNow = queue.size();
                    }
                    if (!cancelled.get()
                            && !terminated.get()
                            && pendingError == null
                            && demand.get() > 0L
                            && queuedNow < MAX_QUEUED_EVENTS
                            && !authInFlight.get()
                            && ledger.committedSeq() > lastSeq) {
                        fetchAuthorizedBatch();
                    }
                }

                missed = wip.addAndGet(-missed);
                if (missed == 0) {
                    return;
                }
            }
        }

        /**
         * Re-authorizes {@code caller} before loading the next bounded batch of matching events
         * strictly after {@code lastSeq}.
         */
        private void fetchAuthorizedBatch() {
            if (!authInFlight.compareAndSet(false, true)) {
                return;
            }
            UsageQueries.authorize(access, scope, false, caller).whenComplete((ignored, err) ->
                    worker.execute(() -> {
                        authInFlight.set(false);
                        if (cancelled.get() || terminated.get()) {
                            return;
                        }
                        if (err != null) {
                            pendingError = unwrap(err);
                            scheduleDrain();
                            return;
                        }
                        long currentDemand = demand.get();
                        if (currentDemand <= 0L) {
                            return;
                        }
                        int room;
                        synchronized (queue) {
                            room = MAX_QUEUED_EVENTS - queue.size();
                        }
                        if (room <= 0) {
                            scheduleDrain();
                            return;
                        }
                        int batchCap = (int) Math.min(Math.min(currentDemand, MAX_BATCH_SIZE), room);
                        if (batchCap <= 0) {
                            return;
                        }

                        // Scan durable entries strictly after lastSeq, skipping eventless / out-of-scope rows.
                        int collected = 0;
                        while (collected < batchCap) {
                            List<StoreEntry> slice = ledger.readEntriesAfter(lastSeq, MAX_BATCH_SIZE);
                            if (slice.isEmpty()) {
                                break;
                            }
                            for (StoreEntry entry : slice) {
                                lastSeq = entry.seq();
                                if (entry.event().isEmpty()) {
                                    continue;
                                }
                                if (!ledger.factMatchesScope(entry.factId(), scope)) {
                                    continue;
                                }
                                UsageEvent persisted = entry.event().get();
                                Cursor deliveryCursor = UsageCodec.encodeWatchCursor(
                                        partition, scope, caller, entry.seq());
                                UsageEvent delivered = new UsageEvent(
                                        persisted.kind(),
                                        persisted.eventId(),
                                        persisted.scope(),
                                        persisted.seq(),
                                        deliveryCursor,
                                        persisted.factId(),
                                        persisted.revision(),
                                        persisted.delta(),
                                        persisted.coverage(),
                                        persisted.occurredAt());
                                synchronized (queue) {
                                    queue.offer(delivered);
                                }
                                collected++;
                                if (collected >= batchCap) {
                                    break;
                                }
                            }
                        }
                        scheduleDrain();
                    }));
        }

        /** Decrements finite demand by one. */
        private void decrementDemand() {
            while (true) {
                long current = demand.get();
                if (current == Long.MAX_VALUE || current <= 0L) {
                    return;
                }
                if (demand.compareAndSet(current, current - 1L)) {
                    return;
                }
            }
        }

        /** Delivers a single terminal {@code onError} signal and cleans up. */
        private void terminateWithError(Throwable error) {
            if (terminated.compareAndSet(false, true)) {
                cancelled.set(true);
                active.remove(this);
                synchronized (queue) {
                    queue.clear();
                }
                try {
                    subscriber.onError(error);
                } catch (Throwable ignored) {
                    // Subscriber onError failure must never crash the ledger worker.
                }
            }
        }

        /** Unwraps CompletionException / ExecutionException wrappers. */
        private Throwable unwrap(Throwable t) {
            Throwable cur = t;
            while ((cur instanceof java.util.concurrent.CompletionException
                            || cur instanceof java.util.concurrent.ExecutionException)
                    && cur.getCause() != null) {
                cur = cur.getCause();
            }
            if (cur instanceof HarnessException) {
                return cur;
            }
            return cur;
        }
    }
}
