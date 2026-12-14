package io.github.izuloom.korda.mxc.internal.io;

/** Signals changes to Java queues that the owner's native pipe checks cannot observe. */
interface PipeWakeup {
    /** Requests another scan without waiting for the owner or acquiring an endpoint lock. */
    void signal();
}
