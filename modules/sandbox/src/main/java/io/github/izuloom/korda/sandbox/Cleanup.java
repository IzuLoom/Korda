package io.github.izuloom.korda.sandbox;

/**
 * Terminal or pending cleanup disposition reported by {@link CleanupReceipt}.
 *
 * <p>{@link #CLEAN} requires complete release and verified evidence. {@link #CLEANUP_PENDING}
 * quarantines the reservation and blocks reuse until independent reconciliation proves emptiness.
 */
public enum Cleanup {
    /** All process, group, and authority obligations are verified clean and released. */
    CLEAN,
    /** One or more cleanup obligations remain unconfirmed and the reservation is quarantined. */
    CLEANUP_PENDING
}
