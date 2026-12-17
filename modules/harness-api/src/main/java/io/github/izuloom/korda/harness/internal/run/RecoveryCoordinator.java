package io.github.izuloom.korda.harness.internal.run;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.CancelAck;
import io.github.izuloom.korda.harness.CancelRequest;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Durability;
import io.github.izuloom.korda.harness.EventHeader;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.ResumeDecision;
import io.github.izuloom.korda.harness.ResumeRequest;
import io.github.izuloom.korda.harness.ResumeStatus;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.RunState;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Selector;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.approval.ApprovalCoordinator;
import io.github.izuloom.korda.harness.internal.history.BranchService;
import io.github.izuloom.korda.harness.internal.store.CheckpointService;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Coordinates {@link io.github.izuloom.korda.harness.Runs#cancel} and
 * {@link io.github.izuloom.korda.harness.Runs#resume} transitions.
 *
 * <p>Cancellation transitions live runs without reopening terminal states, revokes unconsumed
 * approvals, and retains {@code pendingExecutions} for late reconciliation. Resume fails with
 * {@link ResumeStatus#RESUME_UNSUPPORTED} on {@link Durability#EPHEMERAL} stores and enforces
 * durable checkpoint verification and reconciliation checks before resuming.</p>
 */
public final class RecoveryCoordinator {
    private final RunStore store;
    private final BranchService branches;
    private final ApprovalCoordinator approvals;
    private final CheckpointService checkpoints;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;

    /**
     * Creates a {@link RecoveryCoordinator}.
     *
     * @param store borrowed run store
     * @param branches branch service
     * @param approvals approval coordinator
     * @param checkpoints checkpoint service
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     */
    public RecoveryCoordinator(
            RunStore store,
            BranchService branches,
            ApprovalCoordinator approvals,
            CheckpointService checkpoints,
            AgentDriver driver,
            Clock clock,
            String app) {
        this.store = Validation.requireNonNull(store, "store");
        this.branches = Validation.requireNonNull(branches, "branches");
        this.approvals = Validation.requireNonNull(approvals, "approvals");
        this.checkpoints = Validation.requireNonNull(checkpoints, "checkpoints");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
    }

    /**
     * Cancels a live run with CAS at {@code request.expectedRevision()}, revoking unconsumed approvals,
     * signaling the active channel, and preserving any unresolved {@code pendingExecutions}.
     *
     * @param id run identifier
     * @param request cancel specification
     * @param caller authenticated caller
     * @param activeChannel optional live channel for immediate cancellation signaling
     * @param completionFuture optional run completion future to resolve if transitioning directly to CANCELLED
     * @return stage resolving to {@link CancelAck}
     */
    public CompletionStage<CancelAck> cancel(
            RunId id,
            CancelRequest request,
            CallContext caller,
            Optional<DefaultRunChannel> activeChannel,
            Optional<CompletableFuture<RunSnapshot>> completionFuture) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(request, "request");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = Map.of(
                "runId", id.value(),
                "expectedRevision", Long.toString(request.expectedRevision()),
                "reason", request.reason());
        return ScopeChecks.authorize(driver, clock, "Runs.cancel", app, input, caller)
                .thenCompose(scope -> loadRunRow(scope, id, caller.traceId())
                        .thenCompose(opt -> {
                            if (opt.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Run not found", false, caller.traceId());
                            }
                            LoadedRun lr = opt.get();
                            StoreCodec.StoredRun stored = lr.stored();
                            RunSnapshot cur = stored.snapshot();
                            if (cur.revision() != request.expectedRevision()) {
                                return ScopeChecks.failedStage("CONFLICT", "Expected run revision mismatch", false, caller.traceId());
                            }
                            if (DefaultRunChannel.isTerminal(cur.state())) {
                                return CompletableFuture.completedFuture(
                                        new CancelAck(cur.state(), cur.revision(), cur.pendingExecutions()));
                            }

                            // Collect unresolved tool execution IDs so pendingExecutions stays truthful.
                            return collectPendingExecutions(scope, id, cur.pendingExecutions(), caller.traceId())
                                    .thenCompose(pending -> commitCancel(
                                            scope, lr, pending, activeChannel, completionFuture, caller.traceId()));
                        }));
    }

    /**
     * Evaluates a {@link ResumeRequest}: rejects ephemeral stores with {@link ResumeStatus#RESUME_UNSUPPORTED},
     * verifies suspended state, revision CAS, reconciliation cleanliness, and durable checkpoint integrity.
     *
     * @param request resume request
     * @param caller authenticated caller
     * @param resumeLauncher callback launching the resumed channel once claimed
     * @return stage resolving to {@link ResumeDecision}
     */
    public CompletionStage<ResumeDecision> resume(
            ResumeRequest request,
            CallContext caller,
            ResumeLauncher resumeLauncher) {
        Validation.requireNonNull(request, "request");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = Map.of(
                "runId", request.runId().value(),
                "checkpointId", request.checkpointId().value(),
                "expectedRevision", Long.toString(request.expectedRevision()));
        return ScopeChecks.authorize(driver, clock, "Runs.resume", app, input, caller)
                .thenCompose(scope -> {
                    if (store.durability() == Durability.EPHEMERAL) {
                        return CompletableFuture.completedFuture(new ResumeDecision(
                                ResumeStatus.RESUME_UNSUPPORTED,
                                0L,
                                Optional.of("Ephemeral RunStore does not support resume")));
                    }
                    return loadRunRow(scope, request.runId(), caller.traceId()).thenCompose(opt -> {
                        if (opt.isEmpty()) {
                            return ScopeChecks.failedStage("NOT_FOUND", "Run not found", false, caller.traceId());
                        }
                        LoadedRun lr = opt.get();
                        RunSnapshot snap = lr.stored().snapshot();
                        if (snap.revision() != request.expectedRevision()) {
                            return CompletableFuture.completedFuture(new ResumeDecision(
                                    ResumeStatus.CONFLICT,
                                    snap.revision(),
                                    Optional.of("Expected run revision mismatch")));
                        }
                        if (snap.state() != RunState.SUSPENDED) {
                            return CompletableFuture.completedFuture(new ResumeDecision(
                                    ResumeStatus.CONFLICT,
                                    snap.revision(),
                                    Optional.of("Run is not in SUSPENDED state")));
                        }
                        if (!snap.pendingExecutions().isEmpty()) {
                            return CompletableFuture.completedFuture(new ResumeDecision(
                                    ResumeStatus.RECONCILIATION_REQUIRED,
                                    snap.revision(),
                                    Optional.of("Pending executions must be reconciled before resume")));
                        }
                        if (!checkpoints.isEnabled()) {
                            return CompletableFuture.completedFuture(new ResumeDecision(
                                    ResumeStatus.RESUME_UNSUPPORTED,
                                    snap.revision(),
                                    Optional.of("Checkpoints port is not configured")));
                        }
                        return checkpoints.loadVerifiedForResume(request.checkpointId(), caller)
                                .handle((cp, err) -> {
                                    if (err != null || cp == null) {
                                        return null;
                                    }
                                    return cp;
                                })
                                .thenCompose(cp -> {
                                    if (cp == null) {
                                        return CompletableFuture.completedFuture(new ResumeDecision(
                                                ResumeStatus.RECONCILIATION_REQUIRED,
                                                snap.revision(),
                                                Optional.of("Checkpoint verification failed")));
                                    }
                                    if (!cp.runId().equals(request.runId())
                                            || !cp.branchId().equals(snap.branchId())
                                            || !cp.head().equals(snap.head())) {
                                        return CompletableFuture.completedFuture(new ResumeDecision(
                                                ResumeStatus.RECONCILIATION_REQUIRED,
                                                snap.revision(),
                                                Optional.of("Checkpoint binding mismatch")));
                                    }
                                    return resumeLauncher.launch(scope, lr, cp, caller);
                                });
                    });
                });
    }

    /**
     * Commits cancellation state transition, revokes unconsumed approvals, and signals the active channel.
     *
     * @param scope store scope
     * @param lr loaded run record
     * @param pendingExecutions preserved unresolved execution IDs
     * @param activeChannel optional live channel
     * @param completionFuture optional completion future
     * @param traceId safe correlation identifier
     * @return stage resolving to {@link CancelAck}
     */
    private CompletionStage<CancelAck> commitCancel(
            StoreScope scope,
            LoadedRun lr,
            List<String> pendingExecutions,
            Optional<DefaultRunChannel> activeChannel,
            Optional<CompletableFuture<RunSnapshot>> completionFuture,
            String traceId) {
        StoreCodec.StoredRun stored = lr.stored();
        RunSnapshot cur = stored.snapshot();
        boolean hasLiveChannel = activeChannel.isPresent() && !activeChannel.get().isClosed();
        RunState nextState = hasLiveChannel ? RunState.CANCEL_REQUESTED : RunState.CANCELLED;
        long nextRev = Math.addExact(cur.revision(), 1L);
        Instant now = clock.instant();

        return branches.loadBranch(scope, cur.branchId(), traceId).thenCompose(optBr -> {
            Map<RowKey, Long> expected = new LinkedHashMap<>();
            List<Row> writes = new ArrayList<>();
            List<RunEvent> events = new ArrayList<>();
            long nextSeq = Math.addExact(cur.lastSeq(), 1L);

            events.add(new RunEvent.RunStateChanged(
                    new EventHeader(StoreCodec.SCHEMA_VERSION, cur.id(), nextSeq,
                            "ev_" + Validation.randomId128(), now, traceId, Optional.empty(), new Cursor("")),
                    cur.state(), nextState, nextRev));

            if (nextState == RunState.CANCELLED && optBr.isPresent()) {
                BranchService.LoadedBranch lb = optBr.get();
                if (lb.stored().reservedRun().equals(Optional.of(cur.id()))) {
                    Branch b = lb.stored().branch();
                    RowKey brKey = new RowKey(Table.BRANCH, b.id().value());
                    expected.put(brKey, lb.rowRevision());
                    writes.add(new Row(brKey, Math.addExact(lb.rowRevision(), 1L), StoreCodec.SCHEMA_VERSION,
                            Optional.of(StoreCodec.encodeBranchRow(b, Optional.empty(), lb.stored().prefixDigest()))));
                }
            }

            RunSnapshot updatedSnap = new RunSnapshot(
                    cur.id(), cur.sessionId(), cur.branchId(), nextState,
                    nextRev, cur.head(), nextState == RunState.CANCELLED ? Math.addExact(nextSeq, 1L) : nextSeq,
                    cur.cursor(), List.of(), pendingExecutions,
                    cur.usageRevision(), cur.usageCompleteness(),
                    cur.problem(), cur.finalMessageId());

            if (nextState == RunState.CANCELLED) {
                events.add(new RunEvent.RunFinished(
                        new EventHeader(StoreCodec.SCHEMA_VERSION, cur.id(), updatedSnap.lastSeq(),
                                "ev_" + Validation.randomId128(), now, traceId, Optional.empty(), new Cursor("")),
                        updatedSnap));
            }

            StoreCodec.StoredRun nextStored = new StoreCodec.StoredRun(
                    updatedSnap, stored.request(), stored.modelCallsUsed(), stored.toolCallsUsed(),
                    stored.activeTools(), stored.outputBytesUsed(), stored.ownerEpoch(),
                    stored.effectiveDeadline(), stored.checkpointId(), stored.contextSnapshotId(), stored.grantRevision());
            RowKey runKey = new RowKey(Table.RUN, cur.id().value());
            expected.put(runKey, lr.rowRevision());
            writes.add(new Row(runKey, Math.addExact(lr.rowRevision(), 1L), StoreCodec.SCHEMA_VERSION,
                    Optional.of(StoreCodec.encodeRunRow(nextStored))));

            String mutId = "run_x_" + Validation.randomId128();
            String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
            Mutation mut = new Mutation(mutId, mutDigest, expected, Optional.empty(), writes, events);

            return store.transact(scope, mut).thenCompose(c -> {
                activeChannel.ifPresent(DefaultRunChannel::signalCancelled);
                if (nextState == RunState.CANCELLED) {
                    completionFuture.ifPresent(f -> f.complete(updatedSnap));
                }
                return approvals.revokeAllForRun(scope, cur.id(), traceId)
                        .handle((v, err) -> new CancelAck(nextState, nextRev, pendingExecutions));
            });
        });
    }

    /**
     * Loads a {@link Table#RUN} row and its store revision.
     *
     * @param scope authenticated store scope
     * @param id run identifier
     * @param traceId safe correlation identifier
     * @return stage resolving to loaded run or empty
     */
    public CompletionStage<Optional<LoadedRun>> loadRunRow(StoreScope scope, RunId id, String traceId) {
        Selector sel = new Selector(Table.RUN, id.value(), Optional.empty(), 0L, 1);
        return store.snapshot(scope, sel).thenApply(snap -> {
            for (Row row : snap.rows()) {
                if (row.key().key().equals(id.value()) && row.canonicalJson().isPresent()) {
                    return Optional.of(new LoadedRun(StoreCodec.decodeRunRow(row.canonicalJson().get(), traceId), row.revision()));
                }
            }
            return Optional.empty();
        });
    }

    /**
     * Merges already-tracked {@code pendingExecutions} with any durable {@code INTENT} or {@code UNRESOLVED}
     * tool rows for {@code runId}.
     *
     * @param scope store scope
     * @param runId run identifier
     * @param existing existing pending execution IDs
     * @param traceId correlation identifier
     * @return stage resolving to deduplicated pending execution IDs
     */
    private CompletionStage<List<String>> collectPendingExecutions(
            StoreScope scope,
            RunId runId,
            List<String> existing,
            String traceId) {
        Selector sel = new Selector(Table.TOOL, runId.value() + "/", Optional.empty(), 0L, ScopeChecks.MAX_PAGE_LIMIT);
        return store.snapshot(scope, sel).thenApply(snap -> {
            List<String> pending = new ArrayList<>(existing);
            for (Row row : snap.rows()) {
                if (row.canonicalJson().isEmpty()) {
                    continue;
                }
                StoreCodec.StoredTool st = StoreCodec.decodeToolRow(row.canonicalJson().get(), traceId);
                if ("INTENT".equals(st.phase()) || "UNRESOLVED".equals(st.phase())) {
                    String execId = st.toolCallId().value();
                    if (!pending.contains(execId)) {
                        pending.add(execId);
                    }
                }
            }
            return List.copyOf(pending);
        });
    }

    /** Loaded run record paired with its store row revision. */
    public record LoadedRun(StoreCodec.StoredRun stored, long rowRevision) {}

    /** Callback used by {@link RecoveryCoordinator} to claim lease and relaunch a resumed channel. */
    @FunctionalInterface
    public interface ResumeLauncher {
        /**
         * Claims the lease, transitions the run to {@code RUNNING}, and invokes {@code AgentDriver.drive}.
         *
         * @param scope authenticated store scope
         * @param run loaded suspended run
         * @param checkpoint verified checkpoint
         * @param caller authenticated caller
         * @return stage resolving to {@link ResumeDecision}
         */
        CompletionStage<ResumeDecision> launch(
                StoreScope scope,
                LoadedRun run,
                io.github.izuloom.korda.harness.Checkpoint checkpoint,
                CallContext caller);
    }
}
