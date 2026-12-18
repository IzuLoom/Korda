package io.github.izuloom.korda.harness.internal.run;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.CancelAck;
import io.github.izuloom.korda.harness.CancelRequest;
import io.github.izuloom.korda.harness.Checkpoint;
import io.github.izuloom.korda.harness.Commit;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.EventHeader;
import io.github.izuloom.korda.harness.HarnessState;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.ResumeDecision;
import io.github.izuloom.korda.harness.ResumeRequest;
import io.github.izuloom.korda.harness.ResumeStatus;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunHandle;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.RunState;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Runs;
import io.github.izuloom.korda.harness.Selector;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.TraceLink;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.context.ContextComposer;
import io.github.izuloom.korda.harness.internal.data.MemoryService;
import io.github.izuloom.korda.harness.internal.data.SkillProjection;
import io.github.izuloom.korda.harness.internal.event.RunPublisher;
import io.github.izuloom.korda.harness.internal.event.TraceProjection;
import io.github.izuloom.korda.harness.internal.history.BranchService;
import io.github.izuloom.korda.harness.internal.history.SessionService;
import io.github.izuloom.korda.harness.internal.store.CheckpointService;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import io.github.izuloom.korda.harness.internal.tool.ToolDispatcher;
import io.github.izuloom.korda.harness.usage.Coverage;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;

/**
 * {@link Runs} coordinator managing idempotent admission, atomic branch head reservation,
 * lease claim and driver dispatch, run observation, cancellation, recovery, and drain reporting.
 */
public final class RunCoordinator implements Runs {
    private static final Duration REPLAY_WINDOW = Duration.ofHours(24);

    private final RunStore store;
    private final SessionService sessions;
    private final BranchService branches;
    private final ContextComposer contexts;
    private final SkillProjection skills;
    private final MemoryService memories;
    private final CheckpointService checkpoints;
    private final ToolDispatcher toolDispatcher;
    private final RecoveryCoordinator recovery;
    private final TraceProjection traces;
    private final AgentDriver driver;
    private final Clock clock;
    private final Executor worker;
    private final String app;
    private final ScopeChecks.CursorRegistry cursors;
    private final String workerOwnerId = "wrk_" + Validation.randomId128();

    private final ConcurrentHashMap<RunId, DefaultRunChannel> activeChannels = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RunId, CompletableFuture<RunSnapshot>> completions = new ConcurrentHashMap<>();
    private final Set<RunId> closedRuns = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, StoreScope> touchedScopes = new ConcurrentHashMap<>();
    private final DefaultRunChannel.RunStorePort storePort;

    private volatile HarnessLifecycle lifecycle;

    /**
     * Creates a {@link RunCoordinator}.
     *
     * @param store borrowed run store
     * @param sessions session service
     * @param branches branch service
     * @param contexts context composer
     * @param skills skill projection
     * @param memories memory service
     * @param checkpoints checkpoint service
     * @param toolDispatcher tool dispatcher
     * @param recovery recovery coordinator
     * @param traces trace projection
     * @param driver trusted agent driver
     * @param clock borrowed UTC clock
     * @param worker borrowed executor
     * @param app configured application identifier
     * @param cursors scoped cursor registry
     */
    public RunCoordinator(
            RunStore store,
            SessionService sessions,
            BranchService branches,
            ContextComposer contexts,
            SkillProjection skills,
            MemoryService memories,
            CheckpointService checkpoints,
            ToolDispatcher toolDispatcher,
            RecoveryCoordinator recovery,
            TraceProjection traces,
            AgentDriver driver,
            Clock clock,
            Executor worker,
            String app,
            ScopeChecks.CursorRegistry cursors) {
        this.store = Validation.requireNonNull(store, "store");
        this.sessions = Validation.requireNonNull(sessions, "sessions");
        this.branches = Validation.requireNonNull(branches, "branches");
        this.contexts = Validation.requireNonNull(contexts, "contexts");
        this.skills = Validation.requireNonNull(skills, "skills");
        this.memories = Validation.requireNonNull(memories, "memories");
        this.checkpoints = Validation.requireNonNull(checkpoints, "checkpoints");
        this.toolDispatcher = Validation.requireNonNull(toolDispatcher, "toolDispatcher");
        this.recovery = Validation.requireNonNull(recovery, "recovery");
        this.traces = Validation.requireNonNull(traces, "traces");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.worker = Validation.requireNonNull(worker, "worker");
        this.app = Validation.requireNonBlank(app, "app");
        this.cursors = Validation.requireNonNull(cursors, "cursors");
        this.storePort = new StorePortImpl(store);
    }

