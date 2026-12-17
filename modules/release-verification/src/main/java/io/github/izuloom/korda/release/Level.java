package io.github.izuloom.korda.release;

/**
 * Workload intensity levels supplying fixed cumulative operation counts for count-based release
 * verification scenarios.
 *
 * <p>The constants supply cumulative counts 5,000, 10,000, 50,000, 100,000, and 1,000,000
 * respectively. {@link #NORMAL} is the default. Counts are global per scenario and are never
 * multiplied by worker count.
 *
 * <p>Enum names are stable and case-sensitive. Implicit {@code values()} returns all constants in
 * declaration order and {@code valueOf(String)} resolves exact names.
 */
public enum Level {
    /** Cumulative count of 5,000 operations. */
    VERY_LOW,
    /** Cumulative count of 10,000 operations. */
    LOW,
    /** Default cumulative count of 50,000 operations. */
    NORMAL,
    /** Cumulative count of 100,000 operations. */
    HIGH,
    /** Cumulative count of 1,000,000 operations. */
    VERY_HIGH
}
