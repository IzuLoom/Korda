package io.github.izuloom.korda.harness;

/**
 * Retry safety classification attached to a {@link ToolResult}.
 *
 * <p>A possibly dispatched mutating effect must never be automatically retried; ambiguous receipts
 * classify as {@link #RECONCILE_FIRST} or {@link #NEVER}.
 */
public enum RetryClass {
    /** Do not automatically retry this tool call under any circumstance. */
    NEVER,
    /** The call performed a side-effect-free read and may be safely retried within policy limits. */
    SAFE_READ,
    /** An effect may have been dispatched; reconcile downstream state before any retry decision. */
    RECONCILE_FIRST
}
