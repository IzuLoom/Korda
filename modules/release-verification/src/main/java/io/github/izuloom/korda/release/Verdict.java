package io.github.izuloom.korda.release;

/**
 * Closed-set adjudication verdict for release verification evidence and gate decisions.
 *
 * <p>{@link #PASS} is the only promotable result. A verified failure ({@link #FAIL}) overrides any
 * incomplete observation. Missing, expired, skipped, cancelled, or unconfirmed facts otherwise
 * yield {@link #INCOMPLETE}.
 *
 * <p>Enum names are stable and case-sensitive. Implicit {@code values()} returns all constants in
 * declaration order and {@code valueOf(String)} resolves exact names.
 */
public enum Verdict {
    /** Every required observation is complete, fresh, verified, and passing. */
    PASS,
    /** One or more verified failures, conflicts, or threshold violations occurred. */
    FAIL,
    /** Observations are missing, expired, skipped, cancelled, or unconfirmed without failure. */
    INCOMPLETE
}
