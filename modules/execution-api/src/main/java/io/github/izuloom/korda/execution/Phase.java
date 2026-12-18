package io.github.izuloom.korda.execution;

/**
 * Durable lifecycle phase of an execution recorded on the target journal under fenced CAS.
 *
 * <p>{@link #RECORDED} is terminal for the execution's process lifecycle.
 */
public enum Phase {
    /** Execution specification was evaluated and persisted as an approved plan candidate. */
    PLANNED,
    /** Plan evaluation denied execution with no usable reservation grant. */
    REJECTED,
    /** Approved submission was durably reserved and is waiting for an execution slot. */
    QUEUED,
    /** Durable launch intent was committed prior to process creation. */
    STARTING,
    /** Target process identity was verified and process observation is active. */
    RUNNING,
    /** Cooperative or forced termination has been initiated. */
    STOPPING,
    /** Process ended; draining output, verifying cleanup, and collecting artifacts. */
    FINALIZING,
    /** Terminal receipt and event have been durably committed. */
    RECORDED
}
