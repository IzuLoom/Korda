package io.github.izuloom.korda.device;

/**
 * Observable status of an explicit DEV-C01 cancellation request.
 *
 * <p>Constants are serialized strictly by spelled name, never by ordinal, and no state transition
 * may be inferred without independent evidence.
 */
public enum CancelState {
    /** Cancellation intent has been authorized and recorded locally. */
    REGISTERED,
    /** Cancellation request delivery to the target endpoint has been confirmed. */
    DELIVERED,
    /** Reliable method-specific evidence confirms the target work physically stopped. */
    STOPPED,
    /** The target invocation had already completed prior to cancellation taking effect. */
    FINISHED,
    /** Insufficient evidence exists to establish the outcome of the cancellation request. */
    UNKNOWN
}
