package io.github.izuloom.korda.workspace;

/**
 * Durable disposition reported after releasing a workspace lease.
 */
public enum ReleaseResult {
    /** Identity-checked deletion completed and was durably recorded as terminal. */
    RELEASED,
    /** Cleanup could not be proved complete or quarantine was requested; state is retained. */
    CLEANUP_PENDING
}
