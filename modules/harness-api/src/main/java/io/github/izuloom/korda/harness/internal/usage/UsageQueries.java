package io.github.izuloom.korda.harness.internal.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.CallUsage;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.FieldSubtotal;
import io.github.izuloom.korda.harness.usage.Grouping;
import io.github.izuloom.korda.harness.usage.Operation;
import io.github.izuloom.korda.harness.usage.Purpose;
import io.github.izuloom.korda.harness.usage.RawUsageRef;
import io.github.izuloom.korda.harness.usage.RollupOptions;
import io.github.izuloom.korda.harness.usage.TokenVector;
import io.github.izuloom.korda.harness.usage.UsageAccess;
import io.github.izuloom.korda.harness.usage.UsageBreakdown;
import io.github.izuloom.korda.harness.usage.UsageFactId;
import io.github.izuloom.korda.harness.usage.UsageQuery;
import io.github.izuloom.korda.harness.usage.UsageScope;
import io.github.izuloom.korda.harness.usage.UsageSummary;
import io.github.izuloom.korda.harness.usage.UsageTotals;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Watermark-consistent read and aggregation queries for {@link DefaultUsageLedger}.
 *
 * <p>Enforces fail-closed {@link UsageAccess} authorization on every read, separates generation
 * totals from other operations, performs checked 64-bit subtotal arithmetic, and resolves physical
 * facts via set union at one pinned watermark.</p>
 */
public final class UsageQueries {
    /** Default and fixed page size for {@link io.github.izuloom.korda.harness.usage.UsageService#attempts}. */
    public static final int ATTEMPTS_PAGE_SIZE = 50;

    /** Reserved grouping key for opaque blind-spot gaps lacking a physical dimension. */
    public static final String GAP_GROUP_KEY = "~gap";

    private static final SessionId UNKNOWN_SESSION = new SessionId("unknown");

    /** Prevents instantiation of this static utility class. */
    private UsageQueries() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Authorizes {@code caller} against {@code scope} via {@code access.permits(scope, raw, caller)},
     * failing closed with {@code DENIED} on namespace mismatch, {@code false}, {@code null}, or error.
     *
     * @param access host authorization callback
     * @param scope target usage scope
     * @param raw {@code true} for auditor raw access, {@code false} for summary/event reads
     * @param caller authenticated caller context
     * @return stage completing normally when permitted, or exceptionally with {@code DENIED}
     */
    public static CompletionStage<Void> authorize(
            UsageAccess access,
            UsageScope scope,
            boolean raw,
            CallContext caller) {
        if (!caller.namespace().equals(scope.namespace())) {
            return CompletableFuture.failedFuture(
                    UsageProblems.exception("DENIED", "Caller namespace does not match target scope", caller));
        }
        CompletionStage<Boolean> check;
        try {
            check = access.permits(scope, raw, caller);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(
                    UsageProblems.exception("DENIED", "Authorization check failed", caller));
        }
        if (check == null) {
            return CompletableFuture.failedFuture(
                    UsageProblems.exception("DENIED", "Authorization check returned null", caller));
        }
        return check.handle((allowed, err) -> {
            if (err != null || !Boolean.TRUE.equals(allowed)) {
                throw UsageProblems.exception("DENIED", "Access denied for requested usage scope", caller);
            }
            return (Void) null;
        });
    }

    /**
     * Authorizes every distinct scope in {@code scopes} sequentially/conjunctively so no partial
     * unauthorized counts are ever exposed.
     *
     * @param access host authorization callback
     * @param scopes distinct scopes to authorize
     * @param caller authenticated caller context
     * @return stage completing only if every scope is authorized
     */
    public static CompletionStage<Void> authorizeAll(
            UsageAccess access,
            Set<UsageScope> scopes,
            CallContext caller) {
        CompletionStage<Void> chain = CompletableFuture.completedFuture(null);
        for (UsageScope scope : scopes) {
            chain = chain.thenCompose(ignored -> authorize(access, scope, false, caller));
        }
        return chain;
    }