    /**
     * Attaches the owning {@link HarnessLifecycle} so submissions are gated on {@code READY}.
     *
     * @param lifecycle harness lifecycle coordinator
     */
    public void attachLifecycle(HarnessLifecycle lifecycle) {
        this.lifecycle = Validation.requireNonNull(lifecycle, "lifecycle");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<RunHandle> submit(RunRequest request, CallContext caller) {
        Validation.requireNonNull(request, "request");
        Validation.requireNonNull(caller, "caller");
        HarnessLifecycle lc = this.lifecycle;
        if (lc != null) {
            try {
                lc.requireReady(caller.traceId());
            } catch (RuntimeException e) {
                return CompletableFuture.failedFuture(e);
            }
        }
        return ScopeChecks.authorize(
                        driver, clock, "Runs.submit", app, StoreCodec.encodeRunRequest(request), caller)
                .thenCompose(scope -> {
                    touchedScopes.put(ScopeChecks.partitionDigest(scope), scope);
                    String requestDigest = StoreCodec.computeRunRequestDigest(caller, app, request);
                    RowKey reqKey = requestRowKey(request, caller);

                    // Step 1: Idempotency lookup BEFORE head check or context expiry!
                    return storePort.readSingleRow(scope, reqKey).thenCompose(optReqRow -> {
                        if (optReqRow.isPresent() && optReqRow.get().canonicalJson().isPresent()) {
                            return handleExistingRequest(
                                    scope, optReqRow.get().canonicalJson().get(), requestDigest, caller);
                        }
                        return admitNewRun(scope, request, caller, reqKey, requestDigest);
                    });
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<RunSnapshot> get(RunId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(driver, clock, "Runs.get", app, Map.of("runId", id.value()), caller)
                .thenCompose(scope -> recovery.loadRunRow(scope, id, caller.traceId()))
                .thenApply(opt -> {
                    if (opt.isEmpty()) {
                        throw ScopeChecks.exception("NOT_FOUND", "Run not found", false, caller.traceId());
                    }
                    RunSnapshot snap = opt.get().stored().snapshot();
                    String p = ScopeChecks.partitionDigest(ScopeChecks.scopeFor(caller, app));
                    Cursor freshCursor = cursors.issue(
                            p, RunPublisher.cursorCollection(id), caller.grantRevision(),
                            RunPublisher.cursorFilterDigest(id), 0L, "", snap.lastSeq(), null);
                    return new RunSnapshot(
                            snap.id(), snap.sessionId(), snap.branchId(), snap.state(), snap.revision(),
                            snap.head(), snap.lastSeq(), freshCursor, snap.activeApprovalIds(),
                            snap.pendingExecutions(), snap.usageRevision(), snap.usageCompleteness(),
                            snap.problem(), snap.finalMessageId());
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Flow.Publisher<RunEvent> watch(RunId id, Cursor after, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(after, "after");
        Validation.requireNonNull(caller, "caller");
        return new RunPublisher(store, driver, clock, worker, app, cursors, id, after, caller);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<CancelAck> cancel(RunId id, CancelRequest request, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(request, "request");
        Validation.requireNonNull(caller, "caller");
        return recovery.cancel(
                id, request, caller,
                Optional.ofNullable(activeChannels.get(id)),
                Optional.ofNullable(completions.get(id)));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ResumeDecision> resume(ResumeRequest request, CallContext caller) {
        Validation.requireNonNull(request, "request");
        Validation.requireNonNull(caller, "caller");
        return recovery.resume(request, caller, this::launchResumedRun);
    }

    /**
     * Produces a snapshot of active runs, closed runs, pending executions, and touched partitions for drain.
     *
     * @return current {@link HarnessLifecycle.DrainSnapshot}
     */
    public HarnessLifecycle.DrainSnapshot drainSnapshot() {
        List<RunId> closedList = new ArrayList<>(closedRuns);
        List<RunId> pendingList = new ArrayList<>();
        for (Map.Entry<RunId, DefaultRunChannel> e : activeChannels.entrySet()) {
            if (!e.getValue().isClosed()) {
                pendingList.add(e.getKey());
            }
        }
        return new HarnessLifecycle.DrainSnapshot(
                List.copyOf(closedList),
                List.copyOf(pendingList),
                List.of(),
                List.copyOf(touchedScopes.values()));
    }

    /**
     * Handles an idempotent replay of a previously committed {@link Table#REQUEST} row.
     *
     * @param scope store scope
     * @param reqJson stored request row JSON
     * @param incomingDigest computed request digest
     * @param caller authenticated caller
     * @return stage resolving to the original {@link RunHandle} or failing with {@code IDEMPOTENCY_CONFLICT}
     */
    private CompletionStage<RunHandle> handleExistingRequest(
            StoreScope scope,
            String reqJson,
            String incomingDigest,
            CallContext caller) {
        StoreCodec.StoredRequest sr = StoreCodec.decodeRequestRow(reqJson, caller.traceId());
        if (!sr.requestDigest().equals(incomingDigest)) {
            return ScopeChecks.failedStage(
                    "IDEMPOTENCY_CONFLICT",
                    "Idempotency key reused with a different request or scope digest",
                    false,
                    caller.traceId());
        }
        CompletableFuture<RunSnapshot> comp = completions.computeIfAbsent(sr.runId(), id -> {
            CompletableFuture<RunSnapshot> f = new CompletableFuture<>();
            recovery.loadRunRow(scope, id, caller.traceId()).whenComplete((opt, err) -> {
                if (opt != null && opt.isPresent() && DefaultRunChannel.isTerminal(opt.get().stored().snapshot().state())) {
                    f.complete(opt.get().stored().snapshot());
                }
            });
            return f;
        });
        return CompletableFuture.completedFuture(new DefaultRunHandle(sr.runId(), caller, this, comp));
    }

    /**
     * Validates session, branch head, and executable context, then atomically admits the run
     * with an absent lease, claims epoch 0 -> 1, and invokes {@link AgentDriver#drive} once.
     *
     * @param scope store scope
     * @param request run request
     * @param caller authenticated caller
     * @param reqKey idempotency row key
     * @param requestDigest canonical request digest
     * @return stage resolving to {@link RunHandle}
     */
    private CompletionStage<RunHandle> admitNewRun(
            StoreScope scope,
            RunRequest request,
            CallContext caller,
            RowKey reqKey,
            String requestDigest) {
        return sessions.requireActiveSession(scope, request.sessionId(), caller.traceId())
                .thenCompose(ls -> contexts.resolveForRun(scope, request, caller))
                .thenCompose(resolvedCtx -> branches.loadBranch(scope, request.branchId(), caller.traceId())
                        .thenCompose(optBr -> {
                            if (optBr.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Branch not found", false, caller.traceId());
                            }
                            BranchService.LoadedBranch lb = optBr.get();
                            Branch br = lb.stored().branch();
                            if (!br.sessionId().equals(request.sessionId())) {
                                return ScopeChecks.failedStage("DENIED", "Branch does not belong to session", false, caller.traceId());
                            }
                            if (br.head().messageId().isEmpty()
                                    || !br.head().messageId().get().equals(request.inputMessageId())
                                    || !br.head().equals(request.expectedHead())) {
                                return storePort.readSingleRow(scope, reqKey).thenCompose(reread -> {
                                    if (reread.isPresent() && reread.get().canonicalJson().isPresent()) {
                                        return handleExistingRequest(
                                                scope, reread.get().canonicalJson().get(), requestDigest, caller);
                                    }
                                    return ScopeChecks.failedStage(
                                            "HEAD_CONFLICT", "Branch head does not match expectedHead or inputMessageId",
                                            false, caller.traceId());
                                });
                            }
                            if (lb.stored().reservedRun().isPresent()) {
                                return storePort.readSingleRow(scope, reqKey).thenCompose(reread -> {
                                    if (reread.isPresent() && reread.get().canonicalJson().isPresent()) {
                                        return handleExistingRequest(
                                                scope, reread.get().canonicalJson().get(), requestDigest, caller);
                                    }
                                    return ScopeChecks.failedStage(
                                            "HEAD_CONFLICT", "Branch head is already reserved by another run",
                                            false, caller.traceId());
                                });
                            }

                            Instant now = clock.instant();
                            Instant effectiveDeadline = earliestInstant(
                                    caller.deadline(), request.deadline(), now.plus(request.limits().timeout()));
                            if (!now.isBefore(effectiveDeadline)) {
                                return ScopeChecks.failedStage("DEADLINE_EXCEEDED", "Effective run deadline expired", false, caller.traceId());
                            }

                            RunId runId = new RunId("run_" + Validation.randomId128());
                            RunSnapshot acceptedSnap = new RunSnapshot(
                                    runId,
                                    request.sessionId(),
                                    request.branchId(),
                                    RunState.ACCEPTED,
                                    1L,
                                    br.head(),
                                    1L,
                                    new Cursor(""),
                                    List.of(),
                                    List.of(),
                                    0L,
                                    Coverage.UNKNOWN,
                                    Optional.empty(),
                                    Optional.empty());
                            StoreCodec.StoredRun storedRun = new StoreCodec.StoredRun(
                                    acceptedSnap, request, 0, 0, 0, 0L, 0L,
                                    effectiveDeadline, Optional.empty(),
                                    Optional.of(resolvedCtx.snapshot().id()), caller.grantRevision());

                            RowKey brKey = new RowKey(Table.BRANCH, br.id().value());
                            RowKey runKey = new RowKey(Table.RUN, runId.value());
                            Map<RowKey, Long> expected = new LinkedHashMap<>();
                            expected.put(reqKey, 0L);
                            expected.put(brKey, lb.rowRevision());
                            expected.put(runKey, 0L);

                            List<Row> writes = List.of(
                                    new Row(reqKey, 1L, StoreCodec.SCHEMA_VERSION,
                                            Optional.of(StoreCodec.encodeRequestRow(
                                                    requestDigest, runId, Optional.empty(), now.plus(REPLAY_WINDOW)))),
                                    new Row(brKey, Math.addExact(lb.rowRevision(), 1L), StoreCodec.SCHEMA_VERSION,
                                            Optional.of(StoreCodec.encodeBranchRow(
                                                    br, Optional.of(runId), lb.stored().prefixDigest()))),
                                    new Row(runKey, 1L, StoreCodec.SCHEMA_VERSION,
                                            Optional.of(StoreCodec.encodeRunRow(storedRun))));

                            RunEvent acceptedEv = new RunEvent.RunAccepted(
                                    new EventHeader(StoreCodec.SCHEMA_VERSION, runId, 1L,
                                            "ev_" + Validation.randomId128(), now, caller.traceId(),
                                            Optional.empty(), new Cursor("")),
                                    request.sessionId(),
                                    request.branchId(),
                                    1L);
                            List<RunEvent> events = List.of(acceptedEv);
                            String mutId = "run_a_" + Validation.randomId128();
                            String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
                            Mutation admissionMut = new Mutation(mutId, mutDigest, expected, Optional.empty(), writes, events);

                            return store.transact(scope, admissionMut).handle((commit, err) -> {
                                if (err != null) {
                                    Throwable cause = ScopeChecks.unwrap(err);
                                    if (cause instanceof io.github.izuloom.korda.harness.HarnessException he
                                            && "CONFLICT".equals(he.problem().code())) {
                                        return null;
                                    }
                                    if (cause instanceof RuntimeException re) {
                                        throw re;
                                    }
                                    throw ScopeChecks.exception("INTERNAL", "Run admission failed", false, caller.traceId());
                                }
                                return commit;
                            }).thenCompose(commit -> {
                                if (commit == null) {
                                    // CAS lost: distinguish same-key race (idempotent attach or IDEMPOTENCY_CONFLICT)
                                    // from competing-key race (HEAD_CONFLICT).
                                    return storePort.readSingleRow(scope, reqKey).thenCompose(reread -> {
                                        if (reread.isPresent() && reread.get().canonicalJson().isPresent()) {
                                            return handleExistingRequest(
                                                    scope, reread.get().canonicalJson().get(), requestDigest, caller);
                                        }
                                        return ScopeChecks.failedStage(
                                                "HEAD_CONFLICT", "Competing run reserved branch head",
                                                false, caller.traceId());
                                    });
                                }
                                return claimAndLaunch(
                                        scope, runId, request, caller, resolvedCtx, acceptedSnap,
                                        1L, effectiveDeadline, Optional.empty());
                            });
                        }));
    }

    /**
     * Claims the writer lease from epoch 0, transitions to {@code RUNNING}, registers the channel,
     * and dispatches {@link AgentDriver#drive} exactly once asynchronously.
     *
     * @param scope store scope
     * @param runId run identifier
     * @param request run request
     * @param caller authenticated caller
     * @param resolvedCtx bound executable context and history
     * @param acceptedSnap accepted snapshot
     * @param runRowRev current RUN row revision
     * @param effectiveDeadline effective deadline
     * @param resumeCheckpoint optional checkpoint for resume
     * @return stage resolving to {@link RunHandle}
     */
    private CompletionStage<RunHandle> claimAndLaunch(
            StoreScope scope,
            RunId runId,
            RunRequest request,
            CallContext caller,
            ContextComposer.ResolvedRunContext resolvedCtx,
            RunSnapshot acceptedSnap,
            long runRowRev,
            Instant effectiveDeadline,
            Optional<Checkpoint> resumeCheckpoint) {
        CompletableFuture<RunSnapshot> completionFuture =
                completions.computeIfAbsent(runId, k -> new CompletableFuture<>());

        return store.claim(scope, runId, workerOwnerId, 0L).thenCompose(lease -> {
            Instant now = clock.instant();
            long revBuilding = Math.addExact(acceptedSnap.revision(), 1L);
            long revRunning = Math.addExact(revBuilding, 1L);
            long seqBuilding = Math.addExact(acceptedSnap.lastSeq(), 1L);
            long seqContext = Math.addExact(seqBuilding, 1L);
            long seqRunning = Math.addExact(seqContext, 1L);

            RunSnapshot runningSnap = new RunSnapshot(
                    runId, request.sessionId(), request.branchId(), RunState.RUNNING,
                    revRunning, acceptedSnap.head(), seqRunning, acceptedSnap.cursor(),
                    List.of(), List.of(), 0L, Coverage.UNKNOWN, Optional.empty(), Optional.empty());
            StoreCodec.StoredRun runningStored = new StoreCodec.StoredRun(
                    runningSnap, request, 0, 0, 0, 0L, lease.epoch(),
                    effectiveDeadline, Optional.empty(),
                    Optional.of(resolvedCtx.snapshot().id()), caller.grantRevision());

            RowKey runKey = new RowKey(Table.RUN, runId.value());
            long nextRowRev = Math.addExact(runRowRev, 1L);
            Map<RowKey, Long> expected = Map.of(runKey, runRowRev);
            List<Row> writes = List.of(new Row(
                    runKey, nextRowRev, StoreCodec.SCHEMA_VERSION,
                    Optional.of(StoreCodec.encodeRunRow(runningStored))));
            List<RunEvent> events = List.of(
                    new RunEvent.RunStateChanged(
                            new EventHeader(StoreCodec.SCHEMA_VERSION, runId, seqBuilding,
                                    "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                            RunState.ACCEPTED, RunState.BUILDING_CONTEXT, revBuilding),
                    new RunEvent.ContextPrepared(
                            new EventHeader(StoreCodec.SCHEMA_VERSION, runId, seqContext,
                                    "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                            resolvedCtx.snapshot().id(), resolvedCtx.snapshot().requestDigest()),
                    new RunEvent.RunStateChanged(
                            new EventHeader(StoreCodec.SCHEMA_VERSION, runId, seqRunning,
                                    "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                            RunState.BUILDING_CONTEXT, RunState.RUNNING, revRunning));
            String mutId = "run_r_" + Validation.randomId128();
            String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
            Mutation mut = new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, events);

            return store.transact(scope, mut).thenApply(commit -> {
                DefaultRunChannel channel = new DefaultRunChannel(
                        scope, runId, request, caller, resolvedCtx.snapshot(), resolvedCtx.history(),
                        lease, runningSnap, nextRowRev, effectiveDeadline, completionFuture,
                        storePort, branches, skills, memories, checkpoints, toolDispatcher,
                        driver, clock, app);
                activeChannels.put(runId, channel);
                completionFuture.whenComplete((snap, err) -> {
                    activeChannels.remove(runId, channel);
                    closedRuns.add(runId);
                    traces.recordSpan(
                            scope,
                            "run.execute",
                            new TraceLink(request.sessionId(), runId, Optional.empty(), Optional.empty(), Optional.empty()),
                            now,
                            Optional.of(clock.instant()),
                            Optional.of(snap != null ? snap.state().name() : "FAILED"),
                            Map.of("revision", snap != null ? snap.revision() : 0L));
                });

                dispatchDriver(channel, resumeCheckpoint);
                return (RunHandle) new DefaultRunHandle(runId, caller, this, completionFuture);
            });
        });
    }

    /**
     * Launches a qualified durable resume by claiming the lease, transitioning {@code SUSPENDED -> RUNNING},
     * and invoking {@link AgentDriver#drive} with {@code Optional.of(checkpoint)}.
     *
     * @param scope authenticated store scope
     * @param lr loaded suspended run
     * @param checkpoint verified checkpoint
     * @param caller authenticated caller
     * @return stage resolving to {@link ResumeDecision}
     */
    private CompletionStage<ResumeDecision> launchResumedRun(
            StoreScope scope,
            RecoveryCoordinator.LoadedRun lr,
            Checkpoint checkpoint,
            CallContext caller) {
        RunSnapshot snap = lr.stored().snapshot();
        RunId runId = snap.id();
        return store.currentLease(scope, runId).thenCompose(optLease -> {
            long expectedEpoch = optLease.map(Lease::epoch).orElse(0L);
            return store.claim(scope, runId, workerOwnerId, expectedEpoch).handle((lease, err) -> {
                if (err != null) {
                    return (Lease) null;
                }
                return lease;
            }).thenCompose(lease -> {
                if (lease == null) {
                    return CompletableFuture.completedFuture(new ResumeDecision(
                            ResumeStatus.CONFLICT, snap.revision(), Optional.of("Unable to claim exclusive lease")));
                }
                return contexts.resolveForRun(scope, lr.stored().request(), caller).thenCompose(resolvedCtx -> {
                    Instant now = clock.instant();
                    long nextRev = Math.addExact(snap.revision(), 1L);
                    long nextSeq = Math.addExact(snap.lastSeq(), 1L);
                    RunSnapshot runningSnap = new RunSnapshot(
                            runId, snap.sessionId(), snap.branchId(), RunState.RUNNING,
                            nextRev, snap.head(), nextSeq, snap.cursor(),
                            snap.activeApprovalIds(), snap.pendingExecutions(),
                            snap.usageRevision(), snap.usageCompleteness(),
                            Optional.empty(), Optional.empty());
                    StoreCodec.StoredRun nextStored = new StoreCodec.StoredRun(
                            runningSnap, lr.stored().request(), lr.stored().modelCallsUsed(),
                            lr.stored().toolCallsUsed(), 0, lr.stored().outputBytesUsed(),
                            lease.epoch(), lr.stored().effectiveDeadline(), Optional.of(checkpoint.id()),
                            Optional.of(resolvedCtx.snapshot().id()), caller.grantRevision());
                    RowKey runKey = new RowKey(Table.RUN, runId.value());
                    long nextRowRev = Math.addExact(lr.rowRevision(), 1L);
                    Map<RowKey, Long> expected = Map.of(runKey, lr.rowRevision());
                    List<Row> writes = List.of(new Row(
                            runKey, nextRowRev, StoreCodec.SCHEMA_VERSION,
                            Optional.of(StoreCodec.encodeRunRow(nextStored))));
                    List<RunEvent> events = List.of(new RunEvent.RunStateChanged(
                            new EventHeader(StoreCodec.SCHEMA_VERSION, runId, nextSeq,
                                    "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                            RunState.SUSPENDED, RunState.RUNNING, nextRev));
                    String mutId = "run_res_" + Validation.randomId128();
                    String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
                    return store.transact(scope, new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, events))
                            .thenApply(commit -> {
                                CompletableFuture<RunSnapshot> comp =
                                        completions.computeIfAbsent(runId, k -> new CompletableFuture<>());
                                DefaultRunChannel channel = new DefaultRunChannel(
                                        scope, runId, lr.stored().request(), caller,
                                        resolvedCtx.snapshot(), resolvedCtx.history(),
                                        lease, runningSnap, nextRowRev, lr.stored().effectiveDeadline(),
                                        comp, storePort, branches, skills, memories, checkpoints,
                                        toolDispatcher, driver, clock, app);
                                activeChannels.put(runId, channel);
                                dispatchDriver(channel, Optional.of(checkpoint));
                                return new ResumeDecision(ResumeStatus.RESUMED, nextRev, Optional.empty());
                            });
                });
            });
        });
    }

    /**
     * Dispatches {@link AgentDriver#drive} once on {@code worker} and enforces {@code DRIVER_INCOMPLETE}
     * if {@code drive} completes normally without closing the channel via {@code finish} or {@code suspend}.
     *
     * @param channel bound run channel
     * @param resumeCheckpoint optional checkpoint
     */
    private void dispatchDriver(DefaultRunChannel channel, Optional<Checkpoint> resumeCheckpoint) {
        channel.monitorOwnership(store, () -> lifecycle == null || lifecycle.state() == HarnessState.READY);
        worker.execute(() -> {
            if (channel.isClosed()) {
                return;
            }
            CompletionStage<Void> driveStage;
            try {
                driveStage = driver.drive(channel, resumeCheckpoint);
            } catch (RuntimeException e) {
                channel.failFromDriver(e);
                return;
            }
            if (driveStage == null) {
                channel.failDriverIncomplete();
                return;
            }
            driveStage.whenComplete((v, err) -> {
                if (err != null) {
                    if (!channel.isClosed()) {
                        channel.failFromDriver(err);
                    }
                } else if (!channel.isClosed()) {
                    channel.failDriverIncomplete();
                }
            });
        });
    }

    /**
     * Builds the idempotency {@link RowKey} in {@link Table#REQUEST} by hashing {@code caller.idempotencyKey()}.
     *
     * @param request run request
     * @param caller authenticated caller
     * @return request table row key
     */
    private static RowKey requestRowKey(RunRequest request, CallContext caller) {
        String keyHash = Validation.sha256Hex(caller.idempotencyKey());
        return new RowKey(Table.REQUEST, request.sessionId().value() + "/" + keyHash);
    }

    /**
     * Returns the earliest of three UTC instants.
     *
     * @param a first instant
     * @param b second instant
     * @param c third instant
     * @return minimum instant
     */
    private static Instant earliestInstant(Instant a, Instant b, Instant c) {
        Instant min = a.isBefore(b) ? a : b;
        return c.isBefore(min) ? c : min;
    }

    /** {@link DefaultRunChannel.RunStorePort} backed directly by {@link RunStore}. */
    private static final class StorePortImpl implements DefaultRunChannel.RunStorePort {
        private final RunStore store;

        /**
         * Wraps {@code store}.
         *
         * @param store borrowed run store
         */
        private StorePortImpl(RunStore store) {
            this.store = store;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public CompletionStage<Optional<Row>> readSingleRow(StoreScope scope, RowKey key) {
            Selector sel = new Selector(key.table(), key.key(), Optional.empty(), 0L, 1);
            return store.snapshot(scope, sel).thenApply(snap -> {
                for (Row r : snap.rows()) {
                    if (r.key().equals(key)) {
                        return Optional.of(r);
                    }
                }
                return Optional.empty();
            });
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public CompletionStage<Commit> transact(StoreScope scope, Mutation mutation) {
            return store.transact(scope, mutation);
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public CompletionStage<Optional<Commit>> proof(StoreScope scope, String mutationId) {
            return store.proof(scope, mutationId);
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public CompletionStage<Optional<Lease>> currentLease(StoreScope scope, RunId runId) {
            return store.currentLease(scope, runId);
        }
    }
}
