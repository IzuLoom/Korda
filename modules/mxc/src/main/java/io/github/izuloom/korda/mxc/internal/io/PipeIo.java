package io.github.izuloom.korda.mxc.internal.io;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/** Platform operations restricted to the thread that owns all three stdio endpoints. */
abstract class PipeIo implements AutoCloseable {
    static final int READY = 1, READABLE = 2, INVALID = 4;
    static final int BUFFER_SIZE = 65536;
    final MemorySegment buffer;
    final long[] descriptors;

    PipeIo(Arena arena, long[] descriptors) {
        this.buffer = arena.allocate(BUFFER_SIZE);
        this.descriptors = descriptors;
    }

    abstract void configureEndpoint(int index) throws IOException;
    abstract void interest(int slot, int index);
    abstract boolean await(int count) throws IOException;
    abstract int events(int slot) throws IOException;
    abstract long readEndpoint(int index, int maximum) throws IOException;
    abstract long writeInput(int length) throws IOException;
    abstract boolean retry(boolean writing);
    abstract String errorDetail();
    abstract String readinessFailure();

    void idle() {}
    @Override public void close() throws IOException {}
}
