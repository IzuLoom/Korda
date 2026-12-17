package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Map;

/**
 * Watermark-consistent grouped breakdown returned by {@link UsageService#breakdown(UsageQuery, io.github.izuloom.korda.harness.CallContext)}.
 *
 * @param groups immutable map of disjoint grouping keys to their corresponding {@link UsageSummary}
 * @param asOfSeq nonnegative ledger sequence watermark shared across all returned groups
 */
public record UsageBreakdown(
        Map<String, UsageSummary> groups,
        long asOfSeq) {
    /** Validates non-blank group keys, nonnegative watermark, and defensively copies {@code groups}. */
    public UsageBreakdown {
        groups = Validation.copyOrderedMap(groups, "groups");
        for (String key : groups.keySet()) {
            Validation.requireNonBlank(key, "groups key");
        }
        Validation.requireNonNegative(asOfSeq, "asOfSeq");
    }
}