    /**
     * Builds a {@link CallUsage} view for {@code id} at {@code watermark}.
     *
     * @param state caught-up ledger state (caller holds state monitor)
     * @param id logical model call identifier
     * @param watermark pinned ledger watermark
     * @return computed {@link CallUsage}
     */
    public static CallUsage computeCallUsage(
            UsageLedgerState state,
            ModelCallId id,
            long watermark) {
        UsageLedgerState.CallMetadata meta = state.calls().get(id);
        List<ResolvedFact> resolved = resolveFacts(
                state, state.factsForCall(id), watermark, Instant.MIN, Instant.MAX);
        resolved.sort(Comparator.comparing((ResolvedFact f) -> f.initialSubmittedAt())
                .thenComparing(f -> f.attemptId().value()));

        List<AttemptId> attempts = new ArrayList<>(resolved.size());
        List<TokenVector> confirmedVectors = new ArrayList<>();
        long missingAttempts = 0L;
        for (ResolvedFact rf : resolved) {
            attempts.add(rf.attemptId());
            if (rf.confirmedForKnown()) {
                confirmedVectors.add(rf.effectiveAttempt().tokenVector());
            } else {
                missingAttempts++;
            }
        }

        UsageLedgerState.AdoptionRecord adoption = state.adoptions().get(id);
        Optional<AttemptId> selected = (adoption != null && adoption.adoptionSeq() <= watermark)
                ? Optional.of(adoption.attemptId())
                : Optional.empty();

        UsageTotals knownUsage = aggregateVectors(confirmedVectors, true);
        return new CallUsage(
                id,
                meta.scope().runId().orElseThrow(),
                meta.agentId(),
                meta.purpose(),
                attempts,
                selected,
                knownUsage,
                missingAttempts);
    }

    /**
     * Computes one page of up to 50 {@link AttemptUsage} records for {@code id}, ordered by
     * {@code (submittedAt, attemptId)}.
     *
     * @param partition ledger partition identifier
     * @param state caught-up ledger state (caller holds state monitor)
     * @param id logical model call identifier
     * @param cursorData optional decoded exclusive cursor
     * @param watermark pinned ledger watermark
     * @param caller authenticated caller context
     * @return immutable {@link Page} of attempts
     */
    public static Page<AttemptUsage> computeAttemptsPage(
            String partition,
            UsageLedgerState state,
            ModelCallId id,
            Optional<UsageCodec.AttemptsCursorData> cursorData,
            long watermark,
            CallContext caller) {
        List<ResolvedFact> resolved = resolveFacts(
                state, state.factsForCall(id), watermark, Instant.MIN, Instant.MAX);
        resolved.sort(Comparator.comparing((ResolvedFact f) -> f.initialSubmittedAt())
                .thenComparing(f -> f.attemptId().value()));

        List<AttemptUsage> filtered = new ArrayList<>();
        for (ResolvedFact rf : resolved) {
            AttemptUsage att = rf.effectiveAttempt();
            if (cursorData.isPresent()) {
                UsageCodec.AttemptsCursorData cd = cursorData.get();
                int timeCmp = att.timings().submittedAt().compareTo(cd.submittedAt());
                if (timeCmp < 0 || (timeCmp == 0 && att.attemptId().value().compareTo(cd.attemptId().value()) <= 0)) {
                    continue;
                }
            }
            filtered.add(att);
        }

        boolean hasMore = filtered.size() > ATTEMPTS_PAGE_SIZE;
        List<AttemptUsage> pageItems = hasMore
                ? List.copyOf(filtered.subList(0, ATTEMPTS_PAGE_SIZE))
                : List.copyOf(filtered);

        Optional<Cursor> next = Optional.empty();
        if (hasMore && !pageItems.isEmpty()) {
            AttemptUsage last = pageItems.get(pageItems.size() - 1);
            next = Optional.of(UsageCodec.encodeAttemptsCursor(
                    partition, id, caller, watermark, last.timings().submittedAt(), last.attemptId()));
        }
        return new Page<>(pageItems, next, watermark);
    }

