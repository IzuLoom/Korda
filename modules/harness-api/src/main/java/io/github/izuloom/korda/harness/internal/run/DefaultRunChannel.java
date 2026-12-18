package io.github.izuloom.korda.harness.internal.run;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.ApprovalId;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.CheckpointId;
import io.github.izuloom.korda.harness.Commit;
import io.github.izuloom.korda.harness.ContextSnapshot;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.DecisionReceipt;
import io.github.izuloom.korda.harness.EventHeader;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.Memory;
import io.github.izuloom.korda.harness.MemoryId;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageDraft;
import io.github.izuloom.korda.harness.MessageId;
import io.github.izuloom.korda.harness.MessageStatus;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunChannel;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunLimits;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.RunState;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.SkillSelection;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.ToolCall;
import io.github.izuloom.korda.harness.ToolCallId;
import io.github.izuloom.korda.harness.ToolGate;
import io.github.izuloom.korda.harness.ToolResult;
import io.github.izuloom.korda.harness.ToolStatus;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.data.MemoryService;
import io.github.izuloom.korda.harness.internal.data.SkillProjection;
import io.github.izuloom.korda.harness.internal.history.BranchService;
import io.github.izuloom.korda.harness.internal.store.CheckpointService;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import io.github.izuloom.korda.harness.internal.tool.ToolDispatcher;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/**
 * Serialized {@link RunChannel} bound to one admitted run, one active writer {@link Lease},
 * and one immutable {@link ContextSnapshot}.
 *
 * <p>Enforces lease fencing, resource limits ({@code maxModelCalls}, {@code maxToolCalls},
 * {@code maxParallelTools}, {@code outputBytes}, deadline), deterministic source event projection
 * with lost-ACK proof recovery, and single-commit terminal or suspended transitions.</p>
 */
public final class DefaultRunChannel implements RunChannel {
    private final StoreScope scope;
    private final RunId runId;
    private final RunRequest request;
    private final CallContext caller;
    private final ContextSnapshot context;
    private final List<Message> history;
    private final RunStorePort storePort;
    private final BranchService branches;
    private final SkillProjection skills;
    private final MemoryService memories;
    private final CheckpointService checkpoints;
    private final ToolDispatcher toolDispatcher;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;
    private final Instant effectiveDeadline;
    private final long deadlineNanos;
    private final CompletableFuture<Void> cancelledFuture = new CompletableFuture<>();
    private final CompletableFuture<RunSnapshot> completionFuture;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean fenced = new AtomicBoolean(false);
    private final AtomicLong seqCounter;
    private final AtomicInteger modelCallsUsed;
    private final AtomicInteger toolCallsUsed;
    private final AtomicInteger activeTools = new AtomicInteger(0);
    private final AtomicLong outputBytesUsed;
    private final Set<ModelCallId> reservedModelCalls = ConcurrentHashMap.newKeySet();
    private final Map<String, Mutation> frozenProjections = new ConcurrentHashMap<>();
    private final Object stateLock = new Object();
    private final Object eventWriteLock = new Object();
    private CompletableFuture<Void> eventWriteTail = CompletableFuture.completedFuture(null);

    private volatile Lease currentLease;
    private volatile long runRowRevision;
    private volatile RunSnapshot latestSnapshot;

