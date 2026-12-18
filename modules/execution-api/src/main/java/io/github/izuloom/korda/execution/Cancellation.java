package io.github.izuloom.korda.execution;

/**
 * Proven status returned in a {@link CancelAck}, distinguishing durable registration, target
 * receipt, verified termination, prior natural completion, and uncertain delivery.
 */
public enum Cancellation {
    /** Stop request was durably recorded in the journal before target receipt was confirmed. */
    REGISTERED,
    /** Target execution confirmed receipt of the stop request. */
    RECEIVED,
    /** Execution was proven stopped as a result of the cancellation. */
    STOPPED,
    /** Execution had already settled with a natural or prior terminal outcome. */
    ALREADY_FINISHED,
    /** Delivery or target stop status could not be proven and requires reconciliation. */
    UNKNOWN
}