    /**
     * Collects all distinct participating scopes and computes the {@link UsageSummary} candidate
     * for {@code scope} and {@code options}.
     *
     * @param state caught-up ledger state (caller holds state monitor)
     * @param scope target scope
     * @param options rollup options
     * @param watermark validated ledger watermark
     * @return summary paired with all participating scopes requiring authorization
     */
    public static AuthorizedSummary computeSummary(
            UsageLedgerState state,
            UsageScope scope,
            RollupOptions options,
            long watermark) {
        Instant from = options.from().orElse(Instant.MIN);
        Instant to = options.to().orElse(Instant.MAX);

        Selection sel = selectForScope(state, scope, options.includeChildren(), watermark, from, to);
        UsageSummary summary = summarizeSelection(scope, from, to, watermark, sel.facts(), sel.gaps());
        return new AuthorizedSummary(summary, collectRequiredScopes(scope, sel.facts(), sel.gaps()));
    }

    /**
     * Computes a grouped {@link UsageBreakdown} for {@code query} at {@code watermark}.
     *
     * @param state caught-up ledger state (caller holds state monitor)
     * @param query breakdown query
     * @param watermark validated ledger watermark
     * @return breakdown paired with all participating scopes requiring authorization
     */
    public static AuthorizedBreakdown computeBreakdown(
            UsageLedgerState state,
            UsageQuery query,
            long watermark) {
        UsageScope scope = query.scope();
        RollupOptions options = query.options();
        Grouping groupBy = query.groupBy();
        Instant from = options.from().orElse(Instant.MIN);
        Instant to = options.to().orElse(Instant.MAX);

        Selection sel = selectForScope(state, scope, options.includeChildren(), watermark, from, to);

        Map<String, List<ResolvedFact>> factsByKey = new TreeMap<>();
        Map<String, List<UsageLedgerState.GapRecord>> gapsByKey = new TreeMap<>();

        for (ResolvedFact rf : sel.facts()) {
            String key = groupKeyForFact(rf, groupBy);
            factsByKey.computeIfAbsent(key, k -> new ArrayList<>()).add(rf);
            gapsByKey.putIfAbsent(key, new ArrayList<>());
        }
        for (UsageLedgerState.GapRecord gap : sel.gaps()) {
            String key = groupKeyForGap(gap, groupBy);
            gapsByKey.computeIfAbsent(key, k -> new ArrayList<>()).add(gap);
            factsByKey.putIfAbsent(key, new ArrayList<>());
        }

        Map<String, UsageSummary> groups = new LinkedHashMap<>();
        for (String key : factsByKey.keySet()) {
            groups.put(
                    key,
                    summarizeSelection(
                            scope,
                            from,
                            to,
                            watermark,
                            factsByKey.get(key),
                            gapsByKey.get(key)));
        }

        UsageBreakdown breakdown = new UsageBreakdown(groups, watermark);
        return new AuthorizedBreakdown(breakdown, collectRequiredScopes(scope, sel.facts(), sel.gaps()));
    }

    /**
     * Resolves the scope to check for an auditor {@code raw(factId, auditor)} lookup.
     *
     * @param state caught-up ledger state (caller holds state monitor)
     * @param factId queried fact ID
     * @param auditor authenticated auditor context
     * @return scope to authorize via {@code UsageAccess.permits(scope, true, auditor)}
     */
    public static UsageScope scopeForRawLookup(
            UsageLedgerState state,
            UsageFactId factId,
            CallContext auditor) {
        UsageLedgerState.RawRecord raw = state.rawRefs().get(factId);
        if (raw != null) {
            return raw.scope();
        }
        UsageLedgerState.FactRecord fact = state.facts().get(factId);
        if (fact != null) {
            return fact.scope();
        }
        return new UsageScope(UNKNOWN_SESSION, Optional.empty(), Optional.empty(), auditor.namespace());
    }

