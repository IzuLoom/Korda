package io.github.izuloom.korda.harness;

/**
 * Lifecycle state of a {@link Harness} instance.
 */
public enum HarnessState {

    /** Constructed but not yet started. */
    NEW,

    /** Startup is currently in progress. */
    STARTING,

    /** Started and admitting operations. */
    READY,

    /** New admission is fenced while active runs and flushes settle. */
    DRAINING,

    /** Closed and rejecting new operations. */
    CLOSED,

    /** Startup or fatal lifecycle transition failed. */
    FAILED
}
