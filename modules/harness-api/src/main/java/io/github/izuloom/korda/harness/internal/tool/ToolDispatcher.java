package io.github.izuloom.korda.harness.internal.tool;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.ApprovalId;
import io.github.izuloom.korda.harness.ApprovalMode;
import io.github.izuloom.korda.harness.ApprovalRequest;
import io.github.izuloom.korda.harness.ApprovalState;
import io.github.izuloom.korda.harness.ApprovalView;
import io.github.izuloom.korda.harness.Artifacts;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Commit;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.DecisionReceipt;
import io.github.izuloom.korda.harness.EventHeader;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.RegisteredTool;
import io.github.izuloom.korda.harness.Retrieval;
import io.github.izuloom.korda.harness.RetryClass;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunLimits;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Selector;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.ToolCall;
import io.github.izuloom.korda.harness.ToolCallId;
import io.github.izuloom.korda.harness.ToolContext;
import io.github.izuloom.korda.harness.ToolDefinition;
import io.github.izuloom.korda.harness.ToolGate;
import io.github.izuloom.korda.harness.ToolProposal;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.ToolResult;
import io.github.izuloom.korda.harness.ToolStatus;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.approval.ApprovalCoordinator;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/**
 * Coordinates durable tool preparation, approval gating, single-consumption intent commitment,
 * bounded typed invocation, and receipt persistence for admitted runs.
 */
public final class ToolDispatcher {
    /** Maximum visible model text length returned from a tool result (16 KiB UTF-8). */
    public static final int MAX_MODEL_TEXT_BYTES = 16_384;

    private final RunStore store;
    private final ToolRegistry registry;
    private final ApprovalCoordinator approvals;
    private final AgentDriver driver;
    private final Retrieval retrievalPort;
    private final Artifacts artifactsPort;
    private final Clock clock;
    private final String app;
    private final ConcurrentHashMap<String, ToolResult<?>> resultCache = new ConcurrentHashMap<>();
    private final Set<String> emittedApprovalDecisions = ConcurrentHashMap.newKeySet();

    /**
     * Creates a {@link ToolDispatcher}.
     *
     * @param store borrowed run store
     * @param registry frozen host tool registry
     * @param approvals approval coordinator
     * @param driver trusted agent driver for live authorization
     * @param retrievalPort scoped retrieval port exposed via {@link ToolContext}
     * @param artifactsPort scoped artifacts port exposed via {@link ToolContext}
     * @param clock borrowed UTC clock
     * @param app configured application scope
     */
    public ToolDispatcher(
            RunStore store,
            ToolRegistry registry,
            ApprovalCoordinator approvals,
            AgentDriver driver,
            Retrieval retrievalPort,
            Artifacts artifactsPort,
            Clock clock,
            String app) {
        this.store = Validation.requireNonNull(store, "store");
        this.registry = Validation.requireNonNull(registry, "registry");
        this.approvals = Validation.requireNonNull(approvals, "approvals");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.retrievalPort = Validation.requireNonNull(retrievalPort, "retrievalPort");
        this.artifactsPort = Validation.requireNonNull(artifactsPort, "artifactsPort");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
    }

    /**
     * Validates a tool call, commits the winning proposal key in {@code RECEIVED}, runs optional
     * pure {@link io.github.izuloom.korda.harness.ToolPreparation}, and returns a {@link ToolGate}.
     *
     * @param scope authenticated store scope
     * @param request immutable run request
     * @param caller authenticated caller
     * @param call proposed tool call
     * @param reservedModelCalls set of model call IDs reserved on this run
     * @param leaseSupplier supplier of the checked active writer lease
     * @param cancellationStage run cancellation future
     * @param nextEventSeq supplier allocating the next contiguous run event sequence
     * @param effectiveDeadline run effective UTC deadline
     * @return stage resolving to the {@link ToolGate}
     */
    public CompletionStage<ToolGate> prepare(
            StoreScope scope,
            RunRequest request,
            CallContext caller,
            ToolCall<?> call,
            Set<ModelCallId> reservedModelCalls,
            Supplier<CompletionStage<Lease>> leaseSupplier,
            CompletionStage<Void> cancellationStage,
            RunEventCommitter nextEventSeq,
            Instant effectiveDeadline) {
        Validation.requireNonNull(call, "call");
        if (!reservedModelCalls.contains(call.modelCallId())) {
            return ScopeChecks.failedStage(
                    "DENIED", "Tool call references an unreserved ModelCallId", false, caller.traceId());
        }
        if (!request.allowedTools().contains(call.key())) {
            return ScopeChecks.failedStage(
                    "DENIED", "Tool key is not permitted by RunRequest.allowedTools", false, caller.traceId());
        }
        return registry.resolve(call.key(), caller).thenCompose(binding ->
                prepareTyped(
                        scope, request, caller, binding, call, leaseSupplier, cancellationStage,
                        nextEventSeq, effectiveDeadline));
    }

    /**
     * Captures the wildcard pair {@code <I, O>} once to validate, commit {@code RECEIVED}, prepare,
     * and optionally open an approval request.
     *
     * @param <I> tool input type
     * @param <O> tool output type
     * @param scope authenticated store scope
     * @param request run request
     * @param caller authenticated caller
     * @param binding resolved immutable tool binding
     * @param rawCall incoming tool call
     * @param leaseSupplier active lease supplier
     * @param cancellationStage run cancellation stage
     * @param nextEventSeq event sequence allocator
     * @param effectiveDeadline effective UTC deadline
     * @return stage resolving to {@link ToolGate}
     */
    private <I, O> CompletionStage<ToolGate> prepareTyped(
            StoreScope scope,
            RunRequest request,
            CallContext caller,
            RegisteredTool<I, O> binding,
            ToolCall<?> rawCall,
            Supplier<CompletionStage<Lease>> leaseSupplier,
            CompletionStage<Void> cancellationStage,
            RunEventCommitter nextEventSeq,
            Instant effectiveDeadline) {
        ValidatedArguments<I> validated;
        try {
            validated = validateAndCanonicalize(binding, rawCall);
        } catch (IllegalArgumentException e) {
            return ScopeChecks.failedStage("INVALID_ARGUMENT", e.getMessage(), false, caller.traceId());
        }
        ToolDefinition<I, O> def = binding.definition();
        if (!def.targets().isEmpty()) {
            if (rawCall.target().isEmpty() || !def.targets().contains(rawCall.target().get())) {
                return ScopeChecks.failedStage(
                        "DENIED", "Tool target is not in allowed definition targets", false, caller.traceId());
            }
        }
        return checkProviderCallConflict(scope, rawCall, validated.argumentsDigest(), caller.traceId())
                .thenCompose(v -> loadTool(scope, rawCall.runId(), rawCall.toolCallId(), caller.traceId()))
                .thenCompose(optExisting -> {
                    if (optExisting.isPresent()) {
                        LoadedTool existing = optExisting.get();
                        StoreCodec.StoredTool st = existing.stored();
                        if (!sameLogicalCall(st, rawCall, validated.argumentsDigest())) {
                            return ScopeChecks.failedStage(
                                    "TOOL_CONFLICT",
                                    "Repeated tool call identity has conflicting modelCallId, target, workspace, or arguments",
                                    false,
                                    caller.traceId());
                        }
                        return resumeFromStoredTool(
                                scope, caller, binding, existing, validated.typedArguments(),
                                leaseSupplier, cancellationStage, nextEventSeq, effectiveDeadline);
                    }
                    return commitReceivedAndAdvance(
                            scope, caller, binding, rawCall, validated,
                            leaseSupplier, cancellationStage, nextEventSeq, effectiveDeadline);
                });
    }

