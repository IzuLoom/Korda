package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Map;

/**
 * Watermark-consistent usage rollup summary for a scope and half-open UTC time range.
 *
 * <p>{@code knownTotals}, {@code provisional}, and {@code byModel} report generation-only
 * ({@link Operation#GENERATE}) totals, while {@code byOperation} reports each operation in its
 * own units without cross-unit addition.</p>
 *
 * @param scope queried authorization and aggregation scope
 * @param from inclusive UTC lower bound on attempt submission time
 * @param to exclusive UTC upper bound on attempt submission time
 * @param asOfSeq ledger sequence watermark at which the summary was evaluated
 * @param observedAttempts count of distinct physical attempts observed in scope
 * @param confirmedAttempts count of distinct physical attempts with authoritative confirmation
 * @param unresolvedAttempts count of identified physical attempts lacking terminal confirmation
 * @param knownTotals confirmed generation-only scalar subtotals
 * @param provisional provisional or disputed generation-only scalar subtotals
 * @param coverage overall completeness classification for the queried view
 * @param byModel generation-only confirmed totals partitioned by resolved or requested model
 * @param byOperation confirmed totals partitioned by operation in each operation's own units
 * @param revision captured ledger watermark revision
 */
public record UsageSummary(
        UsageScope scope,
        Instant from,
        Instant to,
        long asOfSeq,
        long observedAttempts,
        long confirmedAttempts,
        long unresolvedAttempts,
        UsageTotals knownTotals,
        UsageTotals provisional,
        Coverage coverage,
        Map<ModelRef, UsageTotals> byModel,
        Map<Operation, UsageTotals> byOperation,
        long revision) {
    /** Validates non-null components, time range ordering, nonnegative counters, and copies maps. */
    public UsageSummary {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(from, "from");
        Validation.requireNonNull(to, "to");
        if (to.isBefore(from)) {
            throw new IllegalArgumentException("to must not be before from");
        }
        Validation.requireNonNegative(asOfSeq, "asOfSeq");
        Validation.requireNonNegative(observedAttempts, "observedAttempts");
        Validation.requireNonNegative(confirmedAttempts, "confirmedAttempts");
        Validation.requireNonNegative(unresolvedAttempts, "unresolvedAttempts");
        Validation.requireNonNull(knownTotals, "knownTotals");
        Validation.requireNonNull(provisional, "provisional");
        Validation.requireNonNull(coverage, "coverage");
        byModel = Validation.copyOrderedMap(byModel, "byModel");
        byOperation = Validation.copyOrderedMap(byOperation, "byOperation");
        Validation.requireNonNegative(revision, "revision");
    }
}
