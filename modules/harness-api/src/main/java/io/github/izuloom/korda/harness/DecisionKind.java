package io.github.izuloom.korda.harness;

/**
 * Decision outcome recorded for an {@link ApprovalDecision}.
 */
public enum DecisionKind {

    /** Denies execution and requires zero authorized uses. */
    DENY,

    /** Permits a single execution of the exact digested request. */
    ALLOW_ONCE,

    /** Permits a positive bounded number of executions under explicit host policy. */
    ALLOW_BOUNDED
}
