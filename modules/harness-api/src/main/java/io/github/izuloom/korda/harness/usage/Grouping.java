package io.github.izuloom.korda.harness.usage;

/**
 * Supported breakdown grouping dimensions for {@link UsageQuery}.
 */
public enum Grouping {
    /** Group by canonical JSON model key {@code [publisher, name, version]}. */
    MODEL,
    /** Group by case-sensitive {@link Operation} enum name. */
    OPERATION,
    /** Group by case-sensitive {@link Purpose} enum name. */
    PURPOSE,
    /** Group by exact originating agent identifier. */
    AGENT,
    /** Group by case-sensitive {@link AttemptStatus} enum name. */
    STATUS
}
