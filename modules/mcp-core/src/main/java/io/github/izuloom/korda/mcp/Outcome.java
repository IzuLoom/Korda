package io.github.izuloom.korda.mcp;

/**
 * Terminal operational outcome reported by a {@link ToolResult}.
 *
 * <p>Operational outcomes are represented explicitly rather than as transport exceptions, and a
 * lost reply must resolve as {@link #UNKNOWN} rather than implying success or failure.
 */
public enum Outcome {
    /** Validated completion conforming to content and declared output schema contracts. */
    SUCCESS,

    /** Known application-level tool failure without unexpected diagnostic leakage. */
    TOOL_ERROR,

    /** Pre-effect denial due to policy, stale directory binding, capacity, or deadline. */
    REFUSED,

    /** Verified stop before an irreversible business effect occurred. */
    CANCELLED,

    /** Unresolved effect after a possible write or lost reply requiring external reconciliation. */
    UNKNOWN
}
