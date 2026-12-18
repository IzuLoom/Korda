package io.github.izuloom.korda.harness.internal.event;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.EventHeader;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.MemoryRunStore;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reactive Streams {@link Flow.Publisher} delivering committed {@link RunEvent} records strictly
 * after an exclusive cursor with saturating demand control, a 256-reference queue cap, event-ID
 * deduplication, live authorization revalidation, and synthetic {@link RunEvent.StreamGap} recovery.
 *
 * <p>Observer cancellation releases subscription registrations only and never cancels the run.</p>
 */
public final class RunPublisher implements Flow.Publisher<RunEvent> {
    /** Maximum number of buffered event references per subscription. */
    public static final int MAX_QUEUED_REFERENCES = 256;

    private final RunStore store;
    private final AgentDriver driver;
    private final Clock clock;
    private final Executor worker;
    private final String app;
    private final ScopeChecks.CursorRegistry cursors;
    private final RunId runId;
    private final Cursor after;
    private final CallContext caller;

    /**
     * Creates a {@link RunPublisher} bound to a specific run, cursor, and authenticated caller.
     *
     * @param store borrowed run store
     * @param driver trusted agent driver for live authorization
     * @param clock borrowed UTC clock
     * @param worker borrowed executor for serialized delivery
     * @param app configured application identifier
     * @param cursors scoped cursor registry
     * @param runId target run identifier
     * @param after exclusive starting cursor (empty for sequence 0)
     * @param caller authenticated caller context
     */
    public RunPublisher(
            RunStore store,
            AgentDriver driver,
            Clock clock,
            Executor worker,
            String app,
            ScopeChecks.CursorRegistry cursors,
            RunId runId,
            Cursor after,
            CallContext caller) {
        this.store = Validation.requireNonNull(store, "store");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.worker = Validation.requireNonNull(worker, "worker");
        this.app = Validation.requireNonBlank(app, "app");
        this.cursors = Validation.requireNonNull(cursors, "cursors");
        this.runId = Validation.requireNonNull(runId, "runId");
        this.after = Validation.requireNonNull(after, "after");
        this.caller = Validation.requireNonNull(caller, "caller");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void subscribe(Flow.Subscriber<? super RunEvent> subscriber) {
        Validation.requireNonNull(subscriber, "subscriber");
        RunSubscription sub = new RunSubscription(subscriber);
        subscriber.onSubscribe(sub);
        sub.initialize();
    }

    /**
     * Rebinds the delivery {@link Cursor} on a {@link RunEvent} while preserving all payload fields.
     *
     * @param event committed run event
     * @param cursor newly issued scope-bound exclusive cursor
     * @return copy of {@code event} with {@code header.cursor()} set to {@code cursor}
     */
    public static RunEvent withCursor(RunEvent event, Cursor cursor) {
        EventHeader h = event.header();
        EventHeader nh = new EventHeader(
                h.schemaVersion(), h.streamId(), h.seq(), h.eventId(),
                h.occurredAt(), h.correlationId(), h.causationId(), cursor);
        return switch (event) {
            case RunEvent.RunAccepted e -> new RunEvent.RunAccepted(nh, e.sessionId(), e.branchId(), e.revision());
            case RunEvent.RunStateChanged e -> new RunEvent.RunStateChanged(nh, e.previous(), e.current(), e.revision());
            case RunEvent.RunSuspended e -> new RunEvent.RunSuspended(nh, e.checkpointId(), e.reason());
            case RunEvent.RunFinished e -> new RunEvent.RunFinished(nh, e.snapshot());
            case RunEvent.MessageStarted e -> new RunEvent.MessageStarted(nh, e.messageId(), e.revision());
            case RunEvent.TextDelta e -> new RunEvent.TextDelta(nh, e.messageId(), e.partId(), e.offset(), e.revision(), e.text());
            case RunEvent.PartReplaced e -> new RunEvent.PartReplaced(nh, e.messageId(), e.part(), e.revision());
            case RunEvent.MessageCommitted e -> new RunEvent.MessageCommitted(nh, e.message());
            case RunEvent.ContextPrepared e -> new RunEvent.ContextPrepared(nh, e.snapshotId(), e.requestDigest());
            case RunEvent.ContextCompacted e -> new RunEvent.ContextCompacted(nh, e.before(), e.after(), e.modelCallId());
            case RunEvent.RetrievalCompleted e -> new RunEvent.RetrievalCompleted(nh, e.citations(), e.unavailable());
            case RunEvent.ModelCallStarted e -> new RunEvent.ModelCallStarted(nh, e.modelCallId(), e.agentId(), e.model());
            case RunEvent.UsageEstimated e -> new RunEvent.UsageEstimated(nh, e.fact());
            case RunEvent.UsageConfirmed e -> new RunEvent.UsageConfirmed(nh, e.fact());
            case RunEvent.UsageCorrected e -> new RunEvent.UsageCorrected(nh, e.fact());
            case RunEvent.ToolRequested e -> new RunEvent.ToolRequested(nh, e.toolCallId(), e.tool(), e.argumentsDigest());
            case RunEvent.ApprovalPending e -> new RunEvent.ApprovalPending(nh, e.approval());
            case RunEvent.ApprovalDecided e -> new RunEvent.ApprovalDecided(nh, e.decision());
            case RunEvent.ToolStarted e -> new RunEvent.ToolStarted(nh, e.toolCallId(), e.effectKey());
            case RunEvent.ToolFinished e -> new RunEvent.ToolFinished(nh, e.toolCallId(), e.status(), e.receiptId());
            case RunEvent.ExecutionChanged e -> new RunEvent.ExecutionChanged(nh, e.executionId(), e.revision(), e.state());
            case RunEvent.OutputAvailable e -> new RunEvent.OutputAvailable(nh, e.executionId(), e.channel(), e.from(), e.through());
            case RunEvent.ArtifactPublished e -> new RunEvent.ArtifactPublished(nh, e.artifactId(), e.version());
            case RunEvent.CheckpointSaved e -> new RunEvent.CheckpointSaved(nh, e.checkpointId());
            case RunEvent.RetryScheduled e -> new RunEvent.RetryScheduled(nh, e.operation(), e.attempt(), e.retryAt());
            case RunEvent.StreamGap e -> new RunEvent.StreamGap(nh, e.firstAvailable(), e.lastAvailable());
            case RunEvent.FailureReported e -> new RunEvent.FailureReported(nh, e.problem());
        };
    }

    /**
     * Returns the canonical collection name for run-event cursors.
     *
     * @param runId run identifier
     * @return collection name
     */
    public static String cursorCollection(RunId runId) {
        return "run-events:" + runId.value();
    }

    /**
     * Returns the canonical filter digest for a run-event stream cursor.
     *
     * @param runId run identifier
     * @return 64-character lowercase hex SHA-256 digest
     */
    public static String cursorFilterDigest(RunId runId) {
        return Validation.sha256Hex(CanonicalJson.encodeStringArray("watch", runId.value()));
    }

    /** Serialized per-subscriber Flow subscription. */
    private final class RunSubscription implements Flow.Subscription {
        private final Flow.Subscriber<? super RunEvent> subscriber;
        private final AtomicLong demand = new AtomicLong(0L);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean terminated = new AtomicBoolean(false);
        private final AtomicBoolean refillInFlight = new AtomicBoolean(false);
        private final AtomicLong notifiedThrough = new AtomicLong();
        private final AtomicInteger wip = new AtomicInteger(0);
        private final Object queueLock = new Object();
        private final ArrayDeque<RunEvent> queue = new ArrayDeque<>();
        private final Map<Long, String> deliveredBySeq = new HashMap<>();

        private volatile boolean initialized;
        private volatile boolean gapPending;
        private volatile long gapFirstAvailable;
        private volatile long gapLastAvailable;
        private volatile long lastFetchedSeq;
        private volatile long lastDeliveredSeq;
        private volatile StoreScope scope;
        private volatile String partitionDigest;
        private volatile Runnable unregisterListener = () -> {};

        /**
         * Creates a subscription bound to {@code subscriber}.
         *
         * @param subscriber downstream subscriber
         */
        private RunSubscription(Flow.Subscriber<? super RunEvent> subscriber) {
            this.subscriber = subscriber;
        }

        /** Authenticates the subscriber, validates the cursor, registers hints, and kicks off drain. */
        private void initialize() {
            Map<String, Object> input = Map.of("runId", runId.value(), "after", after.value());
            ScopeChecks.authorize(driver, clock, "Runs.watch", app, input, caller)
                    .whenComplete((authScope, err) -> {
                        if (cancelled.get() || terminated.get()) {
                            return;
                        }
                        if (err != null) {
                            signalError(ScopeChecks.unwrap(err));
                            return;
                        }
                        this.scope = authScope;
                        this.partitionDigest = ScopeChecks.partitionDigest(authScope);
                        String collection = cursorCollection(runId);
                        String filterDigest = cursorFilterDigest(runId);
                        ScopeChecks.CursorResolution res = cursors.resolve(
                                after, partitionDigest, collection, caller.grantRevision(), filterDigest);

                        if (res.status() == ScopeChecks.CursorStatus.DENIED) {
                            signalError(ScopeChecks.exception(
                                    "DENIED", "Watch cursor is invalid, foreign, or bound to a stale grant revision",
                                    false, caller.traceId()));
                            return;
                        }
                        if (res.status() == ScopeChecks.CursorStatus.EXPIRED) {
                            long[] bounds = (store instanceof MemoryRunStore mrs)
                                    ? mrs.streamBounds(authScope, runId)
                                    : new long[] {0L, 0L};
                            this.lastDeliveredSeq = res.entry().map(ScopeChecks.CursorEntry::seq).orElse(0L);
                            this.gapFirstAvailable = bounds[0];
                            this.gapLastAvailable = bounds[1];
                            this.gapPending = true;
                            this.initialized = true;
                            scheduleDrain();
                            return;
                        }

                        long startSeq = res.entry().map(ScopeChecks.CursorEntry::seq).orElse(0L);
                        this.lastFetchedSeq = startSeq;
                        this.lastDeliveredSeq = startSeq;

                        if (store instanceof MemoryRunStore mrs) {
                            this.unregisterListener = mrs.addStreamListener(authScope, runId, newSeq -> {
                                if (!cancelled.get() && !terminated.get()) {
                                    notifiedThrough.accumulateAndGet(newSeq, Math::max);
                                    scheduleDrain();
                                }
                            });
                            if (cancelled.get() || terminated.get()) {
                                cleanup();
                                return;
                            }
                        }
                        this.initialized = true;
                        scheduleDrain();
                    });
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void request(long n) {
            if (cancelled.get() || terminated.get()) {
                return;
            }
            if (n <= 0L) {
                signalError(new IllegalArgumentException("Flow.Subscription demand must be positive"));
                return;
            }
            demand.accumulateAndGet(n, RunSubscription::saturatingAdd);
            scheduleDrain();
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                cleanup();
            }
        }

        /** Schedules serialized drain execution on {@code worker}. */
        private void scheduleDrain() {
            if (wip.getAndIncrement() == 0) {
                worker.execute(this::drainLoop);
            }
        }

        /** Serialized drain loop delivering queued events and triggering bounded refills. */
        private void drainLoop() {
            int missed = 1;
            do {
                if (cancelled.get() || terminated.get()) {
                    cleanup();
                    return;
                }
                if (!initialized) {
                    missed = wip.addAndGet(-missed);
                    continue;
                }

                if (gapPending) {
                    if (demand.get() > 0L && terminated.compareAndSet(false, true)) {
                        Cursor fresh = cursors.issue(
                                partitionDigest, cursorCollection(runId), caller.grantRevision(),
                                cursorFilterDigest(runId), 0L, "", lastDeliveredSeq, null);
                        EventHeader hdr = new EventHeader(
                                StoreCodec.SCHEMA_VERSION, runId, lastDeliveredSeq,
                                "gap_" + Validation.randomId128(), clock.instant(),
                                caller.traceId(), Optional.empty(), fresh);
                        RunEvent.StreamGap gap = new RunEvent.StreamGap(hdr, gapFirstAvailable, gapLastAvailable);
                        cleanup();
                        subscriber.onNext(gap);
                        if (!cancelled.get()) {
                            subscriber.onComplete();
                        }
                    }
                    return;
                }

                while (demand.get() > 0L && !cancelled.get() && !terminated.get()) {
                    RunEvent next;
                    synchronized (queueLock) {
                        next = queue.pollFirst();
                    }
                    if (next == null) {
                        break;
                    }
                    long seq = next.header().seq();
                    String priorId = deliveredBySeq.get(seq);
                    if (priorId != null) {
                        if (priorId.equals(next.header().eventId())) {
                            continue;
                        }
                        signalError(ScopeChecks.exception(
                                "STORE_CORRUPT", "Conflicting event identity at sequence " + seq,
                                false, caller.traceId()));
                        return;
                    }
                    deliveredBySeq.put(seq, next.header().eventId());
                    lastDeliveredSeq = seq;

                    Cursor issued = cursors.issue(
                            partitionDigest, cursorCollection(runId), caller.grantRevision(),
                            cursorFilterDigest(runId), 0L, "", seq, null);
                    RunEvent rebound = withCursor(next, issued);
                    decrementDemand();
                    subscriber.onNext(rebound);

                    if (next instanceof RunEvent.RunFinished) {
                        if (terminated.compareAndSet(false, true)) {
                            cleanup();
                            if (!cancelled.get()) {
                                subscriber.onComplete();
                            }
                        }
                        return;
                    }
                }

                int freeCap;
                synchronized (queueLock) {
                    freeCap = MAX_QUEUED_REFERENCES - queue.size();
                }
                long currentDemand = demand.get();
                if (freeCap > 0 && currentDemand > 0L && !cancelled.get() && !terminated.get()) {
                    int fetchLimit = (int) Math.min(Math.min(currentDemand, freeCap), ScopeChecks.MAX_PAGE_LIMIT);
                    if (fetchLimit > 0 && refillInFlight.compareAndSet(false, true)) {
                        triggerRefill(fetchLimit);
                    }
                }
                missed = wip.addAndGet(-missed);
            } while (missed != 0);
        }

        /**
         * Reauthorizes and fetches up to {@code fetchLimit} committed events strictly after {@code lastFetchedSeq}.
         *
         * @param fetchLimit bounded batch size
         */
        private void triggerRefill(int fetchLimit) {
            ScopeChecks.checkPermitted(
                            driver, clock, "Runs.watch", app,
                            Map.of("runId", runId.value(), "seq", Long.toString(lastFetchedSeq)), caller)
                    .thenCompose(allowed -> {
                        if (!Boolean.TRUE.equals(allowed)) {
                            return ScopeChecks.failedStage("DENIED", "Watch authorization revoked", false, caller.traceId());
                        }
                        return store.readAfter(scope, runId, lastFetchedSeq, fetchLimit);
                    })
                    .whenComplete((page, err) -> {
                        if (cancelled.get() || terminated.get()) {
                            return;
                        }
                        if (err != null) {
                            signalError(ScopeChecks.unwrap(err));
                            return;
                        }
                        boolean added = false;
                        if (page != null && !page.items().isEmpty()) {
                            synchronized (queueLock) {
                                for (RunEvent ev : page.items()) {
                                    if (queue.size() < MAX_QUEUED_REFERENCES && ev.header().seq() > lastFetchedSeq) {
                                        queue.addLast(ev);
                                        lastFetchedSeq = ev.header().seq();
                                        added = true;
                                    }
                                }
                            }
                        }
                        // A commit can arrive after readAfter took its snapshot but before
                        // its empty result reached us. Do not lose that wake-up.
                        refillInFlight.set(false);
                        if (added || notifiedThrough.get() > lastFetchedSeq) {
                            scheduleDrain();
                        }
                    });
        }

        /**
         * Signals a terminal error at most once and cleans up resources.
         *
         * @param error error to signal
         */
        private void signalError(Throwable error) {
            if (terminated.compareAndSet(false, true)) {
                cleanup();
                if (!cancelled.get()) {
                    subscriber.onError(error);
                }
            }
        }

        /** Unregisters store hint listeners and clears buffered references. */
        private void cleanup() {
            Runnable unreg = unregisterListener;
            unregisterListener = () -> {};
            try {
                unreg.run();
            } catch (RuntimeException ignored) {
                // Best-effort listener cleanup.
            }
            synchronized (queueLock) {
                queue.clear();
            }
        }

        /** Decrements outstanding demand unless unbounded ({@link Long#MAX_VALUE}). */
        private void decrementDemand() {
            demand.updateAndGet(cur -> (cur == Long.MAX_VALUE || cur <= 0L) ? cur : cur - 1L);
        }

        /**
         * Saturating addition for positive demand values.
         *
         * @param a current demand
         * @param b requested addition
         * @return saturating sum capped at {@link Long#MAX_VALUE}
         */
        private static long saturatingAdd(long a, long b) {
            long sum = a + b;
            return sum < 0L ? Long.MAX_VALUE : sum;
        }
    }
}
