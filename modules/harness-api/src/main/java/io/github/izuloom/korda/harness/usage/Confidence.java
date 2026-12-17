package io.github.izuloom.korda.harness.usage;

/**
 * Precision level of a calculated {@link ContextBudget}.
 */
public enum Confidence {
    /** All required capacity bounds and the exact request count were officially measured. */
    EXACT,
    /** Remaining capacity is an upper bound because one or more required bounds were absent. */
    UPPER_BOUND,
    /** Available capacity cannot be determined because required bounds or exact counts are missing. */
    UNKNOWN
}
