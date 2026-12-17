package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Trusted collector input capturing a physical attempt observation, stream chunk, result adoption,
 * or opaque coverage gap.
 *
 * <p>{@code ancestorRunIds} is ordered root-first, contains 0 to 32 unique run IDs, and excludes
 * the originating run. {@code agentId} must not equal the reserved gap key {@code ~gap}. A
 * {@code selectedResult=true} observation must identify a present physical {@code attempt}, and
 * an absent {@code attempt} requires a non-blank {@code gapReason}.</p>
 *
 * @param observationId unique identifier for this observation callback (1 to 128 ASCII identifier chars)
 * @param scope originating usage scope
 * @param ancestorRunIds immutable root-first list of unique ancestor run IDs (0 to 32 entries)
 * @param providerScope non-blank provider boundary binding backend, project, location, and API version
 * @param modelCallId logical model call identifier
 * @param agentId non-blank originating agent identifier (must not be {@code ~gap})
 * @param operation provider operation category
 * @param purpose functional purpose attributed to the call
 * @param attempt optional physical attempt payload; empty denotes an opaque blind-spot gap
 * @param source non-blank capture source identifier
 * @param sourceSeq nonnegative source-local sequence index (positive for {@link StreamMode#DELTA})
 * @param mode stream reporting semantics for this source
 * @param observedAt UTC timestamp when the observation was captured
 * @param authoritativeFinal whether this observation carries authoritative terminal provider evidence
 * @param selectedResult whether this observation marks the adopted result attempt for the logical call
 * @param gapReason optional non-blank explanation required when {@code attempt} is absent
 * @param unresolvedVector optional unattributed aggregate vector preserved outside physical totals
 */
public record UsageObservation(
        String observationId,
        UsageScope scope,
        List<RunId> ancestorRunIds,
        String providerScope,
        ModelCallId modelCallId,
        String agentId,
        Operation operation,
        Purpose purpose,
        Optional<AttemptUsage> attempt,
        String source,
        long sourceSeq,
        StreamMode mode,
        Instant observedAt,
        boolean authoritativeFinal,
        boolean selectedResult,
        Optional<String> gapReason,
        Optional<TokenVector> unresolvedVector) {
    /** Validates observation identifiers, lineage bounds, gap/selection invariants, and copies collections. */
    public UsageObservation {
        Validation.requireId(observationId, "observationId");
        Validation.requireNonNull(scope, "scope");
        ancestorRunIds = Validation.copyList(ancestorRunIds, "ancestorRunIds");
        if (ancestorRunIds.size() > 32) {
            throw new IllegalArgumentException("ancestorRunIds must contain at most 32 entries");
        }
        Set<RunId> seen = new HashSet<>(ancestorRunIds.size() * 2);
        RunId selfRun = scope.runId().orElse(null);
        for (RunId ancestor : ancestorRunIds) {
            if (!seen.add(ancestor)) {
                throw new IllegalArgumentException("ancestorRunIds must not contain duplicates");
            }
            if (selfRun != null && selfRun.equals(ancestor)) {
                throw new IllegalArgumentException("ancestorRunIds must not contain originating runId");
            }
        }
        Validation.requireNonBlank(providerScope, "providerScope");
        Validation.requireNonNull(modelCallId, "modelCallId");
        Validation.requireNonBlank(agentId, "agentId");
        if ("~gap".equals(agentId)) {
            throw new IllegalArgumentException("agentId must not equal reserved key ~gap");
        }
        Validation.requireNonNull(operation, "operation");
        Validation.requireNonNull(purpose, "purpose");
        Validation.requireOptional(attempt, "attempt");
        Validation.requireNonBlank(source, "source");
        Validation.requireNonNegative(sourceSeq, "sourceSeq");
        Validation.requireNonNull(mode, "mode");
        Validation.requireNonNull(observedAt, "observedAt");
        Validation.requireOptional(gapReason, "gapReason");
        if (gapReason.isPresent()) {
            Validation.requireNonBlank(gapReason.get(), "gapReason");
        }
        Validation.requireOptional(unresolvedVector, "unresolvedVector");
        if (selectedResult && attempt.isEmpty()) {
            throw new IllegalArgumentException("selectedResult=true requires a present attempt");
        }
        if (attempt.isEmpty() && gapReason.isEmpty()) {
            throw new IllegalArgumentException("Observation without attempt requires a gapReason");
        }
    }
}
