package io.github.izuloom.korda.release;

/**
 * Optimization direction for comparing a JMH benchmark score against a decimal threshold.
 *
 * <p>{@link #LOWER} passes when the observed score is less than or equal to the threshold.
 * {@link #HIGHER} passes when the observed score is greater than or equal to the threshold.
 * Comparisons use exact decimal ordering including equality.
 *
 * <p>Enum names are stable and case-sensitive. Implicit {@code values()} returns all constants in
 * declaration order and {@code valueOf(String)} resolves exact names.
 */
public enum Direction {
    /** Observed score passes when less than or equal to the declared threshold. */
    LOWER,
    /** Observed score passes when greater than or equal to the declared threshold. */
    HIGHER
}