    /**
     * Commits {@code RECEIVED} with the winning proposal key, handling concurrent CAS races by reloading.
     *
     * @param <I> input type
     * @param <O> output type
     * @param scope store scope
     * @param caller caller
     * @param binding tool binding
     * @param rawCall incoming tool call
     * @param validated validated arguments
     * @param leaseSupplier lease supplier
     * @param cancellationStage cancellation stage
     * @param nextEventSeq sequence allocator
     * @param effectiveDeadline effective UTC deadline
     * @return stage resolving to {@link ToolGate}
     */
    private <I, O> CompletionStage<ToolGate> commitReceivedAndAdvance(
            StoreScope scope,
            CallContext caller,
            RegisteredTool<I, O> binding,
            ToolCall<?> rawCall,
            ValidatedArguments<I> validated,
            Supplier<CompletionStage<Lease>> leaseSupplier,
            CompletionStage<Void> cancellationStage,
            RunEventCommitter nextEventSeq,
            Instant effectiveDeadline) {
        return leaseSupplier.get().thenCompose(lease -> {
            StoreCodec.StoredTool received = new StoreCodec.StoredTool(
                    rawCall.toolCallId(),
                    rawCall.runId(),
                    rawCall.modelCallId(),
                    rawCall.providerCallId(),
                    rawCall.key(),
                    validated.argumentsDigest(),
                    validated.canonicalJson(),
                    rawCall.target(),
                    rawCall.workspace(),
                    rawCall.idempotencyKey(),
                    rawCall.deadline(),
                    "RECEIVED",
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty(),
                    false);
            RowKey toolRowKey = toolKey(rawCall.runId(), rawCall.toolCallId());
            Map<RowKey, Long> expected = Map.of(toolRowKey, 0L);
            Row row = new Row(toolRowKey, 1L, StoreCodec.SCHEMA_VERSION, Optional.of(StoreCodec.encodeToolRow(received)));
            Instant now = clock.instant();
            List<Row> writes = List.of(row);

            return nextEventSeq.commitWithSeq(seq -> {
                RunEvent requestedEv = new RunEvent.ToolRequested(
                        new EventHeader(StoreCodec.SCHEMA_VERSION, rawCall.runId(), seq,
                                "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                        rawCall.toolCallId(),
                        rawCall.key(),
                        validated.argumentsDigest());
                List<RunEvent> events = List.of(requestedEv);
                String mutId = "tl_r_" + Validation.randomId128();
                String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
                Mutation mutation = new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, events);
                return store.transact(scope, mutation);
            }).handle((commit, err) -> {
                if (err != null) {
                    Throwable cause = ScopeChecks.unwrap(err);
                    if (cause instanceof io.github.izuloom.korda.harness.HarnessException he
                            && "CONFLICT".equals(he.problem().code())) {
                        return null;
                    }
                    if (cause instanceof RuntimeException re) {
                        throw re;
                    }
                    throw ScopeChecks.exception("INTERNAL", "Failed to persist RECEIVED tool phase", false, caller.traceId());
                }
                return new LoadedTool(received, 1L);
            }).thenCompose(loaded -> {
                if (loaded == null) {
                    return loadTool(scope, rawCall.runId(), rawCall.toolCallId(), caller.traceId())
                            .thenCompose(reloaded -> {
                                if (reloaded.isEmpty()) {
                                    return ScopeChecks.failedStage("CONFLICT", "Tool state vanished during race", false, caller.traceId());
                                }
                                if (!sameLogicalCall(reloaded.get().stored(), rawCall, validated.argumentsDigest())) {
                                    return ScopeChecks.failedStage("TOOL_CONFLICT", "Conflicting concurrent tool call", false, caller.traceId());
                                }
                                return resumeFromStoredTool(
                                        scope, caller, binding, reloaded.get(), validated.typedArguments(),
                                        leaseSupplier, cancellationStage, nextEventSeq, effectiveDeadline);
                            });
                }
                return resumeFromStoredTool(
                        scope, caller, binding, loaded, validated.typedArguments(),
                        leaseSupplier, cancellationStage, nextEventSeq, effectiveDeadline);
            });
        });
    }

