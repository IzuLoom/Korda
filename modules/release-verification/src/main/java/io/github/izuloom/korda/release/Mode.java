package io.github.izuloom.korda.release;

/**
 * Execution completion mode for a release verification scenario.
 *
 * <p>{@link #ONCE} performs one operation with one worker and no pacing rate, {@link #COUNT}
 * reaches the target operation count, {@link #DURATION} meets the elapsed-time and minimum success
 * rules, and {@link #BOTH} requires both target count and elapsed duration. {@link #COUNT} is the
 * default.
 *
 * <p>Enum names are stable and case-sensitive. Implicit {@code values()} returns all constants in
 * declaration order and {@code valueOf(String)} resolves exact names.
 */
public enum Mode {
    /** Executes exactly one operation with one worker and no pacing rate. */
    ONCE,
    /** Executes until the configured cumulative operation count succeeds. */
    COUNT,
    /** Executes for the configured elapsed duration requiring at least one success. */
    DURATION,
    /** Executes until both the configured cumulative count and elapsed duration are satisfied. */
    BOTH
}
