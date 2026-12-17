package io.github.izuloom.korda.workspace;

/**
 * Disposition requested when releasing a workspace lease.
 */
public enum ReleaseMode {
    /** Request identity-verified removal of owned workspace roots after quiescence proof. */
    DISCARD,
    /** Explicitly deny reuse and retain state for administrator clearance. */
    QUARANTINE
}
