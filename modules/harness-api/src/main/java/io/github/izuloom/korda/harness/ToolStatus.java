package io.github.izuloom.korda.harness;

/**
 * Outcome status of a prepared or dispatched tool invocation.
 *
 * <p>{@link #UNKNOWN} indicates receipt ambiguity after dispatch; a tool with ambiguous receipt must
 * never be automatically retried.
 */
public enum ToolStatus {
    /** The tool completed normally and produced a valid bounded result. */
    SUCCESS,
    /** The tool executed and reported a domain or execution error. */
    TOOL_ERROR,
    /** Invocation was refused by policy, grant check, or approval denial prior to dispatch. */
    REFUSED,
    /** Invocation was cancelled prior to or during execution. */
    CANCELLED,
    /** Dispatch occurred but receipt confirmation is ambiguous and requires reconciliation. */
    UNKNOWN
}
