package io.github.izuloom.korda.mxc.internal.io;

import java.io.IOException;

/** A private poll slot for queue changes that do not alter the readiness of any native pipe. */
abstract class PosixPipeWakeup implements PipeWakeup {
    /** Returns the wake descriptor or a negative number when only timed polling is available. */
    abstract int descriptor() throws IOException;

    /** Consumes any pending notifications without blocking the IO owner. */
    abstract boolean drain() throws IOException;

    /** Reports whether a close attempt left native ownership uncertain. */
    abstract boolean unconfirmedRelease();

    /** Disarms writers and releases the descriptor once, before its owner's arena closes. */
    abstract void close() throws IOException;
}
