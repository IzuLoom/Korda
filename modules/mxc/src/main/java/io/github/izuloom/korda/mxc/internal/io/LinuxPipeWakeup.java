package io.github.izuloom.korda.mxc.internal.io;

import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * A nonblocking eventfd remembers queue changes between the owner's scan and poll.
 * Only the IO thread accesses the confined arena. Other threads post by value and
 * serialize with close so a late signal can never target a recycled descriptor.
 */
final class LinuxPipeWakeup extends PosixPipeWakeup {
    private static final int EFD_NONBLOCK = 2048, EFD_CLOEXEC = 0x80000;
    private static final MethodHandle OPEN = Posix.bind("eventfd", FunctionDescriptor.of(JAVA_INT,
            JAVA_INT, JAVA_INT), Posix.ERRNO);
    private static final MethodHandle POST = Posix.bind("eventfd_write", FunctionDescriptor.of(JAVA_INT,
            JAVA_INT, JAVA_LONG));
    private static final MethodHandle READ = Posix.bind("eventfd_read", FunctionDescriptor.of(JAVA_INT,
            JAVA_INT, ADDRESS), Posix.ERRNO);
    private static final MethodHandle CLOSE = Posix.bind("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT), Posix.ERRNO);
    private MemorySegment state;
    private MemorySegment counter;
    private int fd = -1;
    private boolean closing;

    /** Opens the counter after pipe validation. An exhausted descriptor limit leaves timed polling active. */
    synchronized void open(Arena arena) throws IOException {
        if (state != null) throw new IllegalStateException("Linux wakeup already initialized");
        state = arena.allocate(Posix.CAPTURE);
        counter = arena.allocate(JAVA_LONG);
        try {
            fd = (int) OPEN.invokeExact(state, 0, EFD_NONBLOCK | EFD_CLOEXEC);
            if (fd >= 0) ResourceCounters.descriptorAcquired();
        } catch (Throwable failure) { throw Posix.io(failure); }
    }

    /** Returns the owner's counter or a negative value to omit the wake slot in fallback mode. */
    @Override int descriptor() { return fd; }

    /** Posts without blocking or throwing into queue bookkeeping. A missed post falls back to the poll timeout. */
    @Override public synchronized void signal() {
        if (fd < 0) return;
        try {
            int ignored = (int) POST.invokeExact(fd, 1L);
        } catch (Throwable ignored) {
            // The queue change is already committed and the owner will rescan on timeout.
        }
    }

    /** One successful read consumes every pending post. A later post remains visible to the next poll. */
    @Override boolean drain() throws IOException {
        if (fd < 0) return false;
        try {
            while ((int) READ.invokeExact(state, fd, counter) < 0) {
                int error = state.get(JAVA_INT, Posix.ERRNO_OFFSET);
                if (error == Posix.EINTR) continue;
                if (error == Posix.EAGAIN) return false;
                throw new IOException("eventfd_read failed with errno " + error);
            }
            return true;
        } catch (Throwable failure) { throw Posix.io(failure); }
    }

    /** Retains admission when the downcall itself failed before returning a close result. */
    @Override boolean unconfirmedRelease() { return closing; }

    /** Disarms posters before close. Linux retires the descriptor even on EINTR, so never retry its number. */
    @Override synchronized void close() throws IOException {
        if (fd < 0) return;
        int owned = fd;
        fd = -1;
        closing = true;
        try {
            int result = (int) CLOSE.invokeExact(state, owned);
            closing = false;
            ResourceCounters.descriptorReleased();
            if (result < 0) throw new IOException("eventfd close failed with errno " + state.get(JAVA_INT, Posix.ERRNO_OFFSET));
        } catch (Throwable failure) { throw Posix.io(failure); }
    }
}