    /**
     * Creates a {@link DefaultRunChannel} bound to an admitted run and active lease.
     *
     * @param scope authenticated store scope
     * @param runId run identifier
     * @param request immutable run request
     * @param caller authenticated caller
     * @param context bound executable context snapshot
     * @param history bound chronological history with current input last
     * @param initialLease claimed writer lease
     * @param initialSnapshot initial run snapshot
     * @param initialRowRevision initial RUN row revision
     * @param effectiveDeadline earliest UTC deadline
     * @param completionFuture future completed when this run reaches a terminal state
     * @param storePort store access bridge
     * @param branches branch service
     * @param skills skill projection service
     * @param memories memory service
     * @param checkpoints checkpoint service
     * @param toolDispatcher tool dispatcher
     * @param driver trusted agent driver
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     */
    public DefaultRunChannel(
            StoreScope scope,
            RunId runId,
            RunRequest request,
            CallContext caller,
            ContextSnapshot context,
            List<Message> history,
            Lease initialLease,
            RunSnapshot initialSnapshot,
            long initialRowRevision,
            Instant effectiveDeadline,
            CompletableFuture<RunSnapshot> completionFuture,
            RunStorePort storePort,
            BranchService branches,
            SkillProjection skills,
            MemoryService memories,
            CheckpointService checkpoints,
            ToolDispatcher toolDispatcher,
            AgentDriver driver,
            Clock clock,
            String app) {
        this.scope = Validation.requireNonNull(scope, "scope");
        this.runId = Validation.requireNonNull(runId, "runId");
        this.request = Validation.requireNonNull(request, "request");
        this.caller = Validation.requireNonNull(caller, "caller");
        this.context = Validation.requireNonNull(context, "context");
        this.history = List.copyOf(Validation.requireNonNull(history, "history"));
        this.currentLease = Validation.requireNonNull(initialLease, "initialLease");
        this.latestSnapshot = Validation.requireNonNull(initialSnapshot, "initialSnapshot");
        this.runRowRevision = initialRowRevision;
        this.effectiveDeadline = Validation.requireNonNull(effectiveDeadline, "effectiveDeadline");
        Duration remaining = Duration.between(clock.instant(), effectiveDeadline);
        long budget = remaining.isNegative() ? 0L
                : remaining.getSeconds() >= Long.MAX_VALUE / 1_000_000_000L ? Long.MAX_VALUE : remaining.toNanos();
        this.deadlineNanos = System.nanoTime() + budget;
        this.completionFuture = Validation.requireNonNull(completionFuture, "completionFuture");
        this.storePort = Validation.requireNonNull(storePort, "storePort");
        this.branches = Validation.requireNonNull(branches, "branches");
        this.skills = Validation.requireNonNull(skills, "skills");
        this.memories = Validation.requireNonNull(memories, "memories");
        this.checkpoints = Validation.requireNonNull(checkpoints, "checkpoints");
        this.toolDispatcher = Validation.requireNonNull(toolDispatcher, "toolDispatcher");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
        this.seqCounter = new AtomicLong(initialSnapshot.lastSeq());
        this.modelCallsUsed = new AtomicInteger(0);
        this.toolCallsUsed = new AtomicInteger(0);
        this.outputBytesUsed = new AtomicLong(0L);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public RunId id() {
        return runId;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public RunRequest request() {
        return request;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CallContext caller() {
        return caller;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ContextSnapshot context() {
        return context;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<List<Message>> history() {
        return ScopeChecks.authorize(
                        driver, clock, "RunChannel.history", app, Map.of("runId", runId.value()), caller)
                .thenApply(s -> history);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<String> skillText(SkillSelection selection) {
        Validation.requireNonNull(selection, "selection");
        if (!context.query().skills().contains(selection)) {
            return ScopeChecks.failedStage(
                    "DENIED", "Requested skill is not part of this run's bound context snapshot",
                    false, caller.traceId());
        }
        return skills.instructions(selection, caller);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Memory> memory(MemoryId id) {
        Validation.requireNonNull(id, "id");
        if (!context.query().memories().contains(id)) {
            return ScopeChecks.failedStage(
                    "DENIED", "Requested memory is not part of this run's bound context snapshot",
                    false, caller.traceId());
        }
        return memories.get(id, caller);
    }

    /**
     * Keeps the original epoch alive while the driver waits for an external answer or approval.
     * Each renewal must finish before another is scheduled. Expiry or a failed renewal fences
     * the driver without taking ownership of the borrowed store or acquiring another epoch.
     *
     * @param store original provider that granted the writer lease
     * @param active whether the coordinator is still accepting work
     */
    void monitorOwnership(RunStore store, BooleanSupplier active) {
        if (closed.get()) {
            return;
        }
        if (!active.getAsBoolean()) {
            markFenced();
            return;
        }
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0L || !clock.instant().isBefore(effectiveDeadline)) {
            expireRun();
            return;
        }
        long delay = Math.min(remaining, TimeUnit.SECONDS.toNanos(10L));
        CompletableFuture.delayedExecutor(delay, TimeUnit.NANOSECONDS).execute(() -> {
            if (closed.get()) {
                return;
            }
            if (!active.getAsBoolean()) {
                markFenced();
                return;
            }
            if (deadlineElapsed()) {
                expireRun();
                return;
            }
            Lease held = currentLease;
            try {
                store.renew(scope, held).whenComplete((renewed, failure) -> {
                    if (closed.get()) {
                        return;
                    }
                    if (failure != null || renewed == null || !held.runId().equals(renewed.runId())
                            || !held.owner().equals(renewed.owner()) || held.epoch() != renewed.epoch()) {
                        markFenced();
                        return;
                    }
                    currentLease = renewed;
                    monitorOwnership(store, active);
                });
            } catch (RuntimeException failure) {
                markFenced();
            }
        });
    }

    /**
     * Checks the monotonic timeout and the original host deadline without extending either.
     *
     * @return whether dispatch must stop
     */
    private boolean deadlineElapsed() {
        return deadlineNanos - System.nanoTime() <= 0L || !clock.instant().isBefore(effectiveDeadline);
    }

    /** Stops the driver and records one failure only if the run is still live and owned. */
    private void expireRun() {
        if (closed.compareAndSet(false, true)) {
            cancelledFuture.complete(null);
            Problem timeout = ScopeChecks.problem("DEADLINE_EXCEEDED", "Run deadline elapsed", false, caller.traceId());
            commitTerminal(Optional.empty(), Optional.of(timeout));
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Lease> writer() {
        if (fenced.get() || closed.get()) {
            return ScopeChecks.failedStage("FENCED", "Run channel is closed or fenced", false, caller.traceId());
        }
        if (cancelledFuture.isDone()) {
            return ScopeChecks.failedStage("CANCELLED", "Run cancelled", false, caller.traceId());
        }
        if (deadlineElapsed()) {
            expireRun();
            return ScopeChecks.failedStage("DEADLINE_EXCEEDED", "Run deadline elapsed", false, caller.traceId());
        }
        return writerForce();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Void> cancelled() {
        return cancelledFuture.minimalCompletionStage();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ModelCallId> reserveModel(String agent, ModelRef model, String requestDigest) {
        Validation.requireNonBlank(agent, "agent");
        Validation.requireNonNull(model, "model");
        Validation.requireSha256(requestDigest, "requestDigest");
        if (closed.get() || cancelledFuture.isDone()) {
            return ScopeChecks.failedStage("CANCELLED", "Run is closed or cancelled; no further model calls allowed", false, caller.traceId());
        }
        if (!clock.instant().isBefore(effectiveDeadline)) {
            return ScopeChecks.failedStage("DEADLINE_EXCEEDED", "Run deadline has expired", false, caller.traceId());
        }
        int used = modelCallsUsed.incrementAndGet();
        if (used > request.limits().maxModelCalls()) {
            modelCallsUsed.decrementAndGet();
            return ScopeChecks.failedStage("LIMIT", "Run maxModelCalls limit exceeded", false, caller.traceId());
        }
        return writer().thenCompose(lease -> serializeEventWrite(() -> {
            ModelCallId mcId = new ModelCallId("mc_" + Validation.randomId128());
            long seq = Math.addExact(seqCounter.get(), 1L);
            Instant now = clock.instant();
            RunEvent ev = new RunEvent.ModelCallStarted(
                    new EventHeader(StoreCodec.SCHEMA_VERSION, runId, seq,
                            "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                    mcId,
                    agent,
                    model);
            return commitRunEventOnly(lease, List.of(ev), Map.of(), List.of()).thenApply(c -> {
                seqCounter.set(seq);
                reservedModelCalls.add(mcId);
                return mcId;
            });
        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Commit> project(
            String sessionRef,
            String eventId,
            String digest,
            long sourceSeq,
            List<Function<EventHeader, RunEvent>> events) {
        Validation.requireNonBlank(sessionRef, "sessionRef");
        Validation.requireNonBlank(eventId, "eventId");
        Validation.requireSha256(digest, "digest");
        Validation.requireNonNegative(sourceSeq, "sourceSeq");
        Validation.requireNonNull(events, "events");
        for (Function<EventHeader, RunEvent> f : events) {
            Validation.requireNonNull(f, "event factory");
        }
        String p = ScopeChecks.partitionDigest(scope);
        String projectionId = "j_" + Validation.sha256Hex(CanonicalJson.encodeStringArray(p, sessionRef, eventId));
        RowKey outboxKey = new RowKey(Table.OUTBOX, "adk/" + sessionRef + "/" + eventId);

        return storePort.readSingleRow(scope, outboxKey).thenCompose(optOutbox -> {
            if (optOutbox.isPresent() && optOutbox.get().canonicalJson().isPresent()) {
                StoreCodec.StoredOutboxProjection existing =
                        StoreCodec.decodeOutboxProjection(optOutbox.get().canonicalJson().get(), caller.traceId());
                if ("APPLIED".equals(existing.state())
                        && existing.sourceDigest().equals(digest)
                        && existing.sourceSeq() == sourceSeq
                        && existing.runId().equals(runId)) {
                    return storePort.proof(scope, projectionId).thenApply(optCommit ->
                            optCommit.orElseThrow(() -> ScopeChecks.exception(
                                    "STORE_CORRUPT", "Applied projection missing commit proof", false, caller.traceId())));
                }
                return ScopeChecks.failedStage(
                        "JOURNAL_CONFLICT", "Outbox projection key already applied with conflicting digest, seq, or runId",
                        false, caller.traceId());
            }

            if (closed.get() || latestSnapshot.state() == RunState.SUSPENDED || isTerminal(latestSnapshot.state())) {
                return ScopeChecks.failedStage(
                        "CONFLICT", "Cannot project events onto a suspended or terminal run", false, caller.traceId());
            }

            return writer().thenCompose(lease -> serializeEventWrite(() -> {
                Mutation frozen = frozenProjections.get(projectionId);
                if (frozen != null) {
                    Mutation retryWithLease = new Mutation(
                            frozen.mutationId(), frozen.digest(), frozen.expected(),
                            Optional.of(lease), frozen.writes(), frozen.events());
                    return storePort.transact(scope, retryWithLease);
                }

                Instant now = clock.instant();
                List<RunEvent> builtEvents = new ArrayList<>(events.size());
                List<String> assignedIds = new ArrayList<>(events.size());
                long baseSeq;
                long expectedRunRev;
                RunSnapshot curSnap;
                synchronized (stateLock) {
                    if (closed.get() || latestSnapshot.state() == RunState.SUSPENDED || isTerminal(latestSnapshot.state())) {
                        return ScopeChecks.failedStage(
                                "CONFLICT", "Cannot project events onto a suspended or terminal run", false, caller.traceId());
                    }
                    baseSeq = seqCounter.get();
                    expectedRunRev = runRowRevision;
                    curSnap = latestSnapshot;
                }

                long addedBytes = 0L;
                for (int i = 0; i < events.size(); i++) {
                    long seq = Math.addExact(baseSeq, i + 1L);
                    String assignedEvId = Validation.sha256Hex(
                            CanonicalJson.encodeStringArray(projectionId, Integer.toString(i)));
                    EventHeader assignedHeader = new EventHeader(
                            StoreCodec.SCHEMA_VERSION,
                            runId,
                            seq,
                            assignedEvId,
                            now,
                            caller.traceId(),
                            Optional.empty(),
                            new Cursor(""));
                    RunEvent produced = events.get(i).apply(assignedHeader);
                    if (produced == null) {
                        return ScopeChecks.failedStage("INVALID_ARGUMENT", "Event factory returned null", false, caller.traceId());
                    }
                    if (!assignedHeader.equals(produced.header())) {
                        return ScopeChecks.failedStage(
                                "INVALID_ARGUMENT", "Event factory modified assigned EventHeader", false, caller.traceId());
                    }
                    if (!isAllowedProjectedEvent(produced)) {
                        return ScopeChecks.failedStage(
                                "INVALID_ARGUMENT",
                                "RunChannel.project does not allow event kind " + produced.getClass().getSimpleName(),
                                false,
                                caller.traceId());
                    }
                    if (produced instanceof RunEvent.TextDelta td) {
                        addedBytes += td.text().getBytes(StandardCharsets.UTF_8).length;
                    }
                    builtEvents.add(produced);
                    assignedIds.add(assignedEvId);
                }

                if (outputBytesUsed.get() + addedBytes > request.limits().outputBytes()) {
                    return ScopeChecks.failedStage("LIMIT", "Run outputBytes limit exceeded", false, caller.traceId());
                }

                long newLastSeq = baseSeq + builtEvents.size();
                RunSnapshot nextSnap = withSeq(curSnap, newLastSeq, curSnap.revision());
                StoreCodec.StoredRun nextRun = buildStoredRun(nextSnap, outputBytesUsed.get() + addedBytes, lease.epoch(), Optional.empty());
                RowKey runKey = new RowKey(Table.RUN, runId.value());

                Map<RowKey, Long> expected = new LinkedHashMap<>();
                expected.put(outboxKey, 0L);
                expected.put(runKey, expectedRunRev);
                List<Row> writes = List.of(
                        new Row(outboxKey, 1L, StoreCodec.SCHEMA_VERSION,
                                Optional.of(StoreCodec.encodeOutboxProjection(
                                        sessionRef, eventId, digest, sourceSeq, runId, "APPLIED", assignedIds))),
                        new Row(runKey, Math.addExact(expectedRunRev, 1L), StoreCodec.SCHEMA_VERSION,
                                Optional.of(StoreCodec.encodeRunRow(nextRun))));
                String mutDigest = StoreCodec.computeMutationDigest(expected, writes, builtEvents);
                Mutation mutation = new Mutation(projectionId, mutDigest, expected, Optional.of(lease), writes, builtEvents);
                frozenProjections.put(projectionId, mutation);

                long finalAddedBytes = addedBytes;
                return storePort.transact(scope, mutation).thenApply(commit -> {
                    synchronized (stateLock) {
                        seqCounter.set(newLastSeq);
                        runRowRevision = Math.addExact(expectedRunRev, 1L);
                        latestSnapshot = nextSnap;
                        outputBytesUsed.addAndGet(finalAddedBytes);
                    }
                    frozenProjections.remove(projectionId);
                    return commit;
                });
            }));
        });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ToolGate> prepare(ToolCall<?> call) {
        Validation.requireNonNull(call, "call");
        if (!call.runId().equals(runId)) {
            return ScopeChecks.failedStage("INVALID_ARGUMENT", "ToolCall.runId does not match channel runId", false, caller.traceId());
        }
        return toolDispatcher.prepare(
                scope, request, caller, call, reservedModelCalls,
                this::writer, cancelledFuture, this::commitToolEvent, effectiveDeadline);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Void> correlate(ToolCallId id, String invocationId, String confirmationId) {
        return toolDispatcher.correlate(scope, runId, id, invocationId, confirmationId, this::writer, caller.traceId());
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<DecisionReceipt> decision(ApprovalId id) {
        return toolDispatcher.decision(scope, runId, id, this::writer, this::commitToolEvent, caller.traceId());
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ToolResult<?>> invoke(ToolCallId id) {
        ToolDispatcher.ToolSlotReservation slots = new ToolDispatcher.ToolSlotReservation() {
            /** Acquires both total tool call and active concurrency permits atomically. */
            @Override
            public boolean tryAcquire(RunLimits limits) {
                int total = toolCallsUsed.incrementAndGet();
                if (total > limits.maxToolCalls()) {
                    toolCallsUsed.decrementAndGet();
                    return false;
                }
                int active = activeTools.incrementAndGet();
                if (active > limits.maxParallelTools()) {
                    activeTools.decrementAndGet();
                    toolCallsUsed.decrementAndGet();
                    return false;
                }
                return true;
            }

            /** Releases both permits if pre-dispatch validation or CAS failed before invocation. */
            @Override
            public void releaseOnPreDispatchFailure() {
                activeTools.decrementAndGet();
                toolCallsUsed.decrementAndGet();
            }

            /** Releases only concurrency permit once dispatched invocation completes. */
            @Override
            public void releaseConcurrencyOnly() {
                activeTools.decrementAndGet();
            }
        };
        return toolDispatcher.invoke(
                scope, request, caller, runId, id, request.limits(),
                slots, this::writer, cancelledFuture, this::commitToolEvent);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Void> suspend(CheckpointId checkpoint, String reason) {
        Validation.requireNonNull(checkpoint, "checkpoint");
        Validation.requireNonBlank(reason, "reason");
        if (!closed.compareAndSet(false, true)) {
            return ScopeChecks.failedStage("CONFLICT", "Run channel is already closed", false, caller.traceId());
        }
        CompletionStage<Void> verifyStage = checkpoints.isEnabled()
                ? checkpoints.verify(checkpoint, caller).thenApply(v -> {
                    if (v == null || !v.valid()) {
                        throw ScopeChecks.exception("STORE_CORRUPT", "Checkpoint failed verification before suspend", false, caller.traceId());
                    }
                    return null;
                })
                : CompletableFuture.completedFuture(null);

        return verifyStage.thenCompose(v -> writerForce()).thenCompose(lease -> serializeEventWrite(() -> {
            long expectedRunRev;
            RunSnapshot curSnap;
            long seq;
            synchronized (stateLock) {
                expectedRunRev = runRowRevision;
                curSnap = latestSnapshot;
                seq = Math.addExact(seqCounter.get(), 1L);
            }
            Instant now = clock.instant();
            long nextRev = Math.addExact(curSnap.revision(), 1L);
            RunSnapshot suspendedSnap = new RunSnapshot(
                    curSnap.id(), curSnap.sessionId(), curSnap.branchId(), RunState.SUSPENDED,
                    nextRev, curSnap.head(), seq, curSnap.cursor(),
                    curSnap.activeApprovalIds(), curSnap.pendingExecutions(),
                    curSnap.usageRevision(), curSnap.usageCompleteness(),
                    Optional.empty(), Optional.empty());
            StoreCodec.StoredRun storedRun = buildStoredRun(suspendedSnap, outputBytesUsed.get(), lease.epoch(), Optional.of(checkpoint));
            RowKey runKey = new RowKey(Table.RUN, runId.value());
            Map<RowKey, Long> expected = Map.of(runKey, expectedRunRev);
            List<Row> writes = List.of(new Row(
                    runKey, Math.addExact(expectedRunRev, 1L), StoreCodec.SCHEMA_VERSION,
                    Optional.of(StoreCodec.encodeRunRow(storedRun))));
            RunEvent ev = new RunEvent.RunSuspended(
                    new EventHeader(StoreCodec.SCHEMA_VERSION, runId, seq,
                            "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                    checkpoint, reason);
            List<RunEvent> events = List.of(ev);
            String mutId = "run_s_" + Validation.randomId128();
            String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
            return storePort.transact(scope, new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, events))
                    .thenApply(c -> {
                        synchronized (stateLock) {
                            seqCounter.set(seq);
                            runRowRevision = Math.addExact(expectedRunRev, 1L);
                            latestSnapshot = suspendedSnap;
                        }
                        return (Void) null;
                    });
        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Void> finish(Optional<MessageDraft> output, Optional<Problem> failure) {
        Validation.requireOptional(output, "output");
        Validation.requireOptional(failure, "failure");
        if (output.isPresent() && failure.isPresent()) {
            throw new IllegalArgumentException("RunChannel.finish cannot accept both output and failure");
        }
        if (deadlineElapsed()) {
            expireRun();
            return ScopeChecks.failedStage("DEADLINE_EXCEEDED", "Run deadline elapsed", false, caller.traceId());
        }
        if (!closed.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }
        return commitTerminal(output, failure);
    }

    /**
     * Signals cancellation on this channel (from {@code Runs.cancel}) without committing an unrequested output.
     */
    public void signalCancelled() {
        cancelledFuture.complete(null);
    }

    /**
     * Marks this channel fenced upon lease loss or expiration and completes {@link #cancelled()}.
     */
    public void markFenced() {
        fenced.set(true);
        closed.set(true);
        cancelledFuture.complete(null);
        completionFuture.completeExceptionally(
                ScopeChecks.exception("FENCED", "Writer lease lost", false, caller.traceId()));
    }

    /**
     * Returns whether this channel has been closed via {@link #finish} or {@link #suspend}.
     *
     * @return {@code true} if closed
     */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Fails a run whose driver returned normally without calling {@link #finish} or {@link #suspend}.
     *
     * @return stage completing once {@code DRIVER_INCOMPLETE} terminal snapshot is committed
     */
    public CompletionStage<Void> failDriverIncomplete() {
        if (!closed.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }
        Problem prob = ScopeChecks.problem(
                "DRIVER_INCOMPLETE", "AgentDriver.drive returned without calling finish or suspend",
                false, caller.traceId());
        return commitTerminal(Optional.empty(), Optional.of(prob));
    }

    /**
     * Fails a run when {@link AgentDriver#drive} completed exceptionally before closing the channel.
     *
     * @param error driver exception
     * @return stage completing once terminal {@code FAILED} snapshot is committed
     */
    public CompletionStage<Void> failFromDriver(Throwable error) {
        if (!closed.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }
        Throwable cause = ScopeChecks.unwrap(error);
        Problem prob = (cause instanceof io.github.izuloom.korda.harness.HarnessException he)
                ? he.problem()
                : ScopeChecks.problem("INTERNAL", "AgentDriver execution failed", false, caller.traceId());
        return commitTerminal(Optional.empty(), Optional.of(prob));
    }

    /**
     * Atomically commits the terminal run state, optional final assistant message, branch head advancement
     * and reservation release, and {@code RunFinished} event in one transaction.
     *
     * @param output optional final assistant message draft
     * @param failure optional failure problem
     * @return stage completing once committed, or failing on loss of ownership or a store error
     */
    private CompletionStage<Void> commitTerminal(
            Optional<MessageDraft> output,
            Optional<Problem> failure) {
        return writerForce().thenCompose(lease -> this.<Void>serializeEventWrite(() -> branches.loadBranch(scope, request.branchId(), caller.traceId())
                .thenCompose(optBr -> {
                    if (optBr.isEmpty()) {
                        return ScopeChecks.failedStage("STORE_CORRUPT", "Reserved branch missing on finish", false, caller.traceId());
                    }
                    BranchService.LoadedBranch lb = optBr.get();
                    Branch curBranch = lb.stored().branch();
                    Instant now = clock.instant();

                    RowKey runKey = new RowKey(Table.RUN, runId.value());
                    return storePort.readSingleRow(scope, runKey).thenCompose(optRunRow -> {
                        if (optRunRow.isEmpty() || optRunRow.get().canonicalJson().isEmpty()) {
                            return ScopeChecks.failedStage("STORE_CORRUPT", "Run row missing on finish", false, caller.traceId());
                        }
                        Row existingRunRow = optRunRow.get();
                        StoreCodec.StoredRun storedRun = StoreCodec.decodeRunRow(existingRunRow.canonicalJson().get(), caller.traceId());
                        RunSnapshot curSnap = storedRun.snapshot();
                        if (isTerminal(curSnap.state())) {
                            completionFuture.complete(curSnap);
                            return CompletableFuture.completedFuture(null);
                        }

                        boolean isCancelled = curSnap.state() == RunState.CANCEL_REQUESTED;
                        RunState terminalState;
                        Optional<MessageDraft> effectiveOutput = output;
                        Optional<Problem> effectiveProblem = failure;
                        if (isCancelled) {
                            terminalState = RunState.CANCELLED;
                            effectiveOutput = Optional.empty();
                            effectiveProblem = Optional.empty();
                        } else if (failure.isPresent()) {
                            terminalState = RunState.FAILED;
                        } else {
                            terminalState = RunState.COMPLETED;
                        }

                        Map<RowKey, Long> expected = new LinkedHashMap<>();
                        List<Row> writes = new ArrayList<>();
                        List<RunEvent> events = new ArrayList<>();
                        Head nextHead = curBranch.head();
                        Optional<MessageId> finalMsgId = Optional.empty();
                        long nextSeq = Math.max(seqCounter.get(), curSnap.lastSeq());

                        if (effectiveOutput.isPresent()) {
                            MessageDraft draft = effectiveOutput.get();
                            long draftBytes = countDraftTextBytes(draft);
                            if (outputBytesUsed.get() + draftBytes > request.limits().outputBytes()) {
                                Problem lim = ScopeChecks.problem("LIMIT", "Final assistant message exceeds outputBytes limit", false, caller.traceId());
                                terminalState = RunState.FAILED;
                                effectiveProblem = Optional.of(lim);
                            } else {
                                MessageId msgId = new MessageId("msg_" + Validation.randomId128());
                                Message finalMsg = new Message(
                                        msgId, curBranch.head().messageId(), curBranch.id(),
                                        draft.role(), draft.parts(), MessageStatus.COMMITTED,
                                        draft.source(), now, 1L);
                                nextHead = new Head(Optional.of(msgId), Math.addExact(curBranch.head().revision(), 1L));
                                finalMsgId = Optional.of(msgId);
                                RowKey msgKey = new RowKey(Table.MESSAGE, msgId.value());
                                expected.put(msgKey, 0L);
                                writes.add(new Row(msgKey, 1L, StoreCodec.SCHEMA_VERSION,
                                        Optional.of(StoreCodec.encodeMessageRow(finalMsg, curBranch.sessionId()))));
                                nextSeq = Math.addExact(nextSeq, 1L);
                                events.add(new RunEvent.MessageCommitted(
                                        new EventHeader(StoreCodec.SCHEMA_VERSION, runId, nextSeq,
                                                "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                                        finalMsg));
                                outputBytesUsed.addAndGet(draftBytes);
                            }
                        }

                        if (effectiveProblem.isPresent()) {
                            nextSeq = Math.addExact(nextSeq, 1L);
                            events.add(new RunEvent.FailureReported(
                                    new EventHeader(StoreCodec.SCHEMA_VERSION, runId, nextSeq,
                                            "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                                    effectiveProblem.get()));
                        }

                        if (lb.stored().reservedRun().equals(Optional.of(runId))) {
                            Branch releasedBranch = new Branch(
                                    curBranch.id(), curBranch.sessionId(), curBranch.parent(),
                                    curBranch.forkPoint(), nextHead, curBranch.model());
                            RowKey brKey = new RowKey(Table.BRANCH, curBranch.id().value());
                            expected.put(brKey, lb.rowRevision());
                            writes.add(new Row(brKey, Math.addExact(lb.rowRevision(), 1L), StoreCodec.SCHEMA_VERSION,
                                    Optional.of(StoreCodec.encodeBranchRow(releasedBranch, Optional.empty(), lb.stored().prefixDigest()))));
                        }

                        nextSeq = Math.addExact(nextSeq, 1L);
                        long nextRev = Math.addExact(curSnap.revision(), 1L);
                        RunSnapshot terminalSnap = new RunSnapshot(
                                curSnap.id(), curSnap.sessionId(), curSnap.branchId(), terminalState,
                                nextRev, nextHead, nextSeq, curSnap.cursor(),
                                List.of(), curSnap.pendingExecutions(),
                                curSnap.usageRevision(), curSnap.usageCompleteness(),
                                effectiveProblem, finalMsgId);

                        events.add(new RunEvent.RunFinished(
                                new EventHeader(StoreCodec.SCHEMA_VERSION, runId, nextSeq,
                                        "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                                terminalSnap));

                        StoreCodec.StoredRun nextStored = new StoreCodec.StoredRun(
                                terminalSnap, storedRun.request(),
                                modelCallsUsed.get(), toolCallsUsed.get(), 0, outputBytesUsed.get(),
                                lease.epoch(),
                                storedRun.effectiveDeadline(), storedRun.checkpointId(),
                                storedRun.contextSnapshotId(), storedRun.grantRevision());
                        expected.put(runKey, existingRunRow.revision());
                        writes.add(new Row(runKey, Math.addExact(existingRunRow.revision(), 1L), StoreCodec.SCHEMA_VERSION,
                                Optional.of(StoreCodec.encodeRunRow(nextStored))));

                        String mutId = "run_f_" + Validation.randomId128();
                        String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
                        Mutation mut = new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, events);
                        long finalSeq = nextSeq;
                        return storePort.transact(scope, mut).thenApply(c -> {
                            synchronized (stateLock) {
                                seqCounter.set(finalSeq);
                                runRowRevision = Math.addExact(existingRunRow.revision(), 1L);
                                latestSnapshot = terminalSnap;
                            }
                            completionFuture.complete(terminalSnap);
                            return null;
                        });
                    });
                }))).whenComplete((ignored, error) -> {
                    if (error != null) {
                        completionFuture.completeExceptionally(ScopeChecks.unwrap(error));
                    }
                });
    }

    /**
     * Serializes event-stream mutations for this run asynchronously so concurrent tool and run
     * commits append strictly contiguous sequence numbers without holding locks across handler I/O.
     *
     * @param <T> mutation result type
     * @param action supplier returning the async commit stage
     * @return stage resolving to the mutation result
     */
    private <T> CompletionStage<T> serializeEventWrite(Supplier<CompletionStage<T>> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        CompletableFuture<Void> prev;
        CompletableFuture<Void> next = new CompletableFuture<>();
        synchronized (eventWriteLock) {
            prev = eventWriteTail;
            eventWriteTail = next;
        }
        prev.whenComplete((ignored, prevErr) -> {
            CompletionStage<T> stage;
            try {
                stage = action.get();
            } catch (Throwable t) {
                result.completeExceptionally(t);
                next.complete(null);
                return;
            }
            stage.whenComplete((val, err) -> {
                if (err != null) {
                    result.completeExceptionally(err);
                } else {
                    result.complete(val);
                }
                next.complete(null);
            });
        });
        return result;
    }

    /**
     * Commits a tool event, its associated rows and the updated run snapshot together so
     * readers can use the snapshot's cursor and revision immediately for replay or cancellation.
     *
     * @param lease writer lease to fence
     * @param expected expected tool and approval revisions
     * @param writes proposed tool and approval rows
     * @param event factory for the next event on this run
     * @return stage resolving to the committed {@link Commit}
     */
    private CompletionStage<Commit> commitToolEvent(
            Lease lease, Map<RowKey, Long> expected, List<Row> writes, LongFunction<RunEvent> event) {
        return serializeEventWrite(() -> {
            if (closed.get() || cancelledFuture.isDone()) {
                return ScopeChecks.failedStage("CANCELLED", "Run no longer accepts tool work", false, caller.traceId());
            }
            long nextSeq = Math.addExact(seqCounter.get(), 1L);
            return commitRunEventOnly(lease, List.of(event.apply(nextSeq)), expected, writes).thenApply(commit -> {
                seqCounter.set(nextSeq);
                return commit;
            });
        });
    }

    /**
     * Appends events to the run stream and updates the RUN row's {@code lastSeq} under {@code lease}.
     *
     * @param lease active writer lease
     * @param events events to append
     * @param extraExpected additional expected row revisions
     * @param extraWrites additional row writes
     * @return stage resolving to {@link Commit}
     */
    private CompletionStage<Commit> commitRunEventOnly(
            Lease lease,
            List<RunEvent> events,
            Map<RowKey, Long> extraExpected,
            List<Row> extraWrites) {
        long expectedRunRev;
        RunSnapshot curSnap;
        synchronized (stateLock) {
            expectedRunRev = runRowRevision;
            curSnap = latestSnapshot;
        }
        RunSnapshot nextSnap = snapshotAfterEvent(curSnap, events.getLast());
        StoreCodec.StoredRun nextRun = buildStoredRun(nextSnap, outputBytesUsed.get(), lease.epoch(), Optional.empty());
        RowKey runKey = new RowKey(Table.RUN, runId.value());
        Map<RowKey, Long> expected = new LinkedHashMap<>(extraExpected);
        expected.put(runKey, expectedRunRev);
        List<Row> writes = new ArrayList<>(extraWrites);
        writes.add(new Row(runKey, Math.addExact(expectedRunRev, 1L), StoreCodec.SCHEMA_VERSION,
                Optional.of(StoreCodec.encodeRunRow(nextRun))));
        String mutId = "run_e_" + Validation.randomId128();
        String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
        return storePort.transact(scope, new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, events))
                .thenApply(c -> {
                    synchronized (stateLock) {
                        runRowRevision = Math.addExact(expectedRunRev, 1L);
                        latestSnapshot = nextSnap;
                    }
                    return c;
                });
    }

    /**
     * Projects one serialized event onto the run row. A pending approval takes priority over
     * tool waits. An ambiguous execution stays visible until a definitive receipt arrives.
     *
     * @param current snapshot preceding the event
     * @param event model or tool event committed alongside the resulting snapshot
     * @return immutable snapshot with the event watermark and updated waiting state
     */
    private static RunSnapshot snapshotAfterEvent(RunSnapshot current, RunEvent event) {
        List<ApprovalId> approvals = new ArrayList<>(current.activeApprovalIds());
        List<String> pending = new ArrayList<>(current.pendingExecutions());
        if (event instanceof RunEvent.ApprovalPending opened) {
            approvals.add(opened.approval().request().id());
        } else if (event instanceof RunEvent.ApprovalDecided resolved) {
            approvals.remove(resolved.decision().id());
        } else if (event instanceof RunEvent.ToolStarted started) {
            pending.add(started.toolCallId().value());
        } else if (event instanceof RunEvent.ToolFinished finished && finished.status() != ToolStatus.UNKNOWN) {
            pending.remove(finished.toolCallId().value());
        } else {
            return withSeq(current, event.header().seq(), current.revision());
        }
        RunState state = !approvals.isEmpty() ? RunState.WAITING_APPROVAL
                : !pending.isEmpty() ? RunState.WAITING_TOOL : RunState.RUNNING;
        return new RunSnapshot(
                current.id(), current.sessionId(), current.branchId(), state, Math.addExact(current.revision(), 1L),
                current.head(), event.header().seq(), current.cursor(), approvals, pending,
                current.usageRevision(), current.usageCompleteness(), current.problem(), current.finalMessageId());
    }

    /**
     * Checks lease validity without checking {@code closed} (used internally by {@link #finish} and {@link #suspend}).
     *
     * @return stage resolving to the active lease or failing with {@code FENCED}
     */
    private CompletionStage<Lease> writerForce() {
        if (fenced.get()) {
            return ScopeChecks.failedStage("FENCED", "Writer lease is fenced", false, caller.traceId());
        }
        Lease lease = currentLease;
        if (!clock.instant().isBefore(lease.expiresAt())) {
            markFenced();
            return ScopeChecks.failedStage("FENCED", "Writer lease has expired", false, caller.traceId());
        }
        return storePort.currentLease(scope, runId).thenApply(opt -> {
            if (opt.isEmpty()
                    || !opt.get().owner().equals(lease.owner())
                    || opt.get().epoch() != lease.epoch()
                    || !clock.instant().isBefore(opt.get().expiresAt())) {
                markFenced();
                throw ScopeChecks.exception("FENCED", "Writer lease was superseded or expired", false, caller.traceId());
            }
            return opt.get();
        });
    }

    /**
     * Checks whether {@code ev} is one of the 6 event subtypes permitted in {@link RunChannel#project}.
     *
     * @param ev produced event
     * @return {@code true} if allowed
     */
    private static boolean isAllowedProjectedEvent(RunEvent ev) {
        return ev instanceof RunEvent.TextDelta
                || ev instanceof RunEvent.PartReplaced
                || ev instanceof RunEvent.MessageStarted
                || ev instanceof RunEvent.OutputAvailable
                || ev instanceof RunEvent.ExecutionChanged
                || ev instanceof RunEvent.ArtifactPublished;
    }

    /**
     * Counts total UTF-8 bytes across all text parts of a {@link MessageDraft}.
     *
     * @param draft message draft
     * @return UTF-8 byte count
     */
    private static long countDraftTextBytes(MessageDraft draft) {
        long bytes = 0L;
        for (Part p : draft.parts()) {
            if (p instanceof Part.Text t) {
                bytes += t.text().getBytes(StandardCharsets.UTF_8).length;
            }
        }
        return bytes;
    }

    /**
     * Checks whether {@code state} is a terminal {@link RunState}.
     *
     * @param state run state
     * @return {@code true} if COMPLETED, FAILED, or CANCELLED
     */
    public static boolean isTerminal(RunState state) {
        return state == RunState.COMPLETED || state == RunState.FAILED || state == RunState.CANCELLED;
    }

    /**
     * Returns a copy of {@code s} with updated {@code lastSeq} and {@code revision}.
     *
     * @param s source snapshot
     * @param lastSeq new lastSeq
     * @param rev new revision
     * @return updated snapshot
     */
    private static RunSnapshot withSeq(RunSnapshot s, long lastSeq, long rev) {
        return new RunSnapshot(
                s.id(), s.sessionId(), s.branchId(), s.state(), rev, s.head(), lastSeq, s.cursor(),
                s.activeApprovalIds(), s.pendingExecutions(), s.usageRevision(), s.usageCompleteness(),
                s.problem(), s.finalMessageId());
    }

    /**
     * Builds a {@link StoreCodec.StoredRun} from current channel counters.
     *
     * @param snap run snapshot
     * @param outBytes output bytes used
     * @param epoch owner lease epoch
     * @param checkpointId optional checkpoint ID
     * @return stored run record
     */
    private StoreCodec.StoredRun buildStoredRun(
            RunSnapshot snap,
            long outBytes,
            long epoch,
            Optional<CheckpointId> checkpointId) {
        return new StoreCodec.StoredRun(
                snap, request, modelCallsUsed.get(), toolCallsUsed.get(), activeTools.get(),
                outBytes, epoch, effectiveDeadline, checkpointId, Optional.of(context.id()), caller.grantRevision());
    }

    /** Internal facade decoupling {@link DefaultRunChannel} from direct store plumbing. */
    public interface RunStorePort {
        /**
         * Reads a single current row by exact {@link RowKey}.
         *
         * @param scope store scope
         * @param key row key
         * @return stage resolving to optional row
         */
        CompletionStage<Optional<Row>> readSingleRow(StoreScope scope, RowKey key);

        /**
         * Executes an atomic store mutation.
         *
         * @param scope store scope
         * @param mutation mutation
         * @return stage resolving to commit
         */
        CompletionStage<Commit> transact(StoreScope scope, Mutation mutation);

        /**
         * Performs a read-only proof lookup by mutation ID.
         *
         * @param scope store scope
         * @param mutationId mutation identifier
         * @return stage resolving to optional commit
         */
        CompletionStage<Optional<Commit>> proof(StoreScope scope, String mutationId);

        /**
         * Reads the last issued lease for a run.
         *
         * @param scope store scope
         * @param runId run identifier
         * @return stage resolving to optional lease
         */
        CompletionStage<Optional<Lease>> currentLease(StoreScope scope, RunId runId);
    }
}
