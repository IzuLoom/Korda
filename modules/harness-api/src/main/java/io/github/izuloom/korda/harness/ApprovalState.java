package io.github.izuloom.korda.harness;

/**
 * Lifecycle state of an approval grant.
 */
public enum ApprovalState {

    /** Awaiting a caller decision. */
    PENDING,

    /** Approved with remaining uses available before expiry. */
    ALLOWED,

    /** Explicitly denied by an authorized decider. */
    DENIED,

    /** Revoked after issuance to block further consumption. */
    REVOKED,

    /** Expired before consumption or decision. */
    EXPIRED,

    /** All authorized uses have been consumed. */
    CONSUMED
}
