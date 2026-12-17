package io.github.izuloom.korda.harness;

/**
 * Approval gating policy declared by a tool definition.
 */
public enum ApprovalMode {

    /** No interactive approval is required; permitted only for read-only tools. */
    NEVER,

    /** Each invocation requires a single-use approval decision. */
    ONCE,

    /** Invocations may consume a bounded multi-use approval grant under explicit host policy. */
    BOUNDED
}