    /**
     * Completes an already-authorized auditor raw lookup, enforcing expiration ({@code GONE}).
     *
     * @param state caught-up ledger state (caller holds state monitor)
     * @param factId queried fact ID
     * @param clock UTC clock for expiry evaluation
     * @param auditor authenticated auditor context
     * @return non-expired {@link RawUsageRef}
     */
    public static RawUsageRef resolveAuthorizedRaw(
            UsageLedgerState state,
            UsageFactId factId,
            Clock clock,
            CallContext auditor) {
        UsageLedgerState.RawRecord raw = state.rawRefs().get(factId);
        if (raw == null) {
            throw UsageProblems.exception("NOT_FOUND", "No raw usage reference recorded for fact", auditor);
        }
        RawUsageRef ref = raw.ref();
        if (!ref.expiresAt().isAfter(clock.instant())) {
            throw UsageProblems.exception("GONE", "Raw usage reference has expired under retention policy", auditor);
        }
        return ref;
    }

    /**
     * Resolves the scope for a {@code run(runId, ...)} query from recorded lineage, or falls back to
     * an authorization-checked scope in the caller's namespace when the run has no observations yet.
     *
     * @param state caught-up ledger state (caller holds state monitor)
     * @param runId queried run ID
     * @param caller authenticated caller context
     * @return scope for authorization and rollup
     */
    public static UsageScope scopeForRun(UsageLedgerState state, RunId runId, CallContext caller) {
        UsageLedgerState.RunLineage lineage = state.runLineages().get(runId);
        if (lineage != null) {
            return new UsageScope(lineage.sessionId(), Optional.of(runId), Optional.empty(), lineage.namespace());
        }
        return new UsageScope(UNKNOWN_SESSION, Optional.of(runId), Optional.empty(), caller.namespace());
    }

    /**
     * Resolves the scope for a {@code session(sessionId, ...)} query from recorded session facts,
     * gaps, or run lineages, falling back to an authorization-checked scope in the caller's
     * namespace when the session has no recorded observations yet.
     *
     * @param state caught-up ledger state (caller holds state monitor)
     * @param sessionId queried session ID
     * @param caller authenticated caller context
     * @return scope for authorization and rollup
     */
    public static UsageScope scopeForSession(UsageLedgerState state, SessionId sessionId, CallContext caller) {
        for (UsageFactId fid : state.factsForSession(sessionId)) {
            UsageLedgerState.FactRecord f = state.facts().get(fid);
            if (f != null) {
                return new UsageScope(sessionId, Optional.empty(), Optional.empty(), f.scope().namespace());
            }
        }
        for (UsageFactId gid : state.gapsForSession(sessionId)) {
            UsageLedgerState.GapRecord g = state.gaps().get(gid);
            if (g != null) {
                return new UsageScope(sessionId, Optional.empty(), Optional.empty(), g.scope().namespace());
            }
        }
        for (UsageLedgerState.RunLineage lineage : state.runLineages().values()) {
            if (lineage.sessionId().equals(sessionId)) {
                return new UsageScope(sessionId, Optional.empty(), Optional.empty(), lineage.namespace());
            }
        }
        return new UsageScope(sessionId, Optional.empty(), Optional.empty(), caller.namespace());
    }

    /**
     * Validates and pins the query watermark against {@code committedSeq}.
     *
     * @param requested optional caller-requested watermark
     * @param committedSeq current committed watermark
     * @param caller caller context
     * @return validated pinned watermark
     */
    public static long resolveWatermark(OptionalLong requested, long committedSeq, CallContext caller) {
        if (requested.isEmpty()) {
            return committedSeq;
        }
        long asOf = requested.getAsLong();
        if (asOf > committedSeq) {
            throw UsageProblems.exception(
                    "INVALID_WATERMARK",
                    "Requested watermark exceeds committed ledger head",
                    caller);
        }
        return asOf;
    }

