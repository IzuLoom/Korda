package io.github.izuloom.korda.harness.internal.context;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.ArtifactId;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.ContextPolicy;
import io.github.izuloom.korda.harness.ContextQuery;
import io.github.izuloom.korda.harness.ContextService;
import io.github.izuloom.korda.harness.ContextSnapshot;
import io.github.izuloom.korda.harness.Hit;
import io.github.izuloom.korda.harness.MemoryId;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.SkillSelection;
import io.github.izuloom.korda.harness.SnapshotId;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.ToolCallId;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.data.ArtifactService;
import io.github.izuloom.korda.harness.internal.data.MemoryService;
import io.github.izuloom.korda.harness.internal.data.RetrievalPipeline;
import io.github.izuloom.korda.harness.internal.data.SkillProjection;
import io.github.izuloom.korda.harness.internal.history.BranchService;
import io.github.izuloom.korda.harness.internal.history.SessionService;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import io.github.izuloom.korda.harness.internal.tool.FrozenRegistry;
import io.github.izuloom.korda.harness.usage.Confidence;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.ContextComponent;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link ContextService} implementation performing ordered component assembly, preview vs executable
 * snapshot separation, protected tool-pair preservation, single-compaction enforcement, and live
 * staleness validation prior to run admission.
 */
public final class ContextComposer implements ContextService {
    private final SessionService sessions;
    private final BranchService branches;
    private final ModelCatalogService models;
    private final ToolRegistry tools;
    private final SkillProjection skills;
    private final MemoryService memories;
    private final RetrievalPipeline retrieval;
    private final ArtifactService artifacts;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;
    private final ConcurrentHashMap<SnapshotId, StoredContext> snapshots = new ConcurrentHashMap<>();

