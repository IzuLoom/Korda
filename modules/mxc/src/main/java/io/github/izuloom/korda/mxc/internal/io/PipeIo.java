package io.github.izuloom.korda.mxc.internal.io;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/** Platform operations restricted to the thread that owns all three stdio endpoints. */
abstract class PipeIo implements AutoCloseable {
    /** Readiness flags describing progress, readable data and invalid endpoints. */
    static final int READY = 1, READABLE = 2, INVALID = 4;
    /** Size in bytes of the shared native transfer scratch region. */
    static final int BUFFER_SIZE = 65536;
    final MemorySegment buffer;
    final long[] descriptors;

    /**
     * Allocates the native transfer scratch buffer in the owner's arena and borrows the endpoint carriers.
     */
    PipeIo(Arena arena, long[] descriptors) {
        this.buffer = arena.allocate(BUFFER_SIZE);
        this.descriptors = descriptors;
    }

    /** Configures one transferred endpoint for nonblocking, noninherited IO. */
    abstract void configureEndpoint(int index) throws IOException;
    /** Records one endpoint's readiness interest at the supplied poll position. */
    abstract void interest(int slot, int index);
    /** Waits for or checks readiness of the recorded endpoint interests. */
    abstract boolean await(int count) throws IOException;
    /** Converts platform readiness at the supplied position to the shared readiness flags. */
    abstract int events(int slot) throws IOException;
    /** Reads at most the requested output bytes into the owner's native scratch buffer. */
    abstract long readEndpoint(int index, int maximum) throws IOException;
    /** Offers queued bytes from the native scratch buffer to the stdin endpoint. */
    abstract long writeInput(int length) throws IOException;
    /** Reports whether the last read or write error is retryable. */
    abstract boolean retry(boolean writing);
    /** Formats the platform error associated with the last call. */
    abstract String errorDetail();
    /** Describes the last invalid or failed endpoint readiness check. */
    abstract String readinessFailure();

    /** Lets an implementation pause before another readiness check when no progress was made. */
    void idle() {}
    /** Restores platform state held by the IO owner when required. */
    @Override public void close() throws IOException {}
}
