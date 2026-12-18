package io.github.izuloom.korda.harness.internal.approval;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.ApprovalDecision;
import io.github.izuloom.korda.harness.ApprovalId;
import io.github.izuloom.korda.harness.ApprovalMode;
import io.github.izuloom.korda.harness.ApprovalRequest;
import io.github.izuloom.korda.harness.ApprovalState;
import io.github.izuloom.korda.harness.ApprovalView;
import io.github.izuloom.korda.harness.Approvals;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.DecisionKind;
import io.github.izuloom.korda.harness.DecisionReceipt;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Selector;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * {@link Approvals} coordinator backed by {@link RunStore}, implementing CAS decision transitions,
 * single-consumption grant accounting, expiry enforcement, and non-blocking decision waiters.
 */
public final class ApprovalCoordinator implements Approvals {
    /** Default approval lifetime ceiling (120 seconds). */
    public static final Duration DEFAULT_EXPIRY = Duration.ofSeconds(120);

    private final RunStore store;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;
    private final ToolRegistry registry;
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<CompletableFuture<DecisionReceipt>>> waiters =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Runnable>> revokeCallbacks =
            new ConcurrentHashMap<>();

    /**
     * Creates an {@link ApprovalCoordinator}.
     *
     * @param store borrowed run store
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param app configured application scope
     * @param registry frozen host policy for bounded approval grants
     */
    public ApprovalCoordinator(RunStore store, AgentDriver driver, Clock clock, String app, ToolRegistry registry) {
        this.store = Validation.requireNonNull(store, "store");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
        this.registry = Validation.requireNonNull(registry, "registry");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ApprovalView> get(ApprovalId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(driver, clock, "Approvals.get", app, Map.of("approvalId", id.value()), caller)
                .thenCompose(scope -> loadApproval(scope, id, caller.traceId()))
                .thenApply(opt -> {
                    if (opt.isEmpty()) {
                        throw ScopeChecks.exception("NOT_FOUND", "Approval not found", false, caller.traceId());
                    }
                    ApprovalView view = opt.get().stored().view();
                    if ((view.state() == ApprovalState.PENDING || view.state() == ApprovalState.ALLOWED)
                            && !clock.instant().isBefore(view.request().expiresAt())) {
                        return new ApprovalView(view.request(), ApprovalState.EXPIRED, view.revision(), 0);
                    }
                    return view;
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<DecisionReceipt> decide(ApprovalDecision decision, CallContext caller) {
        Validation.requireNonNull(decision, "decision");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("approvalId", decision.id().value());
        input.put("expectedRevision", Long.toString(decision.expectedRevision()));
        input.put("decision", decision.decision().name());
        input.put("requestDigest", decision.requestDigest());
        input.put("uses", decision.uses());
        input.put("expiresAt", Validation.formatInstant9(decision.expiresAt()));

        return ScopeChecks.authorize(driver, clock, "Approvals.decide", app, input, caller)
                .thenCompose(scope -> loadApproval(scope, decision.id(), caller.traceId())
                        .thenCompose(opt -> {
                            if (opt.isEmpty() || decision.decision() != DecisionKind.ALLOW_BOUNDED) {
                                return CompletableFuture.completedFuture(opt);
                            }
                            ApprovalRequest request = opt.get().stored().view().request();
                            return registry.resolve(request.tool(), caller).thenApply(binding -> {
                                if (binding.definition().approval() != ApprovalMode.BOUNDED) {
                                    throw ScopeChecks.exception(
                                            "APPROVAL_CONFLICT", "Tool requires a single-use decision", false, caller.traceId());
                                }
                                return opt;
                            });
                        })
                        .thenCompose(opt -> {
                            if (opt.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Approval not found", false, caller.traceId());
                            }
                            LoadedApproval la = opt.get();
                            StoreCodec.StoredApproval sa = la.stored();
                            ApprovalView curView = sa.view();
                            ApprovalRequest req = curView.request();
                            Instant now = clock.instant();

                            if (curView.revision() != decision.expectedRevision()) {
                                return ScopeChecks.failedStage(
                                        "APPROVAL_CONFLICT", "Stale approval revision", false, caller.traceId());
                            }
                            if (curView.state() != ApprovalState.PENDING) {
                                return ScopeChecks.failedStage(
                                        "APPROVAL_CONFLICT", "Approval is no longer pending", false, caller.traceId());
                            }
                            if (!now.isBefore(req.expiresAt())) {
                                return expireApproval(scope, la, now, caller.traceId())
                                        .thenCompose(r -> ScopeChecks.failedStage(
                                                "APPROVAL_CONFLICT", "Approval request has expired", false, caller.traceId()));
                            }
                            if (sa.grantRevision() != caller.grantRevision()
                                    || !decision.requestDigest().equals(sa.requestDigest())) {
                                return ScopeChecks.failedStage(
                                        "APPROVAL_CONFLICT", "Approval request digest mismatch", false, caller.traceId());
                            }

                            ApprovalState nextState;
                            int remainingUses;
                            Instant effectiveExpiry = req.expiresAt();
                            switch (decision.decision()) {
                                case DENY -> {
                                    if (decision.uses() != 0) {
                                        return ScopeChecks.failedStage(
                                                "INVALID_ARGUMENT", "DENY requires 0 uses", false, caller.traceId());
                                    }
                                    nextState = ApprovalState.DENIED;
                                    remainingUses = 0;
                                }
                                case ALLOW_ONCE -> {
                                    if (decision.uses() != 1) {
                                        return ScopeChecks.failedStage(
                                                "INVALID_ARGUMENT", "ALLOW_ONCE requires 1 use", false, caller.traceId());
                                    }
                                    nextState = ApprovalState.ALLOWED;
                                    remainingUses = 1;
                                    if (decision.expiresAt().isBefore(effectiveExpiry)) {
                                        effectiveExpiry = decision.expiresAt();
                                    }
                                }
                                case ALLOW_BOUNDED -> {
                                    if (decision.uses() <= 0) {
                                        return ScopeChecks.failedStage(
                                                "INVALID_ARGUMENT", "ALLOW_BOUNDED requires positive uses", false, caller.traceId());
                                    }
                                    nextState = ApprovalState.ALLOWED;
                                    remainingUses = decision.uses();
                                    if (decision.expiresAt().isBefore(effectiveExpiry)) {
                                        effectiveExpiry = decision.expiresAt();
                                    }
                                }
                                default -> {
                                    return ScopeChecks.failedStage("INVALID_ARGUMENT", "Unknown decision kind", false, caller.traceId());
                                }
                            }
                            if (nextState == ApprovalState.ALLOWED && !now.isBefore(effectiveExpiry)) {
                                return ScopeChecks.failedStage(
                                        "APPROVAL_CONFLICT", "Effective grant expiry is not in the future", false, caller.traceId());
                            }

                            ApprovalRequest updatedReq = effectiveExpiry.equals(req.expiresAt())
                                    ? req
                                    : new ApprovalRequest(
                                            req.id(), req.runId(), req.toolCallId(), req.tool(), req.effect(),
                                            req.argumentsDigest(), req.inputDigests(), req.planDigest(), req.policyDigest(),
                                            req.target(), req.workspace(), req.scopes(), req.ceilings(),
                                            effectiveExpiry, req.safeDiff());
                            long nextRev = Math.addExact(curView.revision(), 1L);
                            ApprovalView nextView = new ApprovalView(updatedReq, nextState, nextRev, remainingUses);
                            String decisionDigest = computeDecisionDigest(decision, caller.subject(), now);
                            StoreCodec.StoredApproval updatedStored = new StoreCodec.StoredApproval(
                                    nextView,
                                    sa.grantRevision(),
                                    sa.requestDigest(),
                                    Optional.of(decisionDigest),
                                    Optional.of(caller.subject()),
                                    Optional.of(now));

                            RowKey key = new RowKey(Table.APPROVAL, req.id().value());
                            Map<RowKey, Long> expected = Map.of(key, la.rowRevision());
                            Row row = new Row(
                                    key,
                                    Math.addExact(la.rowRevision(), 1L),
                                    StoreCodec.SCHEMA_VERSION,
                                    Optional.of(StoreCodec.encodeApprovalRow(updatedStored)));
                            List<Row> writes = List.of(row);
                            String mutId = "apr_d_" + Validation.randomId128();
                            String mutDigest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                            Mutation mutation = new Mutation(mutId, mutDigest, expected, Optional.empty(), writes, List.of());
                            DecisionReceipt receipt = new DecisionReceipt(req.id(), nextRev, nextState, decisionDigest, now);

                            return store.transact(scope, mutation).handle((commit, err) -> {
                                if (err != null) {
                                    Throwable cause = ScopeChecks.unwrap(err);
                                    if (cause instanceof io.github.izuloom.korda.harness.HarnessException he
                                            && "CONFLICT".equals(he.problem().code())) {
                                        throw ScopeChecks.exception(
                                                "APPROVAL_CONFLICT", "Concurrent approval decision won CAS", false, caller.traceId());
                                    }
                                    if (cause instanceof RuntimeException re) {
                                        throw re;
                                    }
                                    throw ScopeChecks.exception("INTERNAL", "Failed to commit decision", false, caller.traceId());
                                }
                                notifyWaiters(ScopeChecks.partitionDigest(scope), req.id(), receipt);
                                return receipt;
                            });
                        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<DecisionReceipt> revoke(ApprovalId id, long expectedRevision, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = Map.of(
                "approvalId", id.value(),
                "expectedRevision", Long.toString(expectedRevision));
        return ScopeChecks.authorize(driver, clock, "Approvals.revoke", app, input, caller)
                .thenCompose(scope -> loadApproval(scope, id, caller.traceId())
                        .thenCompose(opt -> {
                            if (opt.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Approval not found", false, caller.traceId());
                            }
                            LoadedApproval la = opt.get();
                            StoreCodec.StoredApproval sa = la.stored();
                            ApprovalView curView = sa.view();
                            if (curView.revision() != expectedRevision) {
                                return ScopeChecks.failedStage(
                                        "APPROVAL_CONFLICT", "Stale approval revision on revoke", false, caller.traceId());
                            }
                            if (curView.state() == ApprovalState.DENIED || curView.state() == ApprovalState.REVOKED) {
                                return ScopeChecks.failedStage(
                                        "APPROVAL_CONFLICT", "Approval already denied or revoked", false, caller.traceId());
                            }
                            Instant now = clock.instant();
                            long nextRev = Math.addExact(curView.revision(), 1L);
                            ApprovalView nextView = new ApprovalView(curView.request(), ApprovalState.REVOKED, nextRev, 0);
                            String decisionDigest = Validation.sha256Hex(CanonicalJson.encodeStringArray(
                                    "REVOKE", id.value(), Long.toString(nextRev), caller.subject(), Validation.formatInstant9(now)));
                            StoreCodec.StoredApproval updatedStored = new StoreCodec.StoredApproval(
                                    nextView,
                                    sa.grantRevision(),
                                    sa.requestDigest(),
                                    Optional.of(decisionDigest),
                                    Optional.of(caller.subject()),
                                    Optional.of(now));
                            RowKey key = new RowKey(Table.APPROVAL, id.value());
                            Map<RowKey, Long> expected = Map.of(key, la.rowRevision());
                            Row row = new Row(
                                    key,
                                    Math.addExact(la.rowRevision(), 1L),
                                    StoreCodec.SCHEMA_VERSION,
                                    Optional.of(StoreCodec.encodeApprovalRow(updatedStored)));
                            List<Row> writes = List.of(row);
                            String mutId = "apr_r_" + Validation.randomId128();
                            String mutDigest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                            Mutation mutation = new Mutation(mutId, mutDigest, expected, Optional.empty(), writes, List.of());
                            DecisionReceipt receipt = new DecisionReceipt(id, nextRev, ApprovalState.REVOKED, decisionDigest, now);

                            return store.transact(scope, mutation).thenApply(c -> {
                                String p = ScopeChecks.partitionDigest(scope);
                                notifyWaiters(p, id, receipt);
                                fireRevokeCallbacks(p, id);
                                return receipt;
                            });
                        }));
    }

    /**
     * Computes default approval expiry as the minimum of {@code now + 120s}, {@code proposalExpiry}, and {@code deadline}.
     *
     * @param now current UTC instant
     * @param proposalExpiry proposal expiry instant
     * @param deadline call or run deadline
     * @return earliest expiry instant
     */
    public static Instant computeApprovalExpiry(Instant now, Instant proposalExpiry, Instant deadline) {
        Instant cap = now.plus(DEFAULT_EXPIRY);
        Instant min = cap.isBefore(proposalExpiry) ? cap : proposalExpiry;
        return deadline.isBefore(min) ? deadline : min;
    }

    /**
     * Loads the stored approval record and its row revision.
     *
     * @param scope authenticated store scope
     * @param id approval identifier
     * @param traceId safe correlation identifier
     * @return stage resolving to the loaded approval or empty
     */
    public CompletionStage<Optional<LoadedApproval>> loadApproval(
            StoreScope scope,
            ApprovalId id,
            String traceId) {
        Selector sel = new Selector(Table.APPROVAL, id.value(), Optional.empty(), 0L, 1);
        return store.snapshot(scope, sel).thenApply(snap -> {
            for (Row row : snap.rows()) {
                if (row.key().key().equals(id.value()) && row.canonicalJson().isPresent()) {
                    StoreCodec.StoredApproval sa = StoreCodec.decodeApprovalRow(row.canonicalJson().get(), traceId);
                    return Optional.of(new LoadedApproval(sa, row.revision()));
                }
            }
            return Optional.empty();
        });
    }

    /**
     * Asynchronously awaits a terminal decision or expiry on {@code id} without blocking any run mailbox.
     *
     * @param scope authenticated store scope
     * @param runId run allowed to observe the receipt
     * @param id approval identifier
     * @param traceId safe correlation identifier
     * @return stage resolving to the {@link DecisionReceipt}
     */
    public CompletionStage<DecisionReceipt> awaitDecision(StoreScope scope, RunId runId, ApprovalId id, String traceId) {
        return loadApproval(scope, id, traceId).thenCompose(opt -> {
            if (opt.isEmpty() || !opt.get().stored().view().request().runId().equals(runId)) {
                return ScopeChecks.failedStage("NOT_FOUND", "Approval not found for this run", false, traceId);
            }
            return waitForDecision(scope, id, traceId);
        });
    }

    /**
     * Registers before reloading the approval so a concurrent committed decision cannot be missed.
     *
     * @param scope authorized partition
     * @param id approval already bound to the run
     * @param traceId safe diagnostic identifier
     * @return receipt after a decision, revocation or expiry
     */
    private CompletionStage<DecisionReceipt> waitForDecision(StoreScope scope, ApprovalId id, String traceId) {
        String waitKey = waiterKey(ScopeChecks.partitionDigest(scope), id);
        CompletableFuture<DecisionReceipt> future = new CompletableFuture<>();
        waiters.computeIfAbsent(waitKey, k -> new CopyOnWriteArrayList<>()).add(future);

        loadApproval(scope, id, traceId).whenComplete((opt, err) -> {
            if (err != null) {
                removeWaiter(waitKey, future);
                future.completeExceptionally(err);
                return;
            }
            if (opt.isEmpty()) {
                removeWaiter(waitKey, future);
                future.completeExceptionally(ScopeChecks.exception("NOT_FOUND", "Approval not found", false, traceId));
                return;
            }
            LoadedApproval la = opt.get();
            ApprovalView view = la.stored().view();
            Instant now = clock.instant();
            if (view.state() != ApprovalState.PENDING) {
                removeWaiter(waitKey, future);
                DecisionReceipt receipt = new DecisionReceipt(
                        id,
                        view.revision(),
                        view.state(),
                        la.stored().decisionDigest().orElse(la.stored().requestDigest()),
                        la.stored().decidedAt().orElse(now));
                future.complete(receipt);
            } else {
                Duration remaining = Duration.between(now, view.request().expiresAt());
                CompletableFuture<Boolean> alarm = new CompletableFuture<>();
                future.whenComplete((receipt, error) -> alarm.complete(false));
                alarm.completeOnTimeout(true, Math.max(0L, remaining.toNanos()), TimeUnit.NANOSECONDS)
                        .thenComposeAsync(elapsed -> elapsed
                                ? expireApproval(scope, la, clock.instant(), traceId)
                                : CompletableFuture.completedFuture(null))
                        .whenComplete((receipt, expErr) -> {
                    removeWaiter(waitKey, future);
                    if (expErr != null) {
                        future.completeExceptionally(expErr);
                    } else if (receipt != null) {
                        future.complete(receipt);
                    }
                });
            }
        });
        return future;
    }

    /**
     * Registers a cancellation callback to invoke if {@code id} is revoked while work is active.
     *
     * @param scope authenticated store scope
     * @param id approval identifier
     * @param callback cancellation callback
     * @return runnable removing the callback
     */
    public Runnable onRevoke(StoreScope scope, ApprovalId id, Runnable callback) {
        String key = waiterKey(ScopeChecks.partitionDigest(scope), id);
        CopyOnWriteArrayList<Runnable> list = revokeCallbacks.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        list.add(callback);
        return () -> list.remove(callback);
    }

    /**
     * Revokes all unconsumed pending/allowed approvals belonging to {@code runId} upon cancellation.
     *
     * @param scope authenticated store scope
     * @param runId cancelled run identifier
     * @param traceId safe correlation identifier
     * @return stage completing once unconsumed approvals are revoked
     */
    public CompletionStage<Void> revokeAllForRun(StoreScope scope, RunId runId, String traceId) {
        Selector sel = new Selector(Table.APPROVAL, "", Optional.empty(), 0L, ScopeChecks.MAX_PAGE_LIMIT);
        return store.snapshot(scope, sel).thenCompose(snap -> {
            Instant now = clock.instant();
            String p = ScopeChecks.partitionDigest(scope);
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (Row row : snap.rows()) {
                if (row.canonicalJson().isEmpty()) {
                    continue;
                }
                StoreCodec.StoredApproval sa = StoreCodec.decodeApprovalRow(row.canonicalJson().get(), traceId);
                ApprovalView view = sa.view();
                if (!view.request().runId().equals(runId)) {
                    continue;
                }
                if (view.state() != ApprovalState.PENDING && view.state() != ApprovalState.ALLOWED) {
                    continue;
                }
                long nextRev = Math.addExact(view.revision(), 1L);
                ApprovalView revoked = new ApprovalView(view.request(), ApprovalState.REVOKED, nextRev, 0);
                String digest = Validation.sha256Hex(CanonicalJson.encodeStringArray(
                        "RUN_CANCEL_REVOKE", view.request().id().value(), Long.toString(nextRev)));
                StoreCodec.StoredApproval updated = new StoreCodec.StoredApproval(
                        revoked, sa.grantRevision(), sa.requestDigest(),
                        Optional.of(digest), Optional.of("system"), Optional.of(now));
                RowKey key = row.key();
                Map<RowKey, Long> expected = Map.of(key, row.revision());
                List<Row> writes = List.of(new Row(
                        key, Math.addExact(row.revision(), 1L), StoreCodec.SCHEMA_VERSION,
                        Optional.of(StoreCodec.encodeApprovalRow(updated))));
                String mutId = "apr_c_" + Validation.randomId128();
                String mutDigest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                DecisionReceipt receipt = new DecisionReceipt(
                        view.request().id(), nextRev, ApprovalState.REVOKED, digest, now);
                chain = chain.thenCompose(v -> store.transact(
                                scope, new Mutation(mutId, mutDigest, expected, Optional.empty(), writes, List.of()))
                        .handle((c, err) -> {
                            if (err == null) {
                                notifyWaiters(p, view.request().id(), receipt);
                                fireRevokeCallbacks(p, view.request().id());
                            }
                            return null;
                        }));
            }
            return chain;
        });
    }

    /**
     * Transitions an expired pending approval to {@link ApprovalState#EXPIRED}.
     *
     * @param scope store scope
     * @param la loaded approval
     * @param now current UTC instant
     * @param traceId safe correlation identifier
     * @return stage resolving to the expiry receipt
     */
    private CompletionStage<DecisionReceipt> expireApproval(
            StoreScope scope,
            LoadedApproval la,
            Instant now,
            String traceId) {
        StoreCodec.StoredApproval sa = la.stored();
        ApprovalView cur = sa.view();
        long nextRev = Math.addExact(cur.revision(), 1L);
        ApprovalView expired = new ApprovalView(cur.request(), ApprovalState.EXPIRED, nextRev, 0);
        String digest = Validation.sha256Hex(CanonicalJson.encodeStringArray(
                "EXPIRED", cur.request().id().value(), Long.toString(nextRev)));
        StoreCodec.StoredApproval updated = new StoreCodec.StoredApproval(
                expired, sa.grantRevision(), sa.requestDigest(),
                Optional.of(digest), Optional.of("system"), Optional.of(now));
        RowKey key = new RowKey(Table.APPROVAL, cur.request().id().value());
        Map<RowKey, Long> expected = Map.of(key, la.rowRevision());
        List<Row> writes = List.of(new Row(
                key, Math.addExact(la.rowRevision(), 1L), StoreCodec.SCHEMA_VERSION,
                Optional.of(StoreCodec.encodeApprovalRow(updated))));
        String mutId = "apr_e_" + Validation.randomId128();
        String mutDigest = StoreCodec.computeMutationDigest(expected, writes, List.of());
        DecisionReceipt receipt = new DecisionReceipt(cur.request().id(), nextRev, ApprovalState.EXPIRED, digest, now);
        return store.transact(scope, new Mutation(mutId, mutDigest, expected, Optional.empty(), writes, List.of()))
                .thenApply(c -> {
                    notifyWaiters(ScopeChecks.partitionDigest(scope), cur.request().id(), receipt);
                    return receipt;
                });
    }

    /**
     * Completes and clears all registered decision waiters for {@code id}.
     *
     * @param partitionDigest partition digest
     * @param id approval identifier
     * @param receipt terminal decision receipt
     */
    private void notifyWaiters(String partitionDigest, ApprovalId id, DecisionReceipt receipt) {
        CopyOnWriteArrayList<CompletableFuture<DecisionReceipt>> list = waiters.remove(waiterKey(partitionDigest, id));
        if (list != null) {
            for (CompletableFuture<DecisionReceipt> f : list) {
                f.complete(receipt);
            }
        }
    }

    /**
     * Fires registered revocation hooks for {@code id}.
     *
     * @param partitionDigest partition digest
     * @param id approval identifier
     */
    private void fireRevokeCallbacks(String partitionDigest, ApprovalId id) {
        CopyOnWriteArrayList<Runnable> list = revokeCallbacks.remove(waiterKey(partitionDigest, id));
        if (list != null) {
            for (Runnable r : list) {
                try {
                    r.run();
                } catch (RuntimeException ignored) {
                    // Best-effort cancellation callback.
                }
            }
        }
    }

    /**
     * Removes a single waiter future from the waiter list.
     *
     * @param waitKey composite key
     * @param future waiter future
     */
    private void removeWaiter(String waitKey, CompletableFuture<DecisionReceipt> future) {
        CopyOnWriteArrayList<CompletableFuture<DecisionReceipt>> list = waiters.get(waitKey);
        if (list != null) {
            list.remove(future);
        }
    }

    /**
     * Computes a deterministic composite key for partition + approval ID.
     *
     * @param partitionDigest partition digest
     * @param id approval identifier
     * @return composite key
     */
    private static String waiterKey(String partitionDigest, ApprovalId id) {
        return partitionDigest + ":" + id.value();
    }

    /**
     * Computes canonical SHA-256 digest of a committed decision.
     *
     * @param decision caller decision
     * @param subject authenticated deciding subject
     * @param decidedAt UTC decision instant
     * @return 64-character lowercase hex digest
     */
    private static String computeDecisionDigest(ApprovalDecision decision, String subject, Instant decidedAt) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", decision.id().value());
        m.put("expectedRevision", Long.toString(decision.expectedRevision()));
        m.put("decision", decision.decision().name());
        m.put("requestDigest", decision.requestDigest());
        m.put("uses", decision.uses());
        m.put("expiresAt", Validation.formatInstant9(decision.expiresAt()));
        m.put("subject", subject);
        m.put("decidedAt", Validation.formatInstant9(decidedAt));
        return Validation.sha256Hex(CanonicalJson.encode(m));
    }

    /**
     * Loaded approval row paired with its store row revision.
     *
     * @param stored decoded approval row
     * @param rowRevision current store row revision
     */
    public record LoadedApproval(StoreCodec.StoredApproval stored, long rowRevision) {}
}
