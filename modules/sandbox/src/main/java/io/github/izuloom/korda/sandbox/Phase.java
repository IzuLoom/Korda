package io.github.izuloom.korda.sandbox;

/**
 * Observable lifecycle phases of a {@link SandboxLease} in declaration order.
 *
 * <p>A proven {@link Mode#REUSABLE} lease may return from {@link #ACTIVE} to {@link #READY} only
 * after full process cleanup. Any failed creation after {@link #PLANNED} still owes compensation.
 */
public enum Phase {
    /** Reservation intent has been journaled prior to host group allocation. */
    PLANNED,
    /** Host group identity has been reserved and journaled. */
    CREATED,
    /** Runtime policy and backend preparation are verified and ready for launch. */
    READY,
    /** One sandboxed process has been confirmed and handed off to the caller. */
    ACTIVE,
    /** Admission is sealed and termination or drain of active workload members is in progress. */
    STOPPING,
    /** No workload members remain active and the lease awaits final cleanup and revocation. */
    STOPPED,
    /** All resources are cleaned, authority is revoked, and a CLEAN receipt is durable. */
    DESTROYED
}
