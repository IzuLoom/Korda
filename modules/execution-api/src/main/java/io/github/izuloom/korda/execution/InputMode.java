package io.github.izuloom.korda.execution;

/**
 * Standard input handling mode for a launched process.
 */
public enum InputMode {
    /** Close standard input immediately upon process handoff to signal EOF. */
    CLOSED,
    /** Allow sequenced writes from the original authorized submitting handle only. */
    STREAM
}
