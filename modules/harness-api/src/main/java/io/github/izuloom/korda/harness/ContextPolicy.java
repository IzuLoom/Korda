package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Policy governing context composition, token budget reserves, truncation, and compaction.
 *
 * @param version non-blank context policy version identifier
 * @param reservedOutput nonnegative token count reserved for model output
 * @param safetyMargin nonnegative token safety margin subtracted from available input capacity
 * @param hardLimit whether unknown exact coverage or budget overflow blocks admission
 * @param allowCompaction whether authorized context compaction may be invoked
 * @param maxRetrievalItems nonnegative maximum number of retrieval items included in context
 */
public record ContextPolicy(
        String version,
        long reservedOutput,
        long safetyMargin,
        boolean hardLimit,
        boolean allowCompaction,
        int maxRetrievalItems) {

    /** Validates policy version and nonnegative budget and item limits synchronously. */
    public ContextPolicy {
        Validation.requireNonBlank(version, "version");
        Validation.requireNonNegative(reservedOutput, "reservedOutput");
        Validation.requireNonNegative(safetyMargin, "safetyMargin");
        Validation.requireNonNegative(maxRetrievalItems, "maxRetrievalItems");
    }
}