    /**
     * Creates a {@link ContextComposer}.
     *
     * @param sessions session service
     * @param branches branch service
     * @param models model catalog service
     * @param tools frozen host tool registry
     * @param skills policy-wrapped skills port
     * @param memories policy-wrapped memories port
     * @param retrieval policy-wrapped retrieval port
     * @param artifacts policy-wrapped artifacts port
     * @param driver trusted agent driver for authorization, counting, and compaction
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     */
    public ContextComposer(
            SessionService sessions,
            BranchService branches,
            ModelCatalogService models,
            ToolRegistry tools,
            SkillProjection skills,
            MemoryService memories,
            RetrievalPipeline retrieval,
            ArtifactService artifacts,
            AgentDriver driver,
            Clock clock,
            String app) {
        this.sessions = Validation.requireNonNull(sessions, "sessions");
        this.branches = Validation.requireNonNull(branches, "branches");
        this.models = Validation.requireNonNull(models, "models");
        this.tools = Validation.requireNonNull(tools, "tools");
        this.skills = Validation.requireNonNull(skills, "skills");
        this.memories = Validation.requireNonNull(memories, "memories");
        this.retrieval = Validation.requireNonNull(retrieval, "retrieval");
        this.artifacts = Validation.requireNonNull(artifacts, "artifacts");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ContextSnapshot> preview(ContextQuery query, CallContext caller) {
        Validation.requireNonNull(query, "query");
        Validation.requireNonNull(caller, "caller");
        return buildSnapshot("ContextService.preview", query, caller, false).thenApply(StoredContext::snapshot);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ContextSnapshot> compose(ContextQuery query, CallContext caller) {
        Validation.requireNonNull(query, "query");
        Validation.requireNonNull(caller, "caller");
        return buildSnapshot("ContextService.compose", query, caller, true).thenApply(StoredContext::snapshot);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ContextBudget> count(SnapshotId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(driver, clock, "ContextService.count", app, Map.of("snapshotId", id.value()), caller)
                .thenCompose(scope -> {
                    StoredContext sc = requireOwnedSnapshot(scope, id, caller.traceId());
                    return driver.measure(sc.snapshot(), caller).thenApply(budget -> {
                        if (budget == null) {
                            throw ScopeChecks.exception("INTERNAL", "Driver measure returned null budget", false, caller.traceId());
                        }
                        if (!budget.requestDigest().equals(sc.snapshot().requestDigest())) {
                            throw ScopeChecks.exception(
                                    "CONTEXT_STALE", "Measured budget digest does not match context snapshot", false, caller.traceId());
                        }
                        ContextSnapshot withBudget = new ContextSnapshot(
                                sc.snapshot().id(),
                                sc.snapshot().query(),
                                sc.snapshot().requestDigest(),
                                sc.snapshot().components(),
                                sc.snapshot().exclusionReasons(),
                                sc.snapshot().grantRevision(),
                                sc.snapshot().catalogDigest(),
                                sc.snapshot().preparedAt(),
                                Optional.of(budget));
                        snapshots.put(id, sc.withSnapshot(withBudget));
                        return budget;
                    });
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ContextSnapshot> truncate(SnapshotId id, ContextPolicy policy, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(policy, "policy");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = Map.of(
                "snapshotId", id.value(),
                "policy", StoreCodec.encodeContextPolicy(policy));
        return ScopeChecks.authorize(driver, clock, "ContextService.truncate", app, input, caller)
                .thenCompose(scope -> {
                    StoredContext sc = requireOwnedSnapshot(scope, id, caller.traceId());
                    return performTruncate(scope, sc, policy, caller);
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ContextSnapshot> compact(SnapshotId id, ContextPolicy policy, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(policy, "policy");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = Map.of(
                "snapshotId", id.value(),
                "policy", StoreCodec.encodeContextPolicy(policy));
        return ScopeChecks.authorize(driver, clock, "ContextService.compact", app, input, caller)
                .thenCompose(scope -> {
                    if (!policy.allowCompaction()) {
                        return ScopeChecks.failedStage("DENIED", "Compaction is not permitted by ContextPolicy", false, caller.traceId());
                    }
                    StoredContext sc = requireOwnedSnapshot(scope, id, caller.traceId());
                    String rangeKey = computeCompactionRangeKey(sc.history());
                    if (rangeKey.isEmpty()) {
                        return ScopeChecks.failedStage("CONFLICT", "No compactable history range available", false, caller.traceId());
                    }
                    if (sc.compactedRanges().contains(rangeKey)) {
                        return ScopeChecks.failedStage(
                                "CONFLICT", "This history range has already been compacted once", false, caller.traceId());
                    }
                    return driver.compact(sc.snapshot(), policy, caller).thenCompose(compacted -> {
                        if (compacted == null) {
                            return ScopeChecks.failedStage("INTERNAL", "Driver compact returned null snapshot", false, caller.traceId());
                        }
                        return driver.measure(compacted, caller).thenApply(budget -> {
                            SnapshotId newId = new SnapshotId("ctx_" + Validation.randomId128());
                            ContextSnapshot finalSnap = new ContextSnapshot(
                                    newId,
                                    compacted.query(),
                                    compacted.requestDigest(),
                                    compacted.components(),
                                    compacted.exclusionReasons(),
                                    caller.grantRevision(),
                                    currentCatalogDigest(),
                                    clock.instant(),
                                    Optional.ofNullable(budget));
                            Set<String> newCompacted = new HashSet<>(sc.compactedRanges());
                            newCompacted.add(rangeKey);
                            snapshots.put(newId, new StoredContext(
                                    sc.partitionDigest(),
                                    sc.executable(),
                                    finalSnap,
                                    sc.history(),
                                    Set.copyOf(newCompacted)));
                            return finalSnap;
                        });
                    });
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ContextSnapshot> inspect(SnapshotId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(driver, clock, "ContextService.inspect", app, Map.of("snapshotId", id.value()), caller)
                .thenApply(scope -> requireOwnedSnapshot(scope, id, caller.traceId()).snapshot());
    }

    /**
     * Resolves and validates the {@link ContextSnapshot} bound to a {@link RunRequest} prior to admission.
     *
     * <p>Rejects preview-only snapshots, stale heads, changed models/policies/tools/grants, or revoked
     * skills/memories with {@code CONTEXT_STALE}. When {@code request.contextId()} is absent, builds
     * a minimal authorized snapshot containing only mandatory history, model, policy, and declared tools.</p>
     *
     * @param scope authenticated store scope
     * @param request incoming run request
     * @param caller authenticated caller
     * @return stage resolving to the bound executable {@link ResolvedRunContext}
     */
    public CompletionStage<ResolvedRunContext> resolveForRun(
            StoreScope scope,
            RunRequest request,
            CallContext caller) {
        String p = ScopeChecks.partitionDigest(scope);
        if (request.contextId().isEmpty()) {
            ContextQuery minimal = new ContextQuery(
                    request.sessionId(),
                    request.branchId(),
                    request.expectedHead(),
                    request.modelSelection(),
                    request.contextPolicy(),
                    request.allowedTools(),
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    Optional.empty());
            return buildSnapshotInternal(scope, minimal, caller, true)
                    .thenApply(sc -> new ResolvedRunContext(sc.snapshot(), sc.history()));
        }
        SnapshotId cid = request.contextId().get();
        StoredContext sc = snapshots.get(cid);
        if (sc == null || !sc.partitionDigest().equals(p) || !sc.executable()) {
            return ScopeChecks.failedStage(
                    "CONTEXT_STALE", "Selected context snapshot is missing, foreign, or preview-only", false, caller.traceId());
        }
        ContextSnapshot snap = sc.snapshot();
        ContextQuery q = snap.query();
        if (!q.sessionId().equals(request.sessionId())
                || !q.branchId().equals(request.branchId())
                || !q.head().equals(request.expectedHead())
                || !q.model().equals(request.modelSelection())
                || !q.policy().equals(request.contextPolicy())
                || !q.tools().equals(request.allowedTools())
                || snap.grantRevision() != caller.grantRevision()
                || !snap.catalogDigest().equals(currentCatalogDigest())) {
            return ScopeChecks.failedStage(
                    "CONTEXT_STALE", "Selected context snapshot no longer matches request head, policy, model, tools, or grants",
                    false, caller.traceId());
        }
        for (SkillSelection sel : q.skills()) {
            if (skills.isRevoked(scope, sel, caller.grantRevision())) {
                return ScopeChecks.failedStage(
                        "CONTEXT_STALE", "Selected context references a disabled or stale skill", false, caller.traceId());
            }
        }
        for (MemoryId mid : q.memories()) {
            if (memories.isTombstoned(scope, mid)) {
                return ScopeChecks.failedStage(
                        "CONTEXT_STALE", "Selected context references a forgotten memory", false, caller.traceId());
            }
        }
        for (ArtifactId aid : q.attachments()) {
            if (artifacts.isRevoked(scope, aid)) {
                return ScopeChecks.failedStage(
                        "CONTEXT_STALE", "Selected context references a revoked artifact", false, caller.traceId());
            }
        }
        // Reverify live branch head and optional external ports before admitting run.
        return branches.loadBranch(scope, request.branchId(), caller.traceId()).thenCompose(optBr -> {
            if (optBr.isEmpty() || !optBr.get().stored().branch().head().equals(request.expectedHead())) {
                return ScopeChecks.failedStage("CONTEXT_STALE", "Branch head advanced since context was composed", false, caller.traceId());
            }
            return verifySkillsAndMemoriesLive(scope, q, caller)
                    .thenApply(v -> new ResolvedRunContext(snap, sc.history()));
        });
    }

    /**
     * Authorizes and builds either a preview or executable context snapshot.
     *
     * @param operation public operation name
     * @param query context query
     * @param caller authenticated caller
     * @param executable whether the snapshot may be referenced by {@code RunRequest.contextId}
     * @return stage resolving to the stored context record
     */
    private CompletionStage<StoredContext> buildSnapshot(
            String operation,
            ContextQuery query,
            CallContext caller,
            boolean executable) {
        Map<String, Object> input = Map.of(
                "sessionId", query.sessionId().value(),
                "branchId", query.branchId().value(),
                "head", StoreCodec.encodeHead(query.head()));
        return ScopeChecks.authorize(driver, clock, operation, app, input, caller)
                .thenCompose(scope -> buildSnapshotInternal(scope, query, caller, executable));
    }

    /**
     * Validates all referenced entities and optional ports, assembles ordered components, and stores the snapshot.
     *
     * @param scope authenticated store scope
     * @param query context query
     * @param caller authenticated caller
     * @param executable whether the snapshot is executable
     * @return stage resolving to the stored context
     */
    private CompletionStage<StoredContext> buildSnapshotInternal(
            StoreScope scope,
            ContextQuery query,
            CallContext caller,
            boolean executable) {
        if (!query.skills().isEmpty() && !skills.isEnabled()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Skills port is not configured", false, caller.traceId());
        }
        if (!query.memories().isEmpty() && !memories.isEnabled()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Memories port is not configured", false, caller.traceId());
        }
        if (!query.retrieval().isEmpty() && !retrieval.isEnabled()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Retrieval port is not configured", false, caller.traceId());
        }
        if (!query.attachments().isEmpty() && !artifacts.isEnabled()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Artifacts port is not configured", false, caller.traceId());
        }

        return sessions.requireReadableSession(scope, query.sessionId(), caller.traceId())
                .thenCompose(ls -> branches.loadBranch(scope, query.branchId(), caller.traceId()))
                .thenCompose(optBr -> {
                    if (optBr.isEmpty()) {
                        return ScopeChecks.failedStage("NOT_FOUND", "Branch not found", false, caller.traceId());
                    }
                    Branch br = optBr.get().stored().branch();
                    if (!br.sessionId().equals(query.sessionId())) {
                        return ScopeChecks.failedStage("DENIED", "Branch does not belong to session", false, caller.traceId());
                    }
                    if (!br.head().equals(query.head())) {
                        return ScopeChecks.failedStage("CONTEXT_STALE", "Context query head does not match branch head", false, caller.traceId());
                    }
                    return models.verifyEligible(query.model(), caller)
                            .thenCompose(mc -> verifyDeclaredTools(query.tools(), caller))
                            .thenCompose(v -> verifySkillsAndMemoriesLive(scope, query, caller))
                            .thenCompose(v -> branches.loadChronologicalHistory(scope, query.branchId(), caller.traceId()))
                            .thenApply(history -> assembleSnapshot(scope, query, history, caller, executable));
                });
    }

    /**
     * Verifies that every tool requested in {@code toolKeys} is registered and authorized.
     *
     * @param toolKeys requested tool keys
     * @param caller authenticated caller
     * @return stage completing once all tools resolve cleanly
     */
    private CompletionStage<Void> verifyDeclaredTools(Set<ToolKey> toolKeys, CallContext caller) {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (ToolKey key : toolKeys) {
            chain = chain.thenCompose(v -> tools.resolve(key, caller).thenApply(rt -> null));
        }
        return chain;
    }

    /**
     * Live-checks referenced skills, memories, and attachments for revocation or staleness.
     *
     * @param scope store scope
     * @param query context query
     * @param caller authenticated caller
     * @return stage completing cleanly if all references are live and authorized
     */
    private CompletionStage<Void> verifySkillsAndMemoriesLive(
            StoreScope scope,
            ContextQuery query,
            CallContext caller) {
        for (SkillSelection sel : query.skills()) {
            if (skills.isRevoked(scope, sel, caller.grantRevision())) {
                return ScopeChecks.failedStage("CONTEXT_STALE", "Referenced skill is disabled or stale", false, caller.traceId());
            }
        }
        for (MemoryId mid : query.memories()) {
            if (memories.isTombstoned(scope, mid)) {
                return ScopeChecks.failedStage("CONTEXT_STALE", "Referenced memory has been forgotten", false, caller.traceId());
            }
        }
        for (ArtifactId aid : query.attachments()) {
            if (artifacts.isRevoked(scope, aid)) {
                return ScopeChecks.failedStage("CONTEXT_STALE", "Referenced artifact has been deleted", false, caller.traceId());
            }
        }
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (SkillSelection sel : query.skills()) {
            chain = chain.thenCompose(v -> skills.instructions(sel, caller)
                    .handle((text, err) -> {
                        if (err != null) {
                            throw ScopeChecks.exception("CONTEXT_STALE", "Skill is no longer accessible", false, caller.traceId());
                        }
                        return null;
                    }));
        }
        for (MemoryId mid : query.memories()) {
            chain = chain.thenCompose(v -> memories.get(mid, caller)
                    .handle((mem, err) -> {
                        if (err != null) {
                            throw ScopeChecks.exception("CONTEXT_STALE", "Memory is no longer accessible", false, caller.traceId());
                        }
                        return null;
                    }));
        }
        return chain;
    }

    /**
     * Assembles ordered {@link ContextComponent} entries, computes the immutable {@code requestDigest},
     * and stores the resulting {@link StoredContext}.
     *
     * @param scope authenticated store scope
     * @param query context query
     * @param history chronological branch messages
     * @param caller authenticated caller
     * @param executable whether the snapshot is executable
     * @return stored context record
     */
    private StoredContext assembleSnapshot(
            StoreScope scope,
            ContextQuery query,
            List<Message> history,
            CallContext caller,
            boolean executable) {
        Instant now = clock.instant();
        List<ContextComponent> components = new ArrayList<>();
        List<String> exclusions = new ArrayList<>();
        Optional<String> cacheCov = query.cacheRef();

        int lastIdx = history.size() - 1;
        Message currentInput = lastIdx >= 0 ? history.get(lastIdx) : null;

        // 1. System & developer rules
        for (int i = 0; i < lastIdx; i++) {
            Message m = history.get(i);
            if (m.role() == Role.SYSTEM || m.role() == Role.DEVELOPER) {
                components.add(messageComponent(m.role() == Role.SYSTEM ? "system" : "developer", m, now, cacheCov));
            }
        }

        // 2. Authorized prior history
        for (int i = 0; i < lastIdx; i++) {
            Message m = history.get(i);
            if (m.role() != Role.SYSTEM && m.role() != Role.DEVELOPER) {
                components.add(messageComponent("history", m, now, cacheCov));
            }
        }

        // 3. Approved memories
        for (MemoryId mid : query.memories()) {
            if (memories.isTombstoned(scope, mid)) {
                exclusions.add("memory:" + mid.value() + ":tombstoned");
                continue;
            }
            components.add(new ContextComponent(
                    "memory", mid.value(), estimatedCount(64L, now), "text", true,
                    Optional.empty(), "1", "local-estimate", Optional.empty()));
        }

        // 4. Selected retrieval capped by policy.maxRetrievalItems
        int maxRet = query.policy().maxRetrievalItems();
        int retIncluded = 0;
        for (Hit hit : query.retrieval()) {
            boolean inc = retIncluded < maxRet;
            long tok = hit.text().map(ContextComposer::estimateTokens).orElse(64L);
            if (inc) {
                retIncluded++;
                components.add(new ContextComponent(
                        "retrieval", hit.chunkId(), estimatedCount(tok, now),
                        hit.text().isPresent() ? "text" : "blob", true,
                        Optional.empty(), hit.source().version(), "local-estimate", Optional.empty()));
            } else {
                exclusions.add("retrieval:" + hit.chunkId() + ":max_retrieval_items");
                components.add(new ContextComponent(
                        "retrieval", hit.chunkId(), estimatedCount(tok, now),
                        hit.text().isPresent() ? "text" : "blob", false,
                        Optional.of("max_retrieval_items"), hit.source().version(), "local-estimate", Optional.empty()));
            }
        }

        // 5. Active skills
        for (SkillSelection sel : query.skills()) {
            components.add(new ContextComponent(
                    "skill", sel.origin() + "/" + sel.name() + "@" + sel.version(),
                    estimatedCount(64L, now), "text", true,
                    Optional.empty(), sel.version(), "local-estimate", Optional.empty()));
        }

        // 6. Tool schemas
        List<ToolKey> sortedTools = new ArrayList<>(query.tools());
        sortedTools.sort(Comparator
                .comparing(ToolKey::namespace, ScopeChecks::compareUtf8Unsigned)
                .thenComparing(ToolKey::name, ScopeChecks::compareUtf8Unsigned)
                .thenComparing(ToolKey::version, ScopeChecks::compareUtf8Unsigned));
        for (ToolKey tk : sortedTools) {
            components.add(new ContextComponent(
                    "tool", tk.namespace() + "/" + tk.name() + "@" + tk.version(),
                    estimatedCount(32L, now), "schema", true,
                    Optional.empty(), tk.version(), "local-estimate", Optional.empty()));
        }

        // 7. Attachments
        for (ArtifactId aid : query.attachments()) {
            components.add(new ContextComponent(
                    "attachment", aid.value(), estimatedCount(128L, now), "binary", true,
                    Optional.empty(), "1", "local-estimate", Optional.empty()));
        }

        // 8. Committed current input (last, exactly once)
        if (currentInput != null) {
            components.add(messageComponent("current_input", currentInput, now, Optional.empty()));
        }

        String catalogDigest = currentCatalogDigest();
        String requestDigest = computeRequestDigest(query, components, caller.grantRevision(), catalogDigest);
        SnapshotId id = new SnapshotId((executable ? "ctx_" : "prv_") + Validation.randomId128());
        ContextSnapshot snap = new ContextSnapshot(
                id, query, requestDigest, components, exclusions,
                caller.grantRevision(), catalogDigest, now, Optional.empty());
        StoredContext stored = new StoredContext(
                ScopeChecks.partitionDigest(scope), executable, snap, List.copyOf(history), Set.of());
        snapshots.put(id, stored);
        return stored;
    }

    /**
     * Truncates optional retrieval tail and oldest optional history groups while protecting
     * system rules, current input, and paired tool invocation/result messages.
     *
     * @param scope authenticated store scope
     * @param sc source stored context
     * @param policy truncation policy
     * @param caller authenticated caller
     * @return stage resolving to truncated snapshot or failing with {@code CONTEXT_OVERFLOW}
     */
    private CompletionStage<ContextSnapshot> performTruncate(
            StoreScope scope,
            StoredContext sc,
            ContextPolicy policy,
            CallContext caller) {
        ContextSnapshot orig = sc.snapshot();
        Set<String> protectedMessageIds = findProtectedMessageIds(sc.history());

        List<ContextComponent> working = new ArrayList<>(orig.components());
        List<String> exclusions = new ArrayList<>(orig.exclusionReasons());

        // Drop low-ranked retrieval items from the tail first beyond maxRetrievalItems.
        int includedRetrieval = 0;
        for (ContextComponent c : working) {
            if ("retrieval".equals(c.kind()) && c.included()) {
                includedRetrieval++;
            }
        }
        for (int i = working.size() - 1; i >= 0 && includedRetrieval > policy.maxRetrievalItems(); i--) {
            ContextComponent c = working.get(i);
            if ("retrieval".equals(c.kind()) && c.included()) {
                working.set(i, excludeComponent(c, "truncated_retrieval"));
                exclusions.add("retrieval:" + c.refId() + ":truncated");
                includedRetrieval--;
            }
        }

        return measureAndTrimLoop(scope, sc, policy, working, exclusions, protectedMessageIds, caller);
    }

    /**
     * Measures the working component projection and drops optional retrieval then oldest non-protected
     * history items until the projection fits or only protected items remain.
     *
     * @param scope store scope
     * @param sc original stored context
     * @param policy target policy
     * @param working mutable component list
     * @param exclusions mutable exclusion reasons
     * @param protectedIds protected message IDs that may never be dropped
     * @param caller authenticated caller
     * @return stage resolving to the truncated snapshot or failing with {@code CONTEXT_OVERFLOW}
     */
    private CompletionStage<ContextSnapshot> measureAndTrimLoop(
            StoreScope scope,
            StoredContext sc,
            ContextPolicy policy,
            List<ContextComponent> working,
            List<String> exclusions,
            Set<String> protectedIds,
            CallContext caller) {
        ContextQuery origQ = sc.snapshot().query();
        ContextQuery updatedQuery = new ContextQuery(
                origQ.sessionId(), origQ.branchId(), origQ.head(), origQ.model(), policy,
                origQ.tools(), origQ.skills(), origQ.memories(), origQ.retrieval(), origQ.attachments(), origQ.cacheRef());
        String catalogDigest = currentCatalogDigest();
        String reqDigest = computeRequestDigest(updatedQuery, working, caller.grantRevision(), catalogDigest);
        SnapshotId candidateId = new SnapshotId((sc.executable() ? "ctx_" : "prv_") + Validation.randomId128());
        ContextSnapshot candidate = new ContextSnapshot(
                candidateId, updatedQuery, reqDigest, List.copyOf(working), List.copyOf(exclusions),
                caller.grantRevision(), catalogDigest, clock.instant(), Optional.empty());

        return driver.measure(candidate, caller).thenCompose(budget -> {
            boolean overflows = isOverflow(budget, policy);
            if (!overflows) {
                ContextSnapshot finalSnap = new ContextSnapshot(
                        candidateId, updatedQuery, reqDigest, List.copyOf(working), List.copyOf(exclusions),
                        caller.grantRevision(), catalogDigest, clock.instant(), Optional.ofNullable(budget));
                snapshots.put(candidateId, new StoredContext(
                        sc.partitionDigest(), sc.executable(), finalSnap, sc.history(), sc.compactedRanges()));
                return CompletableFuture.completedFuture(finalSnap);
            }
            // First try dropping lowest-ranked included retrieval from the tail.
            for (int i = working.size() - 1; i >= 0; i--) {
                ContextComponent c = working.get(i);
                if ("retrieval".equals(c.kind()) && c.included()) {
                    working.set(i, excludeComponent(c, "truncated_retrieval"));
                    exclusions.add("retrieval:" + c.refId() + ":truncated");
                    return measureAndTrimLoop(scope, sc, policy, working, exclusions, protectedIds, caller);
                }
            }
            // Then drop oldest non-protected history message.
            for (int i = 0; i < working.size(); i++) {
                ContextComponent c = working.get(i);
                if ("history".equals(c.kind()) && c.included() && !protectedIds.contains(c.refId())) {
                    working.set(i, excludeComponent(c, "truncated_history"));
                    exclusions.add("history:" + c.refId() + ":truncated");
                    return measureAndTrimLoop(scope, sc, policy, working, exclusions, protectedIds, caller);
                }
            }
            if (policy.hardLimit()) {
                return ScopeChecks.failedStage(
                        "CONTEXT_OVERFLOW", "Protected context components exceed model capacity", false, caller.traceId());
            }
            ContextSnapshot finalSnap = new ContextSnapshot(
                    candidateId, updatedQuery, reqDigest, List.copyOf(working), List.copyOf(exclusions),
                    caller.grantRevision(), catalogDigest, clock.instant(), Optional.ofNullable(budget));
            snapshots.put(candidateId, new StoredContext(
                    sc.partitionDigest(), sc.executable(), finalSnap, sc.history(), sc.compactedRanges()));
            return CompletableFuture.completedFuture(finalSnap);
        });
    }

    /**
     * Checks whether a measured {@link ContextBudget} overflows or lacks exact coverage under a hard limit.
     *
     * @param budget measured context budget
     * @param policy target context policy
     * @return {@code true} if the projection overflows
     */
    private static boolean isOverflow(ContextBudget budget, ContextPolicy policy) {
        if (budget == null) {
            return false;
        }
        if (policy.hardLimit() && budget.confidence() == Confidence.UNKNOWN) {
            return true;
        }
        return budget.overflow().value().isPresent() && budget.overflow().value().getAsLong() > 0L;
    }

    /**
     * Identifies all message IDs that are protected from truncation: system/developer rules,
     * the latest current input message, and all messages participating in tool invocation/result pairs.
     *
     * @param history chronological branch history
     * @return set of protected message ID strings
     */
    private static Set<String> findProtectedMessageIds(List<Message> history) {
        Set<String> protectedIds = new HashSet<>();
        if (history.isEmpty()) {
            return protectedIds;
        }
        protectedIds.add(history.get(history.size() - 1).id().value());
        Set<ToolCallId> toolCallIds = new HashSet<>();
        for (Message m : history) {
            if (m.role() == Role.SYSTEM || m.role() == Role.DEVELOPER) {
                protectedIds.add(m.id().value());
            }
            for (Part p : m.parts()) {
                if (p instanceof Part.Invocation inv) {
                    toolCallIds.add(inv.callId());
                    protectedIds.add(m.id().value());
                } else if (p instanceof Part.Result res) {
                    toolCallIds.add(res.callId());
                    protectedIds.add(m.id().value());
                }
            }
        }
        if (!toolCallIds.isEmpty()) {
            for (Message m : history) {
                for (Part p : m.parts()) {
                    if (p instanceof Part.Invocation inv && toolCallIds.contains(inv.callId())) {
                        protectedIds.add(m.id().value());
                    } else if (p instanceof Part.Result res && toolCallIds.contains(res.callId())) {
                        protectedIds.add(m.id().value());
                    }
                }
            }
        }
        return protectedIds;
    }

    /**
     * Computes a stable range key covering compactable history messages (excluding the current input).
     *
     * @param history chronological branch history
     * @return range key or empty string if no prior history exists
     */
    private static String computeCompactionRangeKey(List<Message> history) {
        if (history.size() <= 1) {
            return "";
        }
        List<String> ids = new ArrayList<>(history.size() - 1);
        for (int i = 0; i < history.size() - 1; i++) {
            ids.add(history.get(i).id().value());
        }
        return Validation.sha256Hex(CanonicalJson.encodeStringArray(ids));
    }

    /**
     * Builds a {@link ContextComponent} representing a history message.
     *
     * @param kind component kind
     * @param msg message node
     * @param now current UTC instant
     * @param cacheCov optional cache coverage reference
     * @return context component
     */
    private static ContextComponent messageComponent(
            String kind,
            Message msg,
            Instant now,
            Optional<String> cacheCov) {
        long tokens = 0L;
        for (Part p : msg.parts()) {
            if (p instanceof Part.Text t) {
                tokens += estimateTokens(t.text());
            } else {
                tokens += 32L;
            }
        }
        return new ContextComponent(
                kind,
                msg.id().value(),
                estimatedCount(Math.max(1L, tokens), now),
                "text",
                true,
                Optional.empty(),
                Long.toString(msg.revision()),
                "local-estimate",
                cacheCov);
    }

    /**
     * Marks a {@link ContextComponent} excluded with the given truncation reason.
     *
     * @param c original component
     * @param reason truncation reason
     * @return excluded component copy
     */
    private static ContextComponent excludeComponent(ContextComponent c, String reason) {
        return new ContextComponent(
                c.kind(), c.refId(), c.estimatedTokens(), c.modality(),
                false, Optional.of(reason), c.sourceVersion(), c.measurementMethod(), c.cacheCoverage());
    }

    /**
     * Creates a valid {@link Count} in {@link CountState#ESTIMATED}.
     *
     * @param tokens nonnegative estimated token count
     * @param now timestamp
     * @return valid {@link Count}
     */
    private static Count estimatedCount(long tokens, Instant now) {
        return new Count(OptionalLong.of(tokens), CountState.ESTIMATED, "local-estimator", now, Optional.empty());
    }

    /**
     * Provides a rough local token estimate (1 token per 4 UTF-8 bytes, minimum 1).
     *
     * @param text UTF-8 text
     * @return positive estimated token count
     */
    private static long estimateTokens(String text) {
        int bytes = text.getBytes(StandardCharsets.UTF_8).length;
        return Math.max(1L, (bytes + 3L) / 4L);
    }

    /**
     * Computes the canonical SHA-256 request digest covering head, model, policy, tools, grants,
     * cache reference, and ordered included components.
     *
     * @param query context query
     * @param components assembled components
     * @param grantRevision caller grant revision
     * @param catalogDigest frozen tool catalog digest
     * @return 64-character lowercase hex SHA-256 digest
     */
    private static String computeRequestDigest(
            ContextQuery query,
            List<ContextComponent> components,
            long grantRevision,
            String catalogDigest) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", query.sessionId().value());
        m.put("branchId", query.branchId().value());
        m.put("head", StoreCodec.encodeHead(query.head()));
        m.put("model", StoreCodec.encodeModelSelection(query.model()));
        m.put("policy", StoreCodec.encodeContextPolicy(query.policy()));
        m.put("grantRevision", Long.toString(grantRevision));
        m.put("catalogDigest", catalogDigest);
        query.cacheRef().ifPresent(c -> m.put("cacheRef", c));
        List<Object> compList = new ArrayList<>();
        for (ContextComponent c : components) {
            if (c.included()) {
                compList.add(List.of(c.kind(), c.refId(), c.sourceVersion()));
            }
        }
        m.put("components", compList);
        return Validation.sha256Hex(CanonicalJson.encode(m));
    }

    /**
     * Returns the current frozen tool catalog digest.
     *
     * @return 64-character lowercase hex digest
     */
    private String currentCatalogDigest() {
        if (tools instanceof FrozenRegistry fr && fr.isFrozen()) {
            return fr.catalogDigest();
        }
        return Validation.sha256Hex("external-registry");
    }

    /**
     * Looks up a snapshot owned by {@code scope}, failing with {@code NOT_FOUND} if absent or foreign.
     *
     * @param scope authenticated store scope
     * @param id snapshot identifier
     * @param traceId safe correlation identifier
     * @return owned stored context
     */
    private StoredContext requireOwnedSnapshot(StoreScope scope, SnapshotId id, String traceId) {
        StoredContext sc = snapshots.get(id);
        if (sc == null || !sc.partitionDigest().equals(ScopeChecks.partitionDigest(scope))) {
            throw ScopeChecks.exception("NOT_FOUND", "Context snapshot not found", false, traceId);
        }
        return sc;
    }

    /**
     * Resolved executable run context pairing the immutable snapshot with its chronological history.
     *
     * @param snapshot bound executable context snapshot
     * @param history ordered branch messages with current input last
     */
    public record ResolvedRunContext(ContextSnapshot snapshot, List<Message> history) {}

    /** Internal stored context snapshot with ownership, executability, and compacted-range tracking. */
    private record StoredContext(
            String partitionDigest,
            boolean executable,
            ContextSnapshot snapshot,
            List<Message> history,
            Set<String> compactedRanges) {
        /**
         * Returns a copy of this stored context with an updated {@link ContextSnapshot}.
         *
         * @param updated updated snapshot
         * @return updated record
         */
        private StoredContext withSnapshot(ContextSnapshot updated) {
            return new StoredContext(partitionDigest, executable, updated, history, compactedRanges);
        }
    }
}