    /** Selects matching facts and gaps for {@code scope}, {@code includeChildren}, {@code watermark}, and {@code [from, to)}. */
    private static Selection selectForScope(
            UsageLedgerState state,
            UsageScope scope,
            boolean includeChildren,
            long watermark,
            Instant from,
            Instant to) {
        Set<UsageFactId> candidateFacts;
        Set<UsageFactId> candidateGaps;

        if (scope.modelCallId().isPresent()) {
            ModelCallId cid = scope.modelCallId().get();
            candidateFacts = state.factsForCall(cid);
            candidateGaps = state.gapsForCall(cid);
        } else if (scope.runId().isPresent()) {
            RunId rid = scope.runId().get();
            candidateFacts = state.factsForRun(rid, includeChildren);
            candidateGaps = state.gapsForRun(rid, includeChildren);
        } else {
            SessionId sid = scope.sessionId();
            if (includeChildren) {
                candidateFacts = state.factsForSession(sid);
                candidateGaps = state.gapsForSession(sid);
            } else {
                // Session scope with includeChildren=false selects only root runs (empty ancestorRunIds).
                Set<UsageFactId> rootFacts = new LinkedHashSet<>();
                for (UsageFactId fid : state.factsForSession(sid)) {
                    UsageLedgerState.FactRecord f = state.facts().get(fid);
                    if (f != null && f.ancestorRunIds().isEmpty()) {
                        rootFacts.add(fid);
                    }
                }
                Set<UsageFactId> rootGaps = new LinkedHashSet<>();
                for (UsageFactId gid : state.gapsForSession(sid)) {
                    UsageLedgerState.GapRecord g = state.gaps().get(gid);
                    if (g != null && g.ancestorRunIds().isEmpty()) {
                        rootGaps.add(gid);
                    }
                }
                candidateFacts = rootFacts;
                candidateGaps = rootGaps;
            }
        }

        // Filter strictly by namespace + session match as defense-in-depth.
        Set<UsageFactId> scopedFacts = new LinkedHashSet<>();
        for (UsageFactId fid : candidateFacts) {
            UsageLedgerState.FactRecord f = state.facts().get(fid);
            if (f != null
                    && f.scope().namespace().equals(scope.namespace())
                    && f.scope().sessionId().equals(scope.sessionId())) {
                scopedFacts.add(fid);
            }
        }
        List<ResolvedFact> resolvedFacts = resolveFacts(state, scopedFacts, watermark, from, to);

        List<UsageLedgerState.GapRecord> matchedGaps = new ArrayList<>();
        for (UsageFactId gid : candidateGaps) {
            UsageLedgerState.GapRecord g = state.gaps().get(gid);
            if (g != null
                    && g.effectiveSeq() <= watermark
                    && g.scope().namespace().equals(scope.namespace())
                    && g.scope().sessionId().equals(scope.sessionId())
                    && inHalfOpenRange(g.observedAt(), from, to)) {
                matchedGaps.add(g);
            }
        }
        return new Selection(resolvedFacts, matchedGaps);
    }

