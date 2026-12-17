package io.github.izuloom.korda.harness.internal.usage;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.ContextQuery;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.CallUsage;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.CorrectionReceipt;
import io.github.izuloom.korda.harness.usage.IngestResult;
import io.github.izuloom.korda.harness.usage.IngestStatus;
import io.github.izuloom.korda.harness.usage.RawUsageRef;
import io.github.izuloom.korda.harness.usage.RollupOptions;
import io.github.izuloom.korda.harness.usage.StoreCommit;
import io.github.izuloom.korda.harness.usage.StoreEntry;
import io.github.izuloom.korda.harness.usage.StoreHead;
import io.github.izuloom.korda.harness.usage.UsageAccess;
import io.github.izuloom.korda.harness.usage.UsageBreakdown;
import io.github.izuloom.korda.harness.usage.UsageCorrection;
import io.github.izuloom.korda.harness.usage.UsageEvent;
import io.github.izuloom.korda.harness.usage.UsageFactId;
import io.github.izuloom.korda.harness.usage.UsageLedger;
import io.github.izuloom.korda.harness.usage.UsageObservation;
import io.github.izuloom.korda.harness.usage.UsageQuery;
import io.github.izuloom.korda.harness.usage.UsageScope;
import io.github.izuloom.korda.harness.usage.UsageService;
import io.github.izuloom.korda.harness.usage.UsageSink;
import io.github.izuloom.korda.harness.usage.UsageStore;
import io.github.izuloom.korda.harness.usage.UsageSummary;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Default USG-01 implementation of {@link UsageLedger} exposing separated {@link UsageService}
 * (read-only) and {@link UsageSink} (trusted write-only) facets over a borrowed {@link UsageStore}.
 *
 * <p>Serializes per-partition write transactions asynchronously without holding locks across store
 * I/O, retries {@code STORE_CONFLICT} up to three additional times after catching up projections,
 * enforces recovery before writes, and leaves all borrowed host resources open on {@link #close()}.</p>
 */
public final class DefaultUsageLedger implements UsageLedger {
    private static final int REQUIRED_SCHEMA_VERSION = 1;
    private static final int READ_PAGE_SIZE = 200;
    private static final int MAX_STORE_CONFLICT_RETRIES = 3;

    private final String partition;
    private final UsageStore store;
    private final UsageAccess access;
    private final Clock clock;
    private final Executor worker;
    private final Object stateLock = new Object();
    private final UsageLedgerState state = new UsageLedgerState();
    private final UsagePublisher publisher;
    private final UsageService serviceView;
    private final UsageSink sinkView;
    private final AtomicBoolean recovered = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object writeChainLock = new Object();
    private CompletableFuture<Void> writeTail = CompletableFuture.completedFuture(null);

    /**
     * Constructs a new {@link DefaultUsageLedger} without performing I/O.
     *
     * @param partition validated non-blank partition identifier
     * @param store borrowed usage store
     * @param access borrowed authorization and context callback
     * @param clock borrowed UTC clock
     * @param worker borrowed worker executor
     */
    private DefaultUsageLedger(
            String partition,
            UsageStore store,
            UsageAccess access,
            Clock clock,
            Executor worker) {
        this.partition = partition;
        this.store = store;
        this.access = access;
        this.clock = clock;
        this.worker = worker;
        this.publisher = new UsagePublisher(this, partition, access, worker);
        this.serviceView = new ServiceFacet();
        this.sinkView = new SinkFacet();
    }

    /**
     * Validates arguments synchronously and constructs a new {@link UsageLedger}.
     *
     * @param partition non-blank opaque partition identifier
     * @param store borrowed usage store
     * @param access borrowed authorization and context callback
     * @param clock borrowed UTC clock
     * @param worker borrowed worker executor
     * @return new {@link UsageLedger} instance
     */
    public static UsageLedger open(
            String partition,
            UsageStore store,
            UsageAccess access,
            Clock clock,
            Executor worker) {
        Validation.requireNonBlank(partition, "partition");
        Validation.requireNonNull(store, "store");
        Validation.requireNonNull(access, "access");
        Validation.requireNonNull(clock, "clock");
        Validation.requireNonNull(worker, "worker");
        return new DefaultUsageLedger(partition, store, access, clock, worker);
    }

    /**
     * Returns the read-only {@link UsageService} facet backed by this ledger.
     *
     * @return read-only usage service facet
     */
    @Override
    public UsageService service() {
        return serviceView;
    }

    /**
     * Returns the trusted write-only {@link UsageSink} facet backed by this ledger.
     *
     * @return trusted usage sink facet
     */
    @Override
    public UsageSink sink() {
        return sinkView;
    }

    /**
     * Validates schema version 1, replays committed entries in order, and rebuilds projections.
     *
     * @return stage completing when recovery finishes and writes may proceed
     */
    @Override
    public CompletionStage<Void> recover() {
        if (closed.get()) {
            return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed"));
        }
        return serializeWrite(() -> store.head(partition).thenCompose(head -> {
            if (closed.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed"));
            }
            validateHead(head);
            synchronized (stateLock) {
                state.reset();
            }
            return replayRange(0L, head.committed()).thenRun(() -> {
                recovered.set(true);
                publisher.signalCommitted();
            });
        }));
    }

    /**
     * Captures the current committed head and waits for store durability through that watermark.
     *
     * @return stage completing when local durability is confirmed
     */
    @Override
    public CompletionStage<Void> flush() {
        if (closed.get()) {
            return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed"));
        }
        return store.head(partition).thenCompose(head -> {
            validateHead(head);
            return store.flush(partition, head.committed());
        });
    }

    /**
     * Idempotently seals this ledger and terminates active watch subscriptions without closing
     * borrowed host resources.
     */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            publisher.closeAll();
        }
    }

    /**
     * Returns whether this ledger has been closed.
     *
     * @return {@code true} if closed
     */
    boolean isClosed() {
        return closed.get();
    }

    /**
     * Returns the current in-memory committed watermark.
     *
     * @return committed sequence watermark
     */
    long committedSeq() {
        synchronized (stateLock) {
            return state.committedSeq();
        }
    }

    /**
     * Reads cached committed entries strictly after {@code afterSeq}.
     *
     * @param afterSeq exclusive lower bound
     * @param limit maximum entries
     * @return immutable list of committed entries
     */
    List<StoreEntry> readEntriesAfter(long afterSeq, int limit) {
        synchronized (stateLock) {
            return state.entriesAfter(afterSeq, limit);
        }
    }

    /**
     * Checks whether {@code factId} belongs to {@code scope}.
     *
     * @param factId fact or gap identifier
     * @param scope watched scope
     * @return {@code true} if in scope
     */
    boolean factMatchesScope(UsageFactId factId, UsageScope scope) {
        synchronized (stateLock) {
            return state.factMatchesScope(factId, scope);
        }
    }

    /**
     * Catches up the in-memory projection to the latest store head.
     *
     * @return stage completing with the caught-up committed sequence
     */
    CompletionStage<Long> ensureCaughtUp() {
        return store.head(partition).thenCompose(head -> {
            validateHead(head);
            long localSeq;
            synchronized (stateLock) {
                localSeq = state.committedSeq();
            }
            if (head.committed() <= localSeq) {
                return CompletableFuture.completedFuture(localSeq);
            }
            return replayRange(localSeq, head.committed()).thenApply(ignored -> {
                synchronized (stateLock) {
                    return state.committedSeq();
                }
            });
        });
    }

    /**
     * Replays committed entries in {@code (afterSeq, targetSeq]} in pages of up to 200 rows.
     *
     * @param afterSeq exclusive starting sequence
     * @param targetSeq inclusive target watermark
     * @return stage completing when every sequence through {@code targetSeq} has been applied
     */
    private CompletionStage<Void> replayRange(long afterSeq, long targetSeq) {
        if (afterSeq >= targetSeq) {
            return CompletableFuture.completedFuture(null);
        }
        return store.read(partition, afterSeq, targetSeq, READ_PAGE_SIZE).thenCompose(entries -> {
            if (entries == null || entries.isEmpty()) {
                return CompletableFuture.failedFuture(UsageProblems.exception(
                        "STORE_GAP",
                        "Store returned no entries before reaching committed watermark " + targetSeq));
            }
            long lastApplied = afterSeq;
            synchronized (stateLock) {
                for (StoreEntry entry : entries) {
                    if (entry == null) {
                        throw UsageProblems.exception("CORRUPT_STORE", "Store returned a null entry");
                    }
                    if (entry.seq() <= state.committedSeq()) {
                        // Already applied by a concurrent catch-up; ensure exact continuity.
                        lastApplied = Math.max(lastApplied, entry.seq());
                        continue;
                    }
                    ObservationReducer.applyCommittedEntry(partition, state, entry);
                    lastApplied = entry.seq();
                }
            }
            if (lastApplied <= afterSeq) {
                return CompletableFuture.failedFuture(UsageProblems.exception(
                        "STORE_GAP",
                        "Replay made no forward progress past sequence " + afterSeq));
            }
            return replayRange(lastApplied, targetSeq);
        });
    }

    /**
     * Serializes mutating operations on this ledger instance asynchronously so in-flight writes
     * never hold monitors across store I/O and failed writes never stall the queue.
     *
     * @param <T> result type
     * @param task async supplier returning the operation stage
     * @return stage completing with the operation's result
     */
    private <T> CompletionStage<T> serializeWrite(Supplier<CompletionStage<T>> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        CompletableFuture<Void> prev;
        CompletableFuture<Void> next = new CompletableFuture<>();
        synchronized (writeChainLock) {
            prev = writeTail;
            writeTail = next;
        }
        prev.whenCompleteAsync((ignored, prevErr) -> {
            CompletionStage<T> stage;
            try {
                stage = task.get();
            } catch (Throwable t) {
                result.completeExceptionally(t);
                next.complete(null);
                return;
            }
            stage.whenComplete((val, err) -> {
                if (err != null) {
                    result.completeExceptionally(unwrap(err));
                } else {
                    result.complete(val);
                }
                next.complete(null);
            });
        }, worker);
        return result;
    }

    /**
     * Executes observation ingestion with catch-up and up to three retries on {@code STORE_CONFLICT}.
     *
     * @param observation trusted observation payload
     * @param attemptIndex current attempt number (0..3)
     * @return stage completing with the {@link IngestResult}
     */
    private CompletionStage<IngestResult> recordWithRetry(UsageObservation observation, int attemptIndex) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed"));
        }
        if (!recovered.get()) {
            return CompletableFuture.failedFuture(UsageProblems.exception(
                    "NOT_READY",
                    "UsageLedger.recover() must complete before recording observations"));
        }
        return ensureCaughtUp().thenCompose(caughtUpSeq -> {
            ObservationReducer.PreparedObservation prepared;
            long expectedSeq;
            synchronized (stateLock) {
                expectedSeq = state.committedSeq();
                prepared = ObservationReducer.prepareObservation(partition, state, observation);
            }
            if (prepared.duplicateResult().isPresent()) {
                return CompletableFuture.completedFuture(prepared.duplicateResult().get());
            }
            StoreEntry entry = prepared.entry().orElseThrow();
            IngestStatus expectedStatus = prepared.ingestStatus();
            return callAppend(expectedSeq, entry)
                    .handle((commit, err) -> new AppendOutcome(commit, err))
                    .thenCompose(outcome -> {
                        if (outcome.err() != null) {
                            Throwable root = unwrap(outcome.err());
                            if (isStoreConflict(root) && attemptIndex < MAX_STORE_CONFLICT_RETRIES) {
                                return recordWithRetry(observation, attemptIndex + 1);
                            }
                            return CompletableFuture.failedFuture(root);
                        }
                        StoreCommit commit = outcome.commit();
                        if (commit.duplicate()) {
                            return ensureCaughtUp().thenApply(ignored -> new IngestResult(
                                    IngestStatus.DUPLICATE,
                                    commit.factId(),
                                    commit.revision()));
                        }
                        synchronized (stateLock) {
                            if (entry.seq() == state.committedSeq() + 1L) {
                                ObservationReducer.applyCommittedEntry(partition, state, entry);
                            }
                        }
                        if (commit.seq() > committedSeq()) {
                            return ensureCaughtUp().thenApply(ignored -> {
                                publisher.signalCommitted();
                                return new IngestResult(expectedStatus, commit.factId(), commit.revision());
                            });
                        }
                        publisher.signalCommitted();
                        return CompletableFuture.completedFuture(
                                new IngestResult(expectedStatus, commit.factId(), commit.revision()));
                    });
        });
    }

    /**
     * Executes correction ingestion with catch-up and up to three retries on {@code STORE_CONFLICT}.
     *
     * @param correction trusted correction payload
     * @param attemptIndex current attempt number (0..3)
     * @return stage completing with the {@link CorrectionReceipt}
     */
    private CompletionStage<CorrectionReceipt> correctWithRetry(UsageCorrection correction, int attemptIndex) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed"));
        }
        if (!recovered.get()) {
            return CompletableFuture.failedFuture(UsageProblems.exception(
                    "NOT_READY",
                    "UsageLedger.recover() must complete before recording corrections"));
        }
        return ensureCaughtUp().thenCompose(caughtUpSeq -> {
            ObservationReducer.PreparedCorrection prepared;
            long expectedSeq;
            synchronized (stateLock) {
                expectedSeq = state.committedSeq();
                prepared = ObservationReducer.prepareCorrection(partition, state, correction);
            }
            if (prepared.duplicateReceipt().isPresent()) {
                return CompletableFuture.completedFuture(prepared.duplicateReceipt().get());
            }
            StoreEntry entry = prepared.entry().orElseThrow();
            return callAppend(expectedSeq, entry)
                    .handle((commit, err) -> new AppendOutcome(commit, err))
                    .thenCompose(outcome -> {
                        if (outcome.err() != null) {
                            Throwable root = unwrap(outcome.err());
                            if (isStoreConflict(root) && attemptIndex < MAX_STORE_CONFLICT_RETRIES) {
                                return correctWithRetry(correction, attemptIndex + 1);
                            }
                            return CompletableFuture.failedFuture(root);
                        }
                        StoreCommit commit = outcome.commit();
                        if (commit.duplicate()) {
                            return ensureCaughtUp().thenApply(ignored -> new CorrectionReceipt(
                                    commit.factId(),
                                    commit.revision(),
                                    commit.seq()));
                        }
                        synchronized (stateLock) {
                            if (entry.seq() == state.committedSeq() + 1L) {
                                ObservationReducer.applyCommittedEntry(partition, state, entry);
                            }
                        }
                        if (commit.seq() > committedSeq()) {
                            return ensureCaughtUp().thenApply(ignored -> {
                                publisher.signalCommitted();
                                return new CorrectionReceipt(commit.factId(), commit.revision(), commit.seq());
                            });
                        }
                        publisher.signalCommitted();
                        return CompletableFuture.completedFuture(
                                new CorrectionReceipt(commit.factId(), commit.revision(), commit.seq()));
                    });
        });
    }

    /** Invokes {@link UsageStore#append} converting synchronous exceptions into failed stages. */
    private CompletionStage<StoreCommit> callAppend(long expectedSeq, StoreEntry entry) {
        try {
            CompletionStage<StoreCommit> stage = store.append(partition, expectedSeq, entry);
            if (stage == null) {
                return CompletableFuture.failedFuture(
                        UsageProblems.exception("STORE_UNAVAILABLE", "UsageStore.append returned null"));
            }
            return stage;
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
    }

    /** Validates head non-null and schema version 1. */
    private static void validateHead(StoreHead head) {
        if (head == null) {
            throw UsageProblems.exception("STORE_UNAVAILABLE", "UsageStore.head returned null");
        }
        if (head.schemaVersion() != REQUIRED_SCHEMA_VERSION) {
            throw UsageProblems.exception(
                    "SCHEMA_UNSUPPORTED",
                    "Unsupported UsageStore schema version: " + head.schemaVersion());
        }
    }

    /** Checks whether {@code t} is a {@link HarnessException} with code {@code STORE_CONFLICT}. */
    private static boolean isStoreConflict(Throwable t) {
        return t instanceof HarnessException he && "STORE_CONFLICT".equals(he.problem().code());
    }

    /** Unwraps completion/execution exception wrappers. */
    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while ((cur instanceof CompletionException || cur instanceof ExecutionException)
                && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    /** Internal holder pairing store append result and error. */
    private record AppendOutcome(StoreCommit commit, Throwable err) {}

    /** Trusted write-side facet implementing {@link UsageSink}. */
    private final class SinkFacet implements UsageSink {
        /** Creates the trusted sink facet. */
        private SinkFacet() {}

        /**
         * Validates, reduces, and durably records {@code observation} on this partition.
         *
         * @param observation trusted observation payload
         * @return stage completing with the {@link IngestResult}
         */
        @Override
        public CompletionStage<IngestResult> record(UsageObservation observation) {
            Validation.requireNonNull(observation, "observation");
            if (closed.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed"));
            }
            if (!recovered.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception(
                        "NOT_READY",
                        "UsageLedger.recover() must complete before recording observations"));
            }
            return serializeWrite(() -> recordWithRetry(observation, 0));
        }

        /**
         * Validates and durably appends a new authoritative correction revision.
         *
         * @param correction trusted correction payload
         * @return stage completing with the {@link CorrectionReceipt}
         */
        @Override
        public CompletionStage<CorrectionReceipt> correct(UsageCorrection correction) {
            Validation.requireNonNull(correction, "correction");
            if (closed.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed"));
            }
            if (!recovered.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception(
                        "NOT_READY",
                        "UsageLedger.recover() must complete before recording corrections"));
            }
            return serializeWrite(() -> correctWithRetry(correction, 0));
        }
    }

    /** Read-only query and watch facet implementing {@link UsageService}. */
    private final class ServiceFacet implements UsageService {
        /** Creates the read-only service facet. */
        private ServiceFacet() {}

        /**
         * Authorizes {@code caller} and delegates context capacity measurement to {@link UsageAccess}.
         *
         * @param query context capacity query
         * @param caller authenticated caller context
         * @return stage completing with the evaluated {@link ContextBudget}
         */
        @Override
        public CompletionStage<ContextBudget> context(ContextQuery query, CallContext caller) {
            Validation.requireNonNull(query, "query");
            Validation.requireNonNull(caller, "caller");
            if (closed.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed", caller));
            }
            UsageScope scope = new UsageScope(
                    query.sessionId(), Optional.empty(), Optional.empty(), caller.namespace());
            return UsageQueries.authorize(access, scope, false, caller)
                    .thenCompose(ignored -> access.context(query, caller));
        }

        /**
         * Resolves and authorizes the aggregated {@link CallUsage} for {@code id}.
         *
         * @param id logical model call identifier
         * @param caller authenticated caller context
         * @return stage completing with {@link CallUsage}
         */
        @Override
        public CompletionStage<CallUsage> call(ModelCallId id, CallContext caller) {
            Validation.requireNonNull(id, "id");
            Validation.requireNonNull(caller, "caller");
            if (closed.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed", caller));
            }
            return ensureCaughtUp().thenCompose(committed -> {
                UsageLedgerState.CallMetadata meta;
                synchronized (stateLock) {
                    meta = state.calls().get(id);
                }
                if (meta == null) {
                    UsageScope probe = new UsageScope(
                            new SessionId("unknown"), Optional.empty(), Optional.empty(), caller.namespace());
                    return UsageQueries.authorize(access, probe, false, caller).thenApply(ignored -> {
                        throw UsageProblems.exception("NOT_FOUND", "Model call not found", caller);
                    });
                }
                return UsageQueries.authorize(access, meta.scope(), false, caller).thenApply(ignored -> {
                    synchronized (stateLock) {
                        return UsageQueries.computeCallUsage(state, id, committed);
                    }
                });
            });
        }

        /**
         * Pages physical attempts for {@code id} at a fixed watermark with caller-bound cursors.
         *
         * @param id logical model call identifier
         * @param after exclusive pagination cursor or empty cursor
         * @param caller authenticated caller context
         * @return stage completing with a page of {@link AttemptUsage}
         */
        @Override
        public CompletionStage<Page<AttemptUsage>> attempts(ModelCallId id, Cursor after, CallContext caller) {
            Validation.requireNonNull(id, "id");
            Validation.requireNonNull(after, "after");
            Validation.requireNonNull(caller, "caller");
            if (closed.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed", caller));
            }
            Optional<UsageCodec.AttemptsCursorData> cursorData;
            try {
                cursorData = UsageCodec.decodeAttemptsCursor(after, partition, id, caller);
            } catch (RuntimeException e) {
                return CompletableFuture.failedFuture(e);
            }
            return ensureCaughtUp().thenCompose(committed -> {
                long watermark;
                if (cursorData.isPresent()) {
                    watermark = cursorData.get().watermark();
                    if (watermark > committed) {
                        return CompletableFuture.failedFuture(UsageProblems.exception(
                                "CURSOR_EXPIRED",
                                "Attempts cursor watermark exceeds committed head",
                                caller));
                    }
                } else {
                    watermark = committed;
                }
                UsageLedgerState.CallMetadata meta;
                synchronized (stateLock) {
                    meta = state.calls().get(id);
                }
                if (meta == null) {
                    UsageScope probe = new UsageScope(
                            new SessionId("unknown"), Optional.empty(), Optional.empty(), caller.namespace());
                    return UsageQueries.authorize(access, probe, false, caller).thenApply(ignored -> {
                        throw UsageProblems.exception("NOT_FOUND", "Model call not found", caller);
                    });
                }
                return UsageQueries.authorize(access, meta.scope(), false, caller).thenApply(ignored -> {
                    synchronized (stateLock) {
                        return UsageQueries.computeAttemptsPage(partition, state, id, cursorData, watermark, caller);
                    }
                });
            });
        }

        /**
         * Computes a watermark-consistent {@link UsageSummary} for {@code id} after authorizing all
         * participating run scopes.
         *
         * @param id run identifier
         * @param options rollup options
         * @param caller authenticated caller context
         * @return stage completing with {@link UsageSummary}
         */
        @Override
        public CompletionStage<UsageSummary> run(RunId id, RollupOptions options, CallContext caller) {
            Validation.requireNonNull(id, "id");
            Validation.requireNonNull(options, "options");
            Validation.requireNonNull(caller, "caller");
            if (closed.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed", caller));
            }
            return ensureCaughtUp().thenCompose(committed -> {
                long watermark;
                try {
                    watermark = UsageQueries.resolveWatermark(options.asOfSeq(), committed, caller);
                } catch (RuntimeException e) {
                    return CompletableFuture.failedFuture(e);
                }
                UsageQueries.AuthorizedSummary computed;
                synchronized (stateLock) {
                    UsageScope scope = UsageQueries.scopeForRun(state, id, caller);
                    computed = UsageQueries.computeSummary(state, scope, options, watermark);
                }
                return UsageQueries.authorizeAll(access, computed.requiredScopes(), caller)
                        .thenApply(ignored -> computed.summary());
            });
        }

        /**
         * Computes a watermark-consistent {@link UsageSummary} for session {@code id} after
         * authorizing the session and all participating run scopes.
         *
         * @param id session identifier
         * @param options rollup options
         * @param caller authenticated caller context
         * @return stage completing with {@link UsageSummary}
         */
        @Override
        public CompletionStage<UsageSummary> session(SessionId id, RollupOptions options, CallContext caller) {
            Validation.requireNonNull(id, "id");
            Validation.requireNonNull(options, "options");
            Validation.requireNonNull(caller, "caller");
            if (closed.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed", caller));
            }
            return ensureCaughtUp().thenCompose(committed -> {
                long watermark;
                try {
                    watermark = UsageQueries.resolveWatermark(options.asOfSeq(), committed, caller);
                } catch (RuntimeException e) {
                    return CompletableFuture.failedFuture(e);
                }
                UsageQueries.AuthorizedSummary computed;
                synchronized (stateLock) {
                    UsageScope scope = UsageQueries.scopeForSession(state, id, caller);
                    computed = UsageQueries.computeSummary(state, scope, options, watermark);
                }
                return UsageQueries.authorizeAll(access, computed.requiredScopes(), caller)
                        .thenApply(v -> computed.summary());
            });
        }

        /**
         * Computes a watermark-consistent grouped {@link UsageBreakdown} after authorizing all
         * participating scopes.
         *
         * @param filter scope, options, and grouping dimension
         * @param caller authenticated caller context
         * @return stage completing with {@link UsageBreakdown}
         */
        @Override
        public CompletionStage<UsageBreakdown> breakdown(UsageQuery filter, CallContext caller) {
            Validation.requireNonNull(filter, "filter");
            Validation.requireNonNull(caller, "caller");
            if (closed.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed", caller));
            }
            return UsageQueries.authorize(access, filter.scope(), false, caller)
                    .thenCompose(ignored -> ensureCaughtUp())
                    .thenCompose(committed -> {
                        long watermark;
                        try {
                            watermark = UsageQueries.resolveWatermark(filter.options().asOfSeq(), committed, caller);
                        } catch (RuntimeException e) {
                            return CompletableFuture.failedFuture(e);
                        }
                        UsageQueries.AuthorizedBreakdown computed;
                        synchronized (stateLock) {
                            computed = UsageQueries.computeBreakdown(state, filter, watermark);
                        }
                        return UsageQueries.authorizeAll(access, computed.requiredScopes(), caller)
                                .thenApply(v -> computed.breakdown());
                    });
        }

        /**
         * Returns a demand-driven publisher delivering authorized {@link UsageEvent} items strictly
         * after {@code after}.
         *
         * @param scope watched scope
         * @param after exclusive resume cursor or empty cursor
         * @param caller authenticated caller context
         * @return reactive publisher of usage events
         */
        @Override
        public Flow.Publisher<UsageEvent> watch(UsageScope scope, Cursor after, CallContext caller) {
            return publisher.watch(scope, after, caller);
        }

        /**
         * Authorizes auditor raw access and returns the non-expired {@link RawUsageRef} for {@code id}.
         *
         * @param id usage fact identifier
         * @param auditor authenticated auditor context
         * @return stage completing with {@link RawUsageRef}, or failing with {@code DENIED}, {@code NOT_FOUND}, or {@code GONE}
         */
        @Override
        public CompletionStage<RawUsageRef> raw(UsageFactId id, CallContext auditor) {
            Validation.requireNonNull(id, "id");
            Validation.requireNonNull(auditor, "auditor");
            if (closed.get()) {
                return CompletableFuture.failedFuture(UsageProblems.exception("CLOSED", "UsageLedger is closed", auditor));
            }
            return ensureCaughtUp().thenCompose(committed -> {
                UsageScope scope;
                synchronized (stateLock) {
                    scope = UsageQueries.scopeForRawLookup(state, id, auditor);
                }
                return UsageQueries.authorize(access, scope, true, auditor).thenApply(ignored -> {
                    synchronized (stateLock) {
                        return UsageQueries.resolveAuthorizedRaw(state, id, clock, auditor);
                    }
                });
            });
        }
    }
}