    /**
     * Advances or replays a persisted {@link StoreCodec.StoredTool} using strictly its winning
     * {@code idempotencyKey} and {@code deadline}.
     *
     * @param <I> input type
     * @param <O> output type
     * @param scope store scope
     * @param caller caller
     * @param binding tool binding
     * @param loaded stored tool row
     * @param typedArgs validated typed arguments
     * @param leaseSupplier active lease supplier
     * @param cancellationStage cancellation stage
     * @param nextEventSeq event sequence allocator
     * @param effectiveDeadline run deadline
     * @return stage resolving to {@link ToolGate}
     */
    private <I, O> CompletionStage<ToolGate> resumeFromStoredTool(
            StoreScope scope,
            CallContext caller,
            RegisteredTool<I, O> binding,
            LoadedTool loaded,
            I typedArgs,
            Supplier<CompletionStage<Lease>> leaseSupplier,
            CompletionStage<Void> cancellationStage,
            RunEventCommitter nextEventSeq,
            Instant effectiveDeadline) {
        StoreCodec.StoredTool st = loaded.stored();
        if ("RECEIPT".equals(st.phase()) || "RETURNED".equals(st.phase())) {
            ToolResult<?> cached = reconstructResult(scope, st);
            return CompletableFuture.completedFuture(new ToolGate(st.toolCallId(), Optional.empty(), Optional.of(cached)));
        }
        if ("WAITING".equals(st.phase()) && st.approvalId().isPresent()) {
            return approvals.loadApproval(scope, st.approvalId().get(), caller.traceId()).thenApply(opt -> {
                ApprovalView view = opt.orElseThrow(() ->
                        ScopeChecks.exception("STORE_CORRUPT", "Linked approval missing", false, caller.traceId()))
                        .stored().view();
                return new ToolGate(st.toolCallId(), Optional.of(view), Optional.empty());
            });
        }
        if ("PREPARED".equals(st.phase())) {
            return CompletableFuture.completedFuture(new ToolGate(st.toolCallId(), Optional.empty(), Optional.empty()));
        }
        if ("INTENT".equals(st.phase()) || "UNRESOLVED".equals(st.phase())) {
            ToolResult<?> unresolved = new ToolResult<>(
                    ToolStatus.UNKNOWN, Optional.empty(), "Unresolved tool execution pending reconciliation",
                    List.of(), List.of(), Map.of(), st.receiptId(), false, RetryClass.RECONCILE_FIRST);
            return CompletableFuture.completedFuture(new ToolGate(st.toolCallId(), Optional.empty(), Optional.of(unresolved)));
        }

        // Phase is RECEIVED: construct winning ToolCall and run optional pure planner.
        ToolCall<I> winningCall = new ToolCall<>(
                st.toolCallId(),
                st.runId(),
                st.modelCallId(),
                st.providerCallId(),
                st.key(),
                typedArgs,
                st.argumentsDigest(),
                st.target(),
                st.workspace(),
                st.winningIdempotencyKey(),
                st.deadline());
        ToolContext toolContext = new ScopedToolContext(retrievalPort, artifactsPort, caller, cancellationStage);

        CompletionStage<Optional<ToolProposal>> proposalStage;
        if (binding.preparation().isPresent()) {
            proposalStage = binding.preparation().get().prepare(winningCall, toolContext).thenApply(prop -> {
                validateProposal(prop, st.deadline(), clock.instant(), caller.traceId());
                return Optional.of(prop);
            });
        } else {
            proposalStage = CompletableFuture.completedFuture(Optional.empty());
        }

        return proposalStage.thenCompose(optProp -> leaseSupplier.get().thenCompose(lease -> {
            ToolDefinition<I, O> def = binding.definition();
            Instant now = clock.instant();
            if (def.approval() == ApprovalMode.NEVER) {
                StoreCodec.StoredTool prepared = withPhase(st, "PREPARED", optProp, Optional.empty());
                RowKey tk = toolKey(st.runId(), st.toolCallId());
                Map<RowKey, Long> expected = Map.of(tk, loaded.rowRevision());
                List<Row> writes = List.of(new Row(
                        tk, Math.addExact(loaded.rowRevision(), 1L), StoreCodec.SCHEMA_VERSION,
                        Optional.of(StoreCodec.encodeToolRow(prepared))));
                String mutId = "tl_p_" + Validation.randomId128();
                String mutDigest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                return store.transact(scope, new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, List.of()))
                        .thenApply(c -> new ToolGate(st.toolCallId(), Optional.empty(), Optional.empty()));
            }
            ToolProposal proposal = optProp.orElseThrow(() ->
                    ScopeChecks.exception("INTERNAL", "Gated tool missing proposal", false, caller.traceId()));
            Instant earliestDeadline = st.deadline().isBefore(effectiveDeadline) ? st.deadline() : effectiveDeadline;
            Instant approvalExpiry = ApprovalCoordinator.computeApprovalExpiry(now, proposal.expiresAt(), earliestDeadline);
            if (!now.isBefore(approvalExpiry)) {
                return ScopeChecks.failedStage("DEADLINE_EXCEEDED", "Approval expiry already passed", false, caller.traceId());
            }
            ApprovalId approvalId = new ApprovalId("apr_" + Validation.randomId128());
            ApprovalRequest aprReq = new ApprovalRequest(
                    approvalId,
                    st.runId(),
                    st.toolCallId(),
                    st.key(),
                    def.effect(),
                    st.argumentsDigest(),
                    proposal.inputs(),
                    proposal.planDigest(),
                    proposal.policyDigest(),
                    st.target(),
                    st.workspace(),
                    caller.scopes(),
                    proposal.ceilings(),
                    approvalExpiry,
                    proposal.safeDiff());
            String reqDigest = StoreCodec.computeApprovalRequestDigest(aprReq);
            ApprovalView aprView = new ApprovalView(aprReq, ApprovalState.PENDING, 1L, 0);
            StoreCodec.StoredApproval storedApr = new StoreCodec.StoredApproval(
                    aprView, caller.grantRevision(), reqDigest, Optional.empty(), Optional.empty(), Optional.empty());
            StoreCodec.StoredTool waiting = withPhase(st, "WAITING", optProp, Optional.of(approvalId));

            RowKey tk = toolKey(st.runId(), st.toolCallId());
            RowKey ak = new RowKey(Table.APPROVAL, approvalId.value());
            Map<RowKey, Long> expected = new LinkedHashMap<>();
            expected.put(tk, loaded.rowRevision());
            expected.put(ak, 0L);
            List<Row> writes = List.of(
                    new Row(tk, Math.addExact(loaded.rowRevision(), 1L), StoreCodec.SCHEMA_VERSION,
                            Optional.of(StoreCodec.encodeToolRow(waiting))),
                    new Row(ak, 1L, StoreCodec.SCHEMA_VERSION,
                            Optional.of(StoreCodec.encodeApprovalRow(storedApr))));
            return nextEventSeq.commitWithSeq(seq -> {
                RunEvent pendingEv = new RunEvent.ApprovalPending(
                        new EventHeader(StoreCodec.SCHEMA_VERSION, st.runId(), seq,
                                "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                        aprView);
                List<RunEvent> events = List.of(pendingEv);
                String mutId = "tl_w_" + Validation.randomId128();
                String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
                return store.transact(scope, new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, events));
            }).thenApply(c -> new ToolGate(st.toolCallId(), Optional.of(aprView), Optional.empty()));
        }));
    }

