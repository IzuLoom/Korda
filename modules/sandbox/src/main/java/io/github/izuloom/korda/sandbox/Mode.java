package io.github.izuloom.korda.sandbox;

/**
 * Execution reuse mode requested for a sandbox lease.
 *
 * <p>{@link #ONE_SHOT} permits at most one launch attempt. {@link #REUSABLE} requires a separate
 * verified {@link Feature#REUSE} guarantee before returning a lease to {@link Phase#READY}.
 */
public enum Mode {
    /** Lease admits at most one launch attempt before transitioning to terminal cleanup. */
    ONE_SHOT,
    /** Lease may admit sequential launches when {@link Feature#REUSE} is enforced and prior processes close cleanly. */
    REUSABLE
}