    /** Resolves each distinct physical fact once at {@code watermark} within {@code [from, to)}. */
    private static List<ResolvedFact> resolveFacts(
            UsageLedgerState state,
            Set<UsageFactId> factIds,
            long watermark,
            Instant from,
            Instant to) {
        List<ResolvedFact> result = new ArrayList<>();
        for (UsageFactId fid : factIds) {
            UsageLedgerState.FactRecord fact = state.facts().get(fid);
            if (fact == null || fact.firstSeenSeq() > watermark) {
                continue;
            }
            if (!inHalfOpenRange(fact.initialSubmittedAt(), from, to)) {
                continue;
            }
            Optional<UsageLedgerState.RevisionSnapshot> authOpt = fact.authoritativeAt(watermark);
            if (authOpt.isPresent()) {
                UsageLedgerState.RevisionSnapshot snap = authOpt.get();
                AttemptUsage att = snap.attempt();
                boolean conflictAfter = fact.hasUnresolvedConflictAt(snap.effectiveSeq(), watermark);
                boolean disputedTotal = AttemptProjection.hasDisputedTotal(att.tokenVector());
                boolean hasPrimary = AttemptProjection.hasPrimaryConfirmedValue(fact.operation(), att.tokenVector());
                boolean confirmedForKnown = !disputedTotal && hasPrimary;
                Coverage effCov = conflictAfter ? Coverage.PARTIAL : att.coverage();
                AttemptUsage viewAtt = conflictAfter ? withPartialConflict(att) : att;
                result.add(new ResolvedFact(
                        fact.factId(),
                        fact.scope(),
                        fact.attemptId(),
                        fact.agentId(),
                        fact.operation(),
                        fact.purpose(),
                        fact.initialSubmittedAt(),
                        viewAtt,
                        confirmedForKnown,
                        effCov));
            } else {
                Optional<UsageLedgerState.PreviewSnapshot> prevOpt = fact.previewAt(watermark);
                if (prevOpt.isPresent()) {
                    AttemptUsage prev = prevOpt.get().attempt();
                    result.add(new ResolvedFact(
                            fact.factId(),
                            fact.scope(),
                            fact.attemptId(),
                            fact.agentId(),
                            fact.operation(),
                            fact.purpose(),
                            fact.initialSubmittedAt(),
                            prev,
                            false,
                            prev.coverage()));
                }
            }
        }
        return result;
    }

    /** Summarizes a resolved selection into one {@link UsageSummary}. */
    private static UsageSummary summarizeSelection(
            UsageScope scope,
            Instant from,
            Instant to,
            long watermark,
            List<ResolvedFact> facts,
            List<UsageLedgerState.GapRecord> gaps) {
        long observedAttempts = facts.size();
        long confirmedAttempts = 0L;
        long unresolvedAttempts = 0L;
        boolean anyPartial = false;
        boolean anyProvisionalValue = false;

        List<TokenVector> confirmedGenerate = new ArrayList<>();
        List<TokenVector> provisionalGenerate = new ArrayList<>();
        Map<ModelRef, List<TokenVector>> generateByModel = new LinkedHashMap<>();
        Map<Operation, List<TokenVector>> confirmedByOperation = new EnumMap<>(Operation.class);

        for (ResolvedFact rf : facts) {
            TokenVector vec = rf.effectiveAttempt().tokenVector();
            if (rf.confirmedForKnown()) {
                confirmedAttempts++;
                confirmedByOperation.computeIfAbsent(rf.operation(), k -> new ArrayList<>()).add(vec);
                if (rf.operation() == Operation.GENERATE) {
                    confirmedGenerate.add(vec);
                    ModelRef effectiveModel = rf.effectiveAttempt().resolvedModel()
                            .orElse(rf.effectiveAttempt().requestedModel());
                    generateByModel.computeIfAbsent(effectiveModel, k -> new ArrayList<>()).add(vec);
                }
                if (rf.coverage() != Coverage.COMPLETE) {
                    anyPartial = true;
                }
            } else {
                unresolvedAttempts++;
                anyPartial = true;
                if (AttemptProjection.hasAnyScalarValue(vec)) {
                    anyProvisionalValue = true;
                }
                if (rf.operation() == Operation.GENERATE) {
                    provisionalGenerate.add(vec);
                }
            }
        }

        UsageTotals knownTotals = aggregateVectors(confirmedGenerate, true);
        UsageTotals provisionalTotals = aggregateVectors(provisionalGenerate, false);

        Map<ModelRef, UsageTotals> byModel = new LinkedHashMap<>();
        for (Map.Entry<ModelRef, List<TokenVector>> e : generateByModel.entrySet()) {
            byModel.put(e.getKey(), aggregateVectors(e.getValue(), true));
        }

        Map<Operation, UsageTotals> byOperation = new LinkedHashMap<>();
        for (Map.Entry<Operation, List<TokenVector>> e : confirmedByOperation.entrySet()) {
            byOperation.put(e.getKey(), aggregateVectors(e.getValue(), true));
        }

        boolean anyOverflow = hasOverflow(knownTotals)
                || byOperation.values().stream().anyMatch(UsageQueries::hasOverflow);
        boolean hasGaps = !gaps.isEmpty();

        Coverage coverage;
        if (observedAttempts == 0L) {
            coverage = hasGaps ? Coverage.UNKNOWN : Coverage.COMPLETE;
        } else if (confirmedAttempts == 0L) {
            coverage = anyProvisionalValue ? Coverage.PARTIAL : Coverage.UNKNOWN;
        } else if (unresolvedAttempts == 0L && !hasGaps && !anyPartial && !anyOverflow) {
            coverage = Coverage.COMPLETE;
        } else {
            coverage = Coverage.PARTIAL;
        }

        return new UsageSummary(
                scope,
                from,
                to,
                watermark,
                observedAttempts,
                confirmedAttempts,
                unresolvedAttempts,
                knownTotals,
                provisionalTotals,
                coverage,
                byModel,
                byOperation,
                watermark);
    }