    /**
     * Persists SDK invocation and confirmation correlation identifiers on a prepared tool row.
     *
     * @param scope store scope
     * @param runId run identifier
     * @param toolCallId tool call identifier
     * @param invocationId SDK invocation identifier
     * @param confirmationId SDK confirmation identifier
     * @param leaseSupplier active lease supplier
     * @param traceId safe correlation identifier
     * @return stage completing once correlation is durably committed
     */
    public CompletionStage<Void> correlate(
            StoreScope scope,
            RunId runId,
            ToolCallId toolCallId,
            String invocationId,
            String confirmationId,
            Supplier<CompletionStage<Lease>> leaseSupplier,
            String traceId) {
        Validation.requireNonNull(toolCallId, "toolCallId");
        Validation.requireNonBlank(invocationId, "invocationId");
        Validation.requireNonBlank(confirmationId, "confirmationId");
        return loadTool(scope, runId, toolCallId, traceId).thenCompose(opt -> {
            if (opt.isEmpty()) {
                return ScopeChecks.failedStage("NOT_FOUND", "Tool call not found for correlation", false, traceId);
            }
            LoadedTool lt = opt.get();
            StoreCodec.StoredTool st = lt.stored();
            StoreCodec.StoredTool updated = new StoreCodec.StoredTool(
                    st.toolCallId(), st.runId(), st.modelCallId(), st.providerCallId(), st.key(),
                    st.argumentsDigest(), st.canonicalArgsJson(), st.target(), st.workspace(),
                    st.winningIdempotencyKey(), st.deadline(), st.phase(), st.proposal(), st.approvalId(),
                    Optional.of(invocationId), Optional.of(confirmationId),
                    st.receiptId(), st.resultStatus(), st.resultModelText(), st.resultDigest(), st.resultTruncated());
            return leaseSupplier.get().thenCompose(lease -> {
                RowKey tk = toolKey(runId, toolCallId);
                Map<RowKey, Long> expected = Map.of(tk, lt.rowRevision());
                List<Row> writes = List.of(new Row(
                        tk, Math.addExact(lt.rowRevision(), 1L), StoreCodec.SCHEMA_VERSION,
                        Optional.of(StoreCodec.encodeToolRow(updated))));
                String mutId = "tl_c_" + Validation.randomId128();
                String mutDigest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                return store.transact(scope, new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, List.of()))
                        .thenApply(c -> null);
            });
        });
    }

    /**
     * Asynchronously awaits a terminal decision or expiry for {@code approvalId} and durably emits
     * {@link RunEvent.ApprovalDecided} on the run event stream once per decision revision.
     *
     * @param scope store scope
     * @param runId owning run identifier
     * @param approvalId approval identifier
     * @param leaseSupplier active writer lease supplier
     * @param nextEventSeq serialized run event committer
     * @param traceId safe correlation identifier
     * @return stage resolving to the {@link DecisionReceipt}
     */
    public CompletionStage<DecisionReceipt> decision(
            StoreScope scope,
            RunId runId,
            ApprovalId approvalId,
            Supplier<CompletionStage<Lease>> leaseSupplier,
            RunEventCommitter nextEventSeq,
            String traceId) {
        Validation.requireNonNull(approvalId, "approvalId");
        return approvals.awaitDecision(scope, approvalId, traceId).thenCompose(receipt -> {
            String dedupKey = ScopeChecks.partitionDigest(scope) + ":"
                    + approvalId.value() + ":" + receipt.revision();
            if (!emittedApprovalDecisions.add(dedupKey)) {
                return CompletableFuture.completedFuture(receipt);
            }
            return leaseSupplier.get().thenCompose(lease -> nextEventSeq.commitWithSeq(seq -> {
                RunEvent decidedEv = new RunEvent.ApprovalDecided(
                        new EventHeader(StoreCodec.SCHEMA_VERSION, runId, seq,
                                "ev_" + Validation.randomId128(), clock.instant(), traceId,
                                Optional.empty(), new Cursor("")),
                        receipt);
                List<RunEvent> events = List.of(decidedEv);
                String mutId = "apr_ev_" + Validation.randomId128();
                String mutDigest = StoreCodec.computeMutationDigest(Map.of(), List.of(), events);
                return store.transact(scope, new Mutation(
                        mutId, mutDigest, Map.of(), Optional.of(lease), List.of(), events));
            })).thenApply(c -> receipt);
        });
    }

    /**
     * Re-authorizes, atomically consumes an approved grant and persists {@code INTENT} with
     * {@code ToolStarted}, invokes the paired handler outside any lock, truncates model text to 16 KiB,
     * and persists {@code RECEIPT} with {@code ToolFinished}.
     *
     * @param scope authenticated store scope
     * @param request run request
     * @param caller authenticated caller
     * @param runId run identifier
     * @param toolCallId prepared tool call identifier
     * @param limits run limits
     * @param reservationToolSlots counter reservation callback
     * @param leaseSupplier active lease supplier
     * @param cancellationStage run cancellation stage
     * @param nextEventSeq event sequence allocator
     * @return stage resolving to the bounded {@link ToolResult}
     */
    public CompletionStage<ToolResult<?>> invoke(
            StoreScope scope,
            RunRequest request,
            CallContext caller,
            RunId runId,
            ToolCallId toolCallId,
            RunLimits limits,
            ToolSlotReservation reservationToolSlots,
            Supplier<CompletionStage<Lease>> leaseSupplier,
            CompletionStage<Void> cancellationStage,
            RunEventCommitter nextEventSeq) {
        Validation.requireNonNull(toolCallId, "toolCallId");
        return loadTool(scope, runId, toolCallId, caller.traceId()).thenCompose(opt -> {
            if (opt.isEmpty()) {
                return ScopeChecks.failedStage("NOT_FOUND", "Tool call not prepared", false, caller.traceId());
            }
            LoadedTool lt = opt.get();
            StoreCodec.StoredTool st = lt.stored();
            if ("RECEIPT".equals(st.phase()) || "RETURNED".equals(st.phase())) {
                return CompletableFuture.completedFuture(reconstructResult(scope, st));
            }
            if ("INTENT".equals(st.phase()) || "UNRESOLVED".equals(st.phase())) {
                return CompletableFuture.completedFuture(new ToolResult<>(
                        ToolStatus.UNKNOWN, Optional.empty(), "Unresolved tool intent; reconciliation required",
                        List.of(), List.of(), Map.of(), st.receiptId(), false, RetryClass.RECONCILE_FIRST));
            }
            if (cancellationStage.toCompletableFuture().isDone()) {
                return ScopeChecks.failedStage("CANCELLED", "Run is cancelled; tool will not be invoked", false, caller.traceId());
            }
            return ScopeChecks.authorize(
                            driver, clock, "RunChannel.invoke", app,
                            Map.of("runId", runId.value(), "toolCallId", toolCallId.value(), "tool", StoreCodec.encodeToolKey(st.key())),
                            caller)
                    .thenCompose(authScope -> registry.resolve(st.key(), caller))
                    .thenCompose(binding -> invokeTyped(
                            scope, request, caller, lt, binding, limits,
                            reservationToolSlots, leaseSupplier, cancellationStage, nextEventSeq));
        });
    }

    /**
     * Captures the wildcard pair {@code <I, O>} for single-consumption intent, typed execution,
     * output validation, 16 KiB truncation, and durable receipt commitment.
     *
     * @param <I> input type
     * @param <O> output type
     * @param scope store scope
     * @param request run request
     * @param caller caller
     * @param lt loaded tool row
     * @param binding resolved tool binding
     * @param limits run limits
     * @param slots tool slot reservation callback
     * @param leaseSupplier lease supplier
     * @param cancellationStage cancellation stage
     * @param nextEventSeq event sequence allocator
     * @return stage resolving to bounded {@link ToolResult}
     */
    private <I, O> CompletionStage<ToolResult<?>> invokeTyped(
            StoreScope scope,
            RunRequest request,
            CallContext caller,
            LoadedTool lt,
            RegisteredTool<I, O> binding,
            RunLimits limits,
            ToolSlotReservation slots,
            Supplier<CompletionStage<Lease>> leaseSupplier,
            CompletionStage<Void> cancellationStage,
            RunEventCommitter nextEventSeq) {
        StoreCodec.StoredTool st = lt.stored();
        ToolDefinition<I, O> def = binding.definition();

        CompletionStage<Optional<ApprovalCoordinator.LoadedApproval>> approvalLoadStage;
        if (def.approval() != ApprovalMode.NEVER) {
            if (st.approvalId().isEmpty()) {
                return ScopeChecks.failedStage("APPROVAL_CONFLICT", "Gated tool has no approval record", false, caller.traceId());
            }
            approvalLoadStage = approvals.loadApproval(scope, st.approvalId().get(), caller.traceId());
        } else {
            approvalLoadStage = CompletableFuture.completedFuture(Optional.empty());
        }

        return approvalLoadStage.thenCompose(optApproval -> leaseSupplier.get().thenCompose(lease -> {
            Instant now = clock.instant();
            if (!now.isBefore(st.deadline())) {
                return ScopeChecks.failedStage("DEADLINE_EXCEEDED", "Tool call deadline has expired", false, caller.traceId());
            }
            if (!slots.tryAcquire(limits)) {
                return ScopeChecks.failedStage("LIMIT", "Run tool call or concurrency limit exceeded", false, caller.traceId());
            }

            Map<RowKey, Long> expected = new LinkedHashMap<>();
            List<Row> writes = new java.util.ArrayList<>();
            if (def.approval() != ApprovalMode.NEVER) {
                if (optApproval.isEmpty()) {
                    slots.releaseOnPreDispatchFailure();
                    return ScopeChecks.failedStage("APPROVAL_CONFLICT", "Approval record missing", false, caller.traceId());
                }
                ApprovalCoordinator.LoadedApproval la = optApproval.get();
                StoreCodec.StoredApproval sa = la.stored();
                ApprovalView view = sa.view();
                ApprovalRequest req = view.request();
                if (view.state() != ApprovalState.ALLOWED || view.remainingUses() <= 0) {
                    slots.releaseOnPreDispatchFailure();
                    return ScopeChecks.failedStage("APPROVAL_CONFLICT", "Approval is not allowed or has no remaining uses", false, caller.traceId());
                }
                if (!now.isBefore(req.expiresAt())) {
                    slots.releaseOnPreDispatchFailure();
                    return ScopeChecks.failedStage("APPROVAL_CONFLICT", "Approval grant has expired", false, caller.traceId());
                }
                if (sa.grantRevision() != caller.grantRevision()
                        || !req.argumentsDigest().equals(st.argumentsDigest())
                        || !req.target().equals(st.target())
                        || !req.workspace().equals(st.workspace())
                        || !request.workspace().equals(req.workspace())) {
                    slots.releaseOnPreDispatchFailure();
                    return ScopeChecks.failedStage(
                            "APPROVAL_CONFLICT", "Approval binding no longer matches live target, workspace, or grant", false, caller.traceId());
                }
                int nextUses = view.remainingUses() - 1;
                ApprovalState nextState = nextUses == 0 ? ApprovalState.CONSUMED : ApprovalState.ALLOWED;
                ApprovalView consumedView = new ApprovalView(req, nextState, Math.addExact(view.revision(), 1L), nextUses);
                StoreCodec.StoredApproval consumedApr = new StoreCodec.StoredApproval(
                        consumedView, sa.grantRevision(), sa.requestDigest(),
                        sa.decisionDigest(), sa.decisionSubject(), sa.decidedAt());
                RowKey ak = new RowKey(Table.APPROVAL, req.id().value());
                expected.put(ak, la.rowRevision());
                writes.add(new Row(ak, Math.addExact(la.rowRevision(), 1L), StoreCodec.SCHEMA_VERSION,
                        Optional.of(StoreCodec.encodeApprovalRow(consumedApr))));
            }

            StoreCodec.StoredTool intentTool = withPhase(st, "INTENT", st.proposal(), st.approvalId());
            RowKey tk = toolKey(st.runId(), st.toolCallId());
            long intentRowRev = Math.addExact(lt.rowRevision(), 1L);
            expected.put(tk, lt.rowRevision());
            writes.add(new Row(tk, intentRowRev, StoreCodec.SCHEMA_VERSION,
                    Optional.of(StoreCodec.encodeToolRow(intentTool))));

            return nextEventSeq.commitWithSeq(startSeq -> {
                RunEvent startedEv = new RunEvent.ToolStarted(
                        new EventHeader(StoreCodec.SCHEMA_VERSION, st.runId(), startSeq,
                                "ev_" + Validation.randomId128(), now, caller.traceId(), Optional.empty(), new Cursor("")),
                        st.toolCallId(),
                        st.winningIdempotencyKey());
                List<RunEvent> events = List.of(startedEv);
                String mutId = "tl_i_" + Validation.randomId128();
                String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
                Mutation intentMutation = new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, events);
                return store.transact(scope, intentMutation);
            }).handle((commit, err) -> {
                if (err != null) {
                    slots.releaseOnPreDispatchFailure();
                    Throwable cause = ScopeChecks.unwrap(err);
                    if (cause instanceof RuntimeException re) {
                        throw re;
                    }
                    throw ScopeChecks.exception("CONFLICT", "Failed to commit tool INTENT", false, caller.traceId());
                }
                return commit;
            }).thenCompose(commit -> {
                // Invoke handler OUTSIDE any store transaction or registry lock.
                I decodedInput = def.input().decode(st.canonicalArgsJson());
                ToolCall<I> storedCall = new ToolCall<>(
                        st.toolCallId(), st.runId(), st.modelCallId(), st.providerCallId(),
                        st.key(), decodedInput, st.argumentsDigest(), st.target(), st.workspace(),
                        st.winningIdempotencyKey(), st.deadline());

                CompletableFuture<Void> localCancel = new CompletableFuture<>();
                cancellationStage.whenComplete((v, e) -> localCancel.complete(null));
                Runnable unregisterRevoke = st.approvalId().isPresent()
                        ? approvals.onRevoke(scope, st.approvalId().get(), () -> localCancel.complete(null))
                        : () -> {};

                ToolContext toolCtx = new ScopedToolContext(retrievalPort, artifactsPort, caller, localCancel);
                CompletionStage<ToolResult<O>> handlerStage;
                try {
                    handlerStage = binding.handler().invoke(storedCall, toolCtx);
                } catch (RuntimeException e) {
                    handlerStage = CompletableFuture.failedFuture(e);
                }
                return handlerStage.handle((rawResult, err) -> {
                    unregisterRevoke.run();
                    slots.releaseConcurrencyOnly();
                    if (err != null || rawResult == null) {
                        return new ToolResult<O>(
                                ToolStatus.UNKNOWN,
                                Optional.empty(),
                                "Tool invocation outcome unknown; reconciliation required",
                                List.of(),
                                List.of(),
                                Map.of(),
                                Optional.empty(),
                                false,
                                RetryClass.RECONCILE_FIRST);
                    }
                    return boundAndValidateResult(def, rawResult, caller.traceId());
                }).thenCompose(bounded -> persistReceipt(
                        scope, intentTool, intentRowRev, bounded, leaseSupplier, nextEventSeq, caller.traceId()));
            });
        }));
    }

    /**
     * Validates a handler's structured output and truncates {@code modelText} to 16 KiB on a Unicode scalar boundary.
     *
     * @param <I> input type
     * @param <O> output type
     * @param def tool definition
     * @param raw handler result
     * @param traceId safe correlation identifier
     * @return validated bounded result
     */
    private <I, O> ToolResult<O> boundAndValidateResult(
            ToolDefinition<I, O> def,
            ToolResult<O> raw,
            String traceId) {
        if (raw.value().isPresent()) {
            String encoded = def.output().encode(raw.value().get());
            Object parsed = CanonicalJson.parseStrict(encoded, CanonicalJson.DEFAULT_MAX_BYTES, CanonicalJson.DEFAULT_MAX_DEPTH);
            if (registry instanceof FrozenRegistry fr) {
                Map<String, Object> outSchema = fr.outputSchema(def.key());
                if (outSchema != null) {
                    SchemaValidator.validateInstance(outSchema, parsed);
                }
            }
        }
        int limit = Math.min(MAX_MODEL_TEXT_BYTES, Math.max(1, def.resultBytes()));
        String text = raw.modelText();
        boolean truncated = raw.truncated();
        if (text.getBytes(StandardCharsets.UTF_8).length > limit) {
            text = Validation.truncateUtf8OnScalarBoundary(text, limit);
            truncated = true;
        }
        return new ToolResult<>(
                raw.status(),
                raw.value(),
                text,
                raw.artifacts(),
                raw.sources(),
                raw.resources(),
                raw.receiptId(),
                truncated,
                raw.retry());
    }

    /**
     * Persists the durable {@code RECEIPT} (or {@code UNRESOLVED}) tool phase and emits {@code ToolFinished}.
     *
     * @param <O> output type
     * @param scope store scope
     * @param intentTool tool record in INTENT phase
     * @param intentRowRev store row revision of the INTENT record
     * @param result bounded tool result
     * @param leaseSupplier lease supplier
     * @param nextEventSeq event sequence allocator
     * @param traceId correlation identifier
     * @return stage resolving to {@code result}
     */
    private <O> CompletionStage<ToolResult<?>> persistReceipt(
            StoreScope scope,
            StoreCodec.StoredTool intentTool,
            long intentRowRev,
            ToolResult<O> result,
            Supplier<CompletionStage<Lease>> leaseSupplier,
            RunEventCommitter nextEventSeq,
            String traceId) {
        String phase = result.status() == ToolStatus.UNKNOWN ? "UNRESOLVED" : "RECEIPT";
        String resDigest = Validation.sha256Hex(CanonicalJson.encodeStringArray(
                result.status().name(),
                result.modelText(),
                result.receiptId().orElse(""),
                Boolean.toString(result.truncated())));
        StoreCodec.StoredTool updated = new StoreCodec.StoredTool(
                intentTool.toolCallId(), intentTool.runId(), intentTool.modelCallId(),
                intentTool.providerCallId(), intentTool.key(), intentTool.argumentsDigest(),
                intentTool.canonicalArgsJson(), intentTool.target(), intentTool.workspace(),
                intentTool.winningIdempotencyKey(), intentTool.deadline(), phase,
                intentTool.proposal(), intentTool.approvalId(), intentTool.invocationId(),
                intentTool.confirmationId(), result.receiptId(), Optional.of(result.status()),
                Optional.of(result.modelText()), Optional.of(resDigest), result.truncated());

        return leaseSupplier.get().thenCompose(lease -> {
            RowKey tk = toolKey(intentTool.runId(), intentTool.toolCallId());
            Map<RowKey, Long> expected = Map.of(tk, intentRowRev);
            List<Row> writes = List.of(new Row(
                    tk, Math.addExact(intentRowRev, 1L), StoreCodec.SCHEMA_VERSION,
                    Optional.of(StoreCodec.encodeToolRow(updated))));
            return nextEventSeq.commitWithSeq(finSeq -> {
                RunEvent finEv = new RunEvent.ToolFinished(
                        new EventHeader(StoreCodec.SCHEMA_VERSION, intentTool.runId(), finSeq,
                                "ev_" + Validation.randomId128(), clock.instant(), traceId, Optional.empty(), new Cursor("")),
                        intentTool.toolCallId(),
                        result.status(),
                        result.receiptId());
                List<RunEvent> events = List.of(finEv);
                String mutId = "tl_f_" + Validation.randomId128();
                String mutDigest = StoreCodec.computeMutationDigest(expected, writes, events);
                return store.transact(scope, new Mutation(mutId, mutDigest, expected, Optional.of(lease), writes, events));
            }).thenApply(c -> {
                        resultCache.put(cacheKey(scope, intentTool.runId(), intentTool.toolCallId()), result);
                        return (ToolResult<?>) result;
                    });
        });
    }

    /**
     * Validates and canonicalizes tool arguments via the registered input codec and strict JSON parser.
     *
     * @param <I> input type
     * @param <O> output type
     * @param binding registered tool binding
     * @param rawCall incoming tool call
     * @return validated typed arguments, canonical JSON, and SHA-256 digest
     */
    @SuppressWarnings("unchecked")
    private <I, O> ValidatedArguments<I> validateAndCanonicalize(
            RegisteredTool<I, O> binding,
            ToolCall<?> rawCall) {
        ToolDefinition<I, O> def = binding.definition();
        I typed;
        try {
            typed = (I) rawCall.arguments();
        } catch (ClassCastException e) {
            throw new IllegalArgumentException("Tool call arguments type does not match registered codec");
        }
        String encoded = def.input().encode(typed);
        if (encoded == null) {
            throw new IllegalArgumentException("Tool input codec encoded null JSON");
        }
        Object parsed = CanonicalJson.parseStrict(encoded, CanonicalJson.DEFAULT_MAX_BYTES, CanonicalJson.DEFAULT_MAX_DEPTH);
        if (registry instanceof FrozenRegistry fr) {
            Map<String, Object> inSchema = fr.inputSchema(def.key());
            if (inSchema != null) {
                SchemaValidator.validateInstance(inSchema, parsed);
            }
        }
        String canonical = CanonicalJson.encode(parsed);
        String actualDigest = Validation.sha256Hex(canonical);
        if (!actualDigest.equals(rawCall.argumentsDigest())) {
            throw new IllegalArgumentException("Canonical arguments digest does not match ToolCall.argumentsDigest");
        }
        I redecoded = def.input().decode(canonical);
        return new ValidatedArguments<>(redecoded, canonical, actualDigest);
    }

    /**
     * Checks whether any other tool call in the same run already recorded {@code providerCallId}
     * with a conflicting logical call identity.
     *
     * @param scope store scope
     * @param call incoming tool call
     * @param argsDigest canonical arguments digest
     * @param traceId correlation identifier
     * @return stage failing with {@code TOOL_CONFLICT} if conflicting, else completing normally
     */
    private CompletionStage<Void> checkProviderCallConflict(
            StoreScope scope,
            ToolCall<?> call,
            String argsDigest,
            String traceId) {
        if (call.providerCallId().isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        Selector sel = new Selector(Table.TOOL, call.runId().value() + "/", Optional.empty(), 0L, ScopeChecks.MAX_PAGE_LIMIT);
        return store.snapshot(scope, sel).thenApply(snap -> {
            String provId = call.providerCallId().get();
            for (Row row : snap.rows()) {
                if (row.canonicalJson().isEmpty()) {
                    continue;
                }
                StoreCodec.StoredTool st = StoreCodec.decodeToolRow(row.canonicalJson().get(), traceId);
                if (st.providerCallId().isPresent() && st.providerCallId().get().equals(provId)) {
                    if (!sameLogicalCall(st, call, argsDigest)) {
                        throw ScopeChecks.exception(
                                "TOOL_CONFLICT",
                                "Repeated providerCallId with conflicting logical call identity",
                                false,
                                traceId);
                    }
                }
            }
            return null;
        });
    }

    /**
     * Compares the immutable logical identity of a stored tool call against an incoming retry/replay.
     *
     * @param stored persisted tool record
     * @param incoming incoming tool call
     * @param argsDigest canonical arguments digest
     * @return {@code true} if the logical identities match completely
     */
    private static boolean sameLogicalCall(StoreCodec.StoredTool stored, ToolCall<?> incoming, String argsDigest) {
        return stored.modelCallId().equals(incoming.modelCallId())
                && stored.providerCallId().equals(incoming.providerCallId())
                && stored.key().equals(incoming.key())
                && stored.argumentsDigest().equals(argsDigest)
                && stored.target().equals(incoming.target())
                && stored.workspace().equals(incoming.workspace());
    }

    /**
     * Validates a {@link ToolProposal} returned by a pure planner before persisting.
     *
     * @param proposal proposal to validate
     * @param callDeadline immutable call deadline
     * @param now current UTC instant
     * @param traceId correlation identifier
     */
    private static void validateProposal(ToolProposal proposal, Instant callDeadline, Instant now, String traceId) {
        if (proposal == null) {
            throw ScopeChecks.exception("INVALID_ARGUMENT", "ToolPreparation returned null proposal", false, traceId);
        }
        if (!now.isBefore(proposal.expiresAt())) {
            throw ScopeChecks.exception("DEADLINE_EXCEEDED", "ToolProposal expiry must be in the future", false, traceId);
        }
        if (proposal.expiresAt().isAfter(callDeadline)) {
            throw ScopeChecks.exception("INVALID_ARGUMENT", "ToolProposal expiry exceeds tool call deadline", false, traceId);
        }
    }

    /**
     * Loads a durable tool row for {@code (runId, toolCallId)}.
     *
     * @param scope store scope
     * @param runId run identifier
     * @param toolCallId tool call identifier
     * @param traceId safe correlation identifier
     * @return stage resolving to the loaded tool row or empty
     */
    public CompletionStage<Optional<LoadedTool>> loadTool(
            StoreScope scope,
            RunId runId,
            ToolCallId toolCallId,
            String traceId) {
        String keyStr = runId.value() + "/" + toolCallId.value();
        Selector sel = new Selector(Table.TOOL, keyStr, Optional.empty(), 0L, 1);
        return store.snapshot(scope, sel).thenApply(snap -> {
            for (Row row : snap.rows()) {
                if (row.key().key().equals(keyStr) && row.canonicalJson().isPresent()) {
                    return Optional.of(new LoadedTool(StoreCodec.decodeToolRow(row.canonicalJson().get(), traceId), row.revision()));
                }
            }
            return Optional.empty();
        });
    }

    /**
     * Reconstructs a completed tool result from in-memory cache or durable receipt projection.
     *
     * @param scope store scope
     * @param st stored tool row
     * @return reconstructed {@link ToolResult}
     */
    private ToolResult<?> reconstructResult(StoreScope scope, StoreCodec.StoredTool st) {
        ToolResult<?> cached = resultCache.get(cacheKey(scope, st.runId(), st.toolCallId()));
        if (cached != null) {
            return cached;
        }
        return new ToolResult<>(
                st.resultStatus().orElse(ToolStatus.UNKNOWN),
                Optional.empty(),
                st.resultModelText().orElse(""),
                List.of(),
                List.of(),
                Map.of(),
                st.receiptId(),
                st.resultTruncated(),
                RetryClass.NEVER);
    }

    /**
     * Produces a copy of {@code st} with updated phase, proposal, and approval ID.
     *
     * @param st original stored tool
     * @param phase new phase
     * @param proposal optional proposal
     * @param approvalId optional approval ID
     * @return updated stored tool
     */
    private static StoreCodec.StoredTool withPhase(
            StoreCodec.StoredTool st,
            String phase,
            Optional<ToolProposal> proposal,
            Optional<ApprovalId> approvalId) {
        return new StoreCodec.StoredTool(
                st.toolCallId(), st.runId(), st.modelCallId(), st.providerCallId(), st.key(),
                st.argumentsDigest(), st.canonicalArgsJson(), st.target(), st.workspace(),
                st.winningIdempotencyKey(), st.deadline(), phase, proposal, approvalId,
                st.invocationId(), st.confirmationId(), st.receiptId(),
                st.resultStatus(), st.resultModelText(), st.resultDigest(), st.resultTruncated());
    }

    /**
     * Builds the {@link RowKey} for a durable tool entry.
     *
     * @param runId run identifier
     * @param toolCallId tool call identifier
     * @return composite {@link RowKey}
     */
    public static RowKey toolKey(RunId runId, ToolCallId toolCallId) {
        return new RowKey(Table.TOOL, runId.value() + "/" + toolCallId.value());
    }

    /**
     * Builds the in-memory receipt cache key.
     *
     * @param scope store scope
     * @param runId run identifier
     * @param toolCallId tool call identifier
     * @return composite cache key
     */
    private static String cacheKey(StoreScope scope, RunId runId, ToolCallId toolCallId) {
        return ScopeChecks.partitionDigest(scope) + ":" + runId.value() + ":" + toolCallId.value();
    }

    /** Loaded tool row paired with its store row revision. */
    public record LoadedTool(StoreCodec.StoredTool stored, long rowRevision) {}

    /** Validated typed arguments paired with canonical JSON and SHA-256 digest. */
    private record ValidatedArguments<I>(I typedArguments, String canonicalJson, String argumentsDigest) {}

    /** Serializes contiguous run event sequence allocation and store commit per run. */
    @FunctionalInterface
    public interface RunEventCommitter {
        /**
         * Allocates the next contiguous sequence number and commits the resulting mutation in strict
         * FIFO order on the run stream, advancing the sequence counter only when the commit succeeds.
         *
         * @param task function receiving the next positive sequence number and returning the store commit stage
         * @return stage resolving to the committed {@link Commit}
         */
        CompletionStage<Commit> commitWithSeq(LongFunction<CompletionStage<Commit>> task);
    }

    /** Coordinates total tool call and concurrent tool execution limits for a run. */
    public interface ToolSlotReservation {
        /**
         * Attempts to reserve one total tool call slot and one concurrency permit.
         *
         * @param limits run limits
         * @return {@code true} if reserved within bounds
         */
        boolean tryAcquire(RunLimits limits);

        /** Releases both total and concurrency reservations when pre-dispatch fails before invocation. */
        void releaseOnPreDispatchFailure();

        /** Releases only the concurrency permit once a dispatched handler finishes. */
        void releaseConcurrencyOnly();
    }

    /** Capability-limited {@link ToolContext} supplied to tool planners and handlers. */
    private static final class ScopedToolContext implements ToolContext {
        private final Retrieval retrieval;
        private final Artifacts artifacts;
        private final CallContext caller;
        private final CompletionStage<Void> cancellation;
        private long lastProgressSeq = -1L;

        /**
         * Creates a capability-limited {@link ToolContext}.
         *
         * @param retrieval scoped retrieval port
         * @param artifacts scoped artifacts port
         * @param caller attenuated caller context
         * @param cancellation cancellation stage
         */
        private ScopedToolContext(
                Retrieval retrieval,
                Artifacts artifacts,
                CallContext caller,
                CompletionStage<Void> cancellation) {
            this.retrieval = retrieval;
            this.artifacts = artifacts;
            this.caller = caller;
            this.cancellation = cancellation;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public Retrieval retrieval() {
            return retrieval;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public Artifacts artifacts() {
            return artifacts;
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
        public boolean cancelled() {
            return cancellation.toCompletableFuture().isDone();
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public CompletionStage<Void> cancellation() {
            return cancellation;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public synchronized void progress(long sequence, String safeMessage) {
            Validation.requireNonNegative(sequence, "sequence");
            Validation.requireUtf8MaxBytes(safeMessage, 1024, "safeMessage");
            if (sequence <= lastProgressSeq) {
                throw new IllegalArgumentException("Progress sequence must strictly increase");
            }
            lastProgressSeq = sequence;
        }
    }
}
