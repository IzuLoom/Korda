package io.github.izuloom.korda.mcp;

/**
 * Result of requesting cancellation on a {@link ToolCall}.
 *
 * <p>None of these values asserts rollback or authorizes a business effect.
 */
public enum CancelStatus {
    /** Confirms that a cancellation signal was dispatched to the underlying operation. */
    REQUESTED,

    /** Indicates that the target peer or transport does not support cancellation control. */
    UNSUPPORTED,

    /** Indicates that the tool call had already resolved to a terminal outcome. */
    ALREADY_TERMINAL,

    /** Indicates uncertain delivery of the cancellation signal. */
    UNKNOWN
}