    /**
     * Aggregates a collection of {@link TokenVector}s into per-field {@link FieldSubtotal}s using
     * checked 64-bit arithmetic, isolating any overflow strictly to the affected field.
     *
     * @param vectors participating vectors
     * @param confirmedOnly {@code true} to exclude {@code ESTIMATED} counts from known sums
     * @return immutable {@link UsageTotals}
     */
    public static UsageTotals aggregateVectors(List<TokenVector> vectors, boolean confirmedOnly) {
        Map<String, FieldSubtotal> fields = new LinkedHashMap<>();
        for (String field : AttemptProjection.SCALAR_FIELDS) {
            long sum = 0L;
            long known = 0L;
            long missing = 0L;
            long inapplicable = 0L;
            boolean overflow = false;

            for (TokenVector vec : vectors) {
                Count c = AttemptProjection.getField(vec, field);
                if (c.state() == CountState.NOT_APPLICABLE) {
                    inapplicable++;
                } else if (c.value().isPresent() && (!confirmedOnly || c.state() != CountState.ESTIMATED)) {
                    known++;
                    if (!overflow) {
                        try {
                            sum = Math.addExact(sum, c.value().getAsLong());
                        } catch (ArithmeticException e) {
                            overflow = true;
                        }
                    }
                } else {
                    missing++;
                }
            }

            FieldSubtotal subtotal;
            if (overflow) {
                Problem problem = UsageProblems.problem(
                        "ARITHMETIC_OVERFLOW",
                        "Checked 64-bit subtotal overflowed for field " + field);
                subtotal = new FieldSubtotal(
                        OptionalLong.empty(), known, missing, inapplicable, Optional.of(problem));
            } else if (known == 0L && (missing > 0L || inapplicable > 0L)) {
                subtotal = new FieldSubtotal(
                        OptionalLong.empty(), 0L, missing, inapplicable, Optional.empty());
            } else {
                subtotal = new FieldSubtotal(
                        OptionalLong.of(sum), known, missing, inapplicable, Optional.empty());
            }
            fields.put(field, subtotal);
        }
        return new UsageTotals(fields);
    }

    /** Computes the breakdown group key for a physical fact. */
    private static String groupKeyForFact(ResolvedFact rf, Grouping groupBy) {
        return switch (groupBy) {
            case MODEL -> {
                ModelRef model = rf.effectiveAttempt().resolvedModel()
                        .orElse(rf.effectiveAttempt().requestedModel());
                yield UsageCodec.modelGroupKey(model);
            }
            case OPERATION -> rf.operation().name();
            case PURPOSE -> rf.purpose().name();
            case AGENT -> rf.agentId();
            case STATUS -> rf.effectiveAttempt().status().name();
        };
    }

