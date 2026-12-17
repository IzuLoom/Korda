package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Filter and grouping specification for {@link UsageService#breakdown(UsageQuery, io.github.izuloom.korda.harness.CallContext)}.
 *
 * @param scope authorization and aggregation scope
 * @param options watermark, descendant inclusion, and time-range options
 * @param groupBy dimension along which to partition the breakdown
 */
public record UsageQuery(
        UsageScope scope,
        RollupOptions options,
        Grouping groupBy) {
    /** Validates that scope, options, and grouping are non-null. */
    public UsageQuery {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(options, "options");
        Validation.requireNonNull(groupBy, "groupBy");
    }
}
