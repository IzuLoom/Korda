package io.github.izuloom.korda.harness;

/**
 * Lifecycle state machine states of an admitted harness run.
 *
 * <p>Terminal states are {@link #COMPLETED}, {@link #FAILED}, and {@link #CANCELLED}.
 */
public enum RunState {
    /** Run request was admitted and reserved its branch head, awaiting context preparation. */
    ACCEPTED,
    /** Harness is composing, validating, or measuring the run's context snapshot. */
    BUILDING_CONTEXT,
    /** Agent driver is actively executing model steps or coordinating progress. */
    RUNNING,
    /** Execution is paused awaiting a human or policy decision on one or more tool approvals. */
    WAITING_APPROVAL,
    /** Execution is awaiting completion of one or more dispatched tool invocations. */
    WAITING_TOOL,
    /** Run cleanly suspended at a durable checkpoint and awaits explicit resumption. */
    SUSPENDED,
    /** Cancellation has been recorded; scheduling is halted while outstanding effects drain. */
    CANCEL_REQUESTED,
    /** Run finished successfully and committed its final outcome. */
    COMPLETED,
    /** Run terminated with an unrecoverable domain or execution {@link Problem}. */
    FAILED,
    /** Run terminated due to cancellation. */
    CANCELLED
}