    /** Computes the breakdown group key for a blind-spot gap. */
    private static String groupKeyForGap(UsageLedgerState.GapRecord gap, Grouping groupBy) {
        return switch (groupBy) {
            case MODEL, STATUS -> GAP_GROUP_KEY;
            case OPERATION -> gap.operation().name();
            case PURPOSE -> gap.purpose().name();
            case AGENT -> gap.agentId();
        };
    }

    /** Collects the top-level scope and every distinct participating run scope requiring authorization. */
    private static Set<UsageScope> collectRequiredScopes(
            UsageScope rootScope,
            List<ResolvedFact> facts,
            List<UsageLedgerState.GapRecord> gaps) {
        Set<UsageScope> scopes = new LinkedHashSet<>();
        scopes.add(rootScope);
        for (ResolvedFact rf : facts) {
            UsageScope runScope = new UsageScope(
                    rf.scope().sessionId(),
                    rf.scope().runId(),
                    Optional.empty(),
                    rf.scope().namespace());
            scopes.add(runScope);
        }
        for (UsageLedgerState.GapRecord g : gaps) {
            UsageScope runScope = new UsageScope(
                    g.scope().sessionId(),
                    g.scope().runId(),
                    Optional.empty(),
                    g.scope().namespace());
            scopes.add(runScope);
        }
        return scopes;
    }

    /** Evaluates half-open UTC range membership {@code [from, to)}. */
    private static boolean inHalfOpenRange(Instant timestamp, Instant from, Instant to) {
        return !timestamp.isBefore(from) && timestamp.isBefore(to);
    }

    /** Checks whether any field subtotal reported {@code ARITHMETIC_OVERFLOW}. */
    private static boolean hasOverflow(UsageTotals totals) {
        for (FieldSubtotal sub : totals.fields().values()) {
            if (sub.problem().isPresent()) {
                return true;
            }
        }
        return false;
    }

    /** Returns a copy of {@code att} downgraded to {@code PARTIAL} when a later conflict applies. */
    private static AttemptUsage withPartialConflict(AttemptUsage att) {
        List<String> reasons = new ArrayList<>(att.reasons());
        if (!reasons.contains(AttemptProjection.TERMINAL_CONFLICT)) {
            reasons.add(AttemptProjection.TERMINAL_CONFLICT);
        }
        return new AttemptUsage(
                att.scope(),
                att.modelCallId(),
                att.attemptId(),
                att.providerResponseId(),
                att.operation(),
                att.purpose(),
                att.requestedModel(),
                att.resolvedModel(),
                att.projectRef(),
                att.location(),
                att.status(),
                att.tokenVector(),
                att.timings(),
                att.rawRef(),
                att.revision(),
                Coverage.PARTIAL,
                reasons);
    }

    /**
     * Computed {@link UsageSummary} paired with all participating scopes to authorize.
     *
     * @param summary computed summary
     * @param requiredScopes distinct scopes requiring authorization
     */
    public record AuthorizedSummary(UsageSummary summary, Set<UsageScope> requiredScopes) {}

    /**
     * Computed {@link UsageBreakdown} paired with all participating scopes to authorize.
     *
     * @param breakdown computed breakdown
     * @param requiredScopes distinct scopes requiring authorization
     */
    public record AuthorizedBreakdown(UsageBreakdown breakdown, Set<UsageScope> requiredScopes) {}

    /** Internal matched selection of resolved physical facts and blind-spot gaps. */
    private record Selection(List<ResolvedFact> facts, List<UsageLedgerState.GapRecord> gaps) {}

    /** Internal resolved physical fact at one pinned watermark. */
    private record ResolvedFact(
            UsageFactId factId,
            UsageScope scope,
            AttemptId attemptId,
            String agentId,
            Operation operation,
            Purpose purpose,
            Instant initialSubmittedAt,
            AttemptUsage effectiveAttempt,
            boolean confirmedForKnown,
            Coverage coverage) {}
}
