package io.github.izuloom.korda.mxc.internal.io;

import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * One Darwin user event joins the owner's poll set even when no pipe can make progress.
 * EV_CLEAR coalesces signals until the owner consumes them and rebuilds its interests.
 * Only the owner polls. Signalling and close share a lock to prevent descriptor reuse.
 */
final class MacPipeWakeup extends PosixPipeWakeup {
    private static final int EVENT_BYTES = 48;
    private static final short EVFILT_USER = -10, EV_ADD = 1, EV_CLEAR = 0x20;
    private static final int NOTE_TRIGGER = 0x01000000, KEVENT_FLAG_IMMEDIATE = 1;
    private static final MethodHandle KQUEUE = Posix.bind("kqueue", FunctionDescriptor.of(JAVA_INT), Posix.ERRNO);
    private static final MethodHandle KEVENT = Posix.bind("kevent64", FunctionDescriptor.of(JAVA_INT,
            JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS), Posix.ERRNO);
    private static final MethodHandle CLOSE = Posix.bind("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT), Posix.ERRNO);
    private int fd = -1;
    private int closing = -1;
    private boolean pending;
    private MemorySegment state;
    private MemorySegment trigger;
    private MemorySegment event;
    private Throwable failure;

    /** Allocates shared call state before opening the close-on-exec kqueue on the IO thread. */
    synchronized void open(Arena arena) throws IOException {
        state = arena.allocate(Posix.CAPTURE);
        trigger = arena.allocate(EVENT_BYTES, 8);
        event = arena.allocate(EVENT_BYTES, 8);
        // The sole event has ident zero. EV_ADD also updates an existing registration.
        trigger.set(JAVA_SHORT, 8, EVFILT_USER);
        trigger.set(JAVA_SHORT, 10, (short) (EV_ADD | EV_CLEAR));
        trigger.set(JAVA_INT, 12, NOTE_TRIGGER);
        try {
            fd = (int) KQUEUE.invokeExact(state);
            if (fd < 0) throw new IOException("kqueue failed with errno " + error());
            ResourceCounters.descriptorAcquired();
        } catch (Throwable cause) {
            if (fd >= 0) closeDescriptor();
            throw Posix.io(cause);
        }
    }

    /** Returns the poll descriptor, surfacing any failure from an application thread on the IO owner. */
    @Override synchronized int descriptor() throws IOException {
        if (failure != null) throw Posix.io(failure);
        return fd;
    }

    /** Makes a queue change observable even if the owner has yet to enter poll. */
    @Override public synchronized void signal() {
        if (fd < 0 || pending || failure != null) return;
        try {
            change(trigger, 1, MemorySegment.NULL, 0);
            pending = true;
        } catch (Throwable cause) { failure = cause; }
    }

    /** Clears the coalesced event without blocking and reports whether a signal was present. */
    @Override synchronized boolean drain() throws IOException {
        try {
            boolean signalled = change(MemorySegment.NULL, 0, event, 1) != 0;
            pending = false;
            return signalled;
        } catch (Throwable cause) { throw Posix.io(cause); }
    }

    /** Retries interrupted changes or reads without waiting while the shared state is locked. */
    private int change(MemorySegment changes, int count, MemorySegment output, int capacity) throws Throwable {
        int result;
        do {
            result = (int) KEVENT.invokeExact(state, fd, changes, count, output, capacity,
                    KEVENT_FLAG_IMMEDIATE, MemorySegment.NULL);
        } while (result < 0 && error() == Posix.EINTR);
        if (result < 0) throw new IOException("kevent64 failed with errno " + error());
        return result;
    }

    /** Reads errno under the same lock as the downcall that captured it. */
    private int error() { return state.get(JAVA_INT, Posix.ERRNO_OFFSET); }

    /** Identifies a failed close so the owner retains admission and the original descriptor. */
    @Override synchronized boolean unconfirmedRelease() { return closing >= 0; }

    /** Releases ownership only after the kernel confirms destruction of the notification queue. */
    @Override synchronized void close() throws IOException {
        if (fd < 0) return;
        closeDescriptor();
        ResourceCounters.descriptorReleased();
    }

    /** Disarms late signals before the single close attempt. A reused descriptor must never be retried. */
    private void closeDescriptor() throws IOException {
        closing = fd;
        fd = -1;
        try {
            if ((int) CLOSE.invokeExact(state, closing) < 0)
                throw new IOException("kqueue close failed with errno " + error());
            closing = -1;
        } catch (Throwable cause) { throw Posix.io(cause); }
    }
}
