package io.github.izuloom.korda.mxc.internal.io;

import io.github.izuloom.korda.mxc.internal.loading.RuntimeTarget;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/** Linux and Darwin LP64 pipe adapter. tests/io/posix_probe.c verifies its target ABI. */
@SuppressWarnings("restricted")
final class Posix extends PipeIo {
    static final int POLLIN = 1, POLLOUT = 4, POLLHUP = 16, POLLNVAL = 32;
    private static final boolean MACOS = RuntimeTarget.isMacOs();
    static final int EINTR = 4, EAGAIN = MACOS ? 35 : 11, EPIPE = 32;
    private static final int F_GETFD = 1, F_SETFD = 2, F_GETFL = 3, F_SETFL = 4;
    private static final int O_NONBLOCK = MACOS ? 4 : 2048, F_SETNOSIGPIPE = 73, FD_CLOEXEC = 1, SIGPIPE = 13;
    private static final int SIG_BLOCK = 0, SIG_SETMASK = 2;
    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup LIBC = LINKER.defaultLookup();
    private static final Linker.Option ERRNO = Linker.Option.captureCallState("errno");
    private static final MemoryLayout CAPTURE = Linker.Option.captureStateLayout();
    private static final long ERRNO_OFFSET = CAPTURE.byteOffset(MemoryLayout.PathElement.groupElement("errno"));
    private static final MethodHandle READ = bind("read", FunctionDescriptor.of(ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT, ValueLayout.ADDRESS, LINKER.canonicalLayouts().get("size_t")), ERRNO);
    private static final MethodHandle WRITE = bind("write", FunctionDescriptor.of(ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT, ValueLayout.ADDRESS, LINKER.canonicalLayouts().get("size_t")), ERRNO);
    private static final MethodHandle POLL = bind("poll", FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, MACOS ? ValueLayout.JAVA_INT : ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT), ERRNO);
    private static final MethodHandle FCNTL = bind("fcntl", FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT), ERRNO, Linker.Option.firstVariadicArg(2));
    // Darwin suppresses SIGPIPE per descriptor. Linux requires a worker-thread signal mask.
    private static final class LinuxSignals {
        private static final MethodHandle SIGEMPTYSET = bind("sigemptyset", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS), ERRNO);
        private static final MethodHandle SIGADDSET = bind("sigaddset", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.JAVA_INT), ERRNO);
        private static final MethodHandle SIGPENDING = bind("sigpending", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS), ERRNO);
        private static final MethodHandle SIGISMEMBER = bind("sigismember", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.JAVA_INT), ERRNO);
        private static final MethodHandle SIGMASK = bind("pthread_sigmask", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        private static final MethodHandle SIGTIMEDWAIT = bind("sigtimedwait", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), ERRNO);
    }
    private final MemorySegment errno;
    final MemorySegment polls;
    private final MemorySegment pipeSignals;
    private final MemorySegment previousSignals;
    private final MemorySegment pendingSignals;
    private final MemorySegment noWait;
    private boolean masked;

    Posix(Arena arena) throws IOException {
        this(arena, new long[3]);
    }

    Posix(Arena arena, long[] descriptors) throws IOException {
        super(arena, descriptors);
        errno = arena.allocate(CAPTURE);
        polls = arena.allocate(24, 4);
        if (MACOS) {
            pipeSignals = previousSignals = pendingSignals = noWait = MemorySegment.NULL;
            return;
        }
        pipeSignals = arena.allocate(128, 8);
        previousSignals = arena.allocate(128, 8);
        pendingSignals = arena.allocate(128, 8);
        noWait = arena.allocate(16, 8).fill((byte) 0);
        try {
            check((int) LinuxSignals.SIGEMPTYSET.invokeExact(errno, pipeSignals), "sigemptyset");
            check((int) LinuxSignals.SIGADDSET.invokeExact(errno, pipeSignals, SIGPIPE), "sigaddset");
            int error = (int) LinuxSignals.SIGMASK.invokeExact(SIG_BLOCK, pipeSignals, previousSignals);
            if (error != 0) throw new IOException("pthread_sigmask failed with code " + error);
            masked = true;
        } catch (Throwable failure) { throw io(failure); }
    }

    @Override void configureEndpoint(int index) throws IOException { configure((int) descriptors[index]); }

    void configure(int fd) throws IOException {
        if (MACOS) fcntl(fd, F_SETNOSIGPIPE, 1);
        int flags = fcntl(fd, F_GETFL, 0);
        fcntl(fd, F_SETFL, flags | O_NONBLOCK);
        int descriptorFlags = fcntl(fd, F_GETFD, 0);
        fcntl(fd, F_SETFD, descriptorFlags | FD_CLOEXEC);
    }
    private int fcntl(int fd, int command, int value) throws IOException {
        try {
            int result = (int) FCNTL.invokeExact(errno, fd, command, value);
            check(result, "fcntl");
            return result;
        } catch (Throwable failure) { throw io(failure); }
    }
    @Override void interest(int slot, int index) {
        long offset = slot * 8L;
        polls.set(ValueLayout.JAVA_INT, offset, (int) descriptors[index]);
        polls.set(ValueLayout.JAVA_SHORT, offset + 4, (short) (index == 0 ? POLLOUT : POLLIN));
        polls.set(ValueLayout.JAVA_SHORT, offset + 6, (short) 0);
    }
    @Override boolean await(int count) throws IOException {
        int ready = poll(count);
        if (ready < 0 && error() != EINTR) throw new IOException("poll failed with " + errorDetail());
        return ready > 0;
    }
    @Override int events(int slot) {
        int events = Short.toUnsignedInt(polls.get(ValueLayout.JAVA_SHORT, slot * 8L + 6));
        if (events == 0) return 0;
        if ((events & POLLNVAL) != 0) return INVALID;
        return READY | ((events & POLLIN) == 0 ? 0 : READABLE);
    }
    int poll(int count) throws IOException {
        try {
            if (MACOS) return (int) POLL.invokeExact(errno, polls, count, 20);
            return (int) POLL.invokeExact(errno, polls, (long) count, 20);
        }
        catch (Throwable failure) { throw io(failure); }
    }
    @Override long readEndpoint(int index, int maximum) throws IOException {
        return read((int) descriptors[index], maximum);
    }
    long read(int fd, int maximum) throws IOException {
        try { return (long) READ.invokeExact(errno, fd, buffer, (long) maximum); }
        catch (Throwable failure) { throw io(failure); }
    }
    @Override long writeInput(int length) throws IOException { return write((int) descriptors[0], length); }

    long write(int fd, int length) throws IOException {
        try {
            if (MACOS) return (long) WRITE.invokeExact(errno, fd, buffer, (long) length);
            check((int) LinuxSignals.SIGPENDING.invokeExact(errno, pendingSignals), "sigpending");
            int pending = (int) LinuxSignals.SIGISMEMBER.invokeExact(errno, pendingSignals, SIGPIPE);
            check(pending, "sigismember");
            long result = (long) WRITE.invokeExact(errno, fd, buffer, (long) length);
            int savedErrno = error();
            if (result < 0 && savedErrno == EPIPE && pending == 0) {
                int signal;
                do { signal = (int) LinuxSignals.SIGTIMEDWAIT.invokeExact(errno, pipeSignals, MemorySegment.NULL, noWait); }
                while (signal < 0 && error() == EINTR);
                if (signal < 0 && error() != EAGAIN) throw new IOException("SIGPIPE draining failed with errno " + error());
            }
            errno.set(ValueLayout.JAVA_INT, ERRNO_OFFSET, savedErrno);
            return result;
        } catch (Throwable failure) { throw io(failure); }
    }
    int error() { return errno.get(ValueLayout.JAVA_INT, ERRNO_OFFSET); }
    @Override boolean retry(boolean writing) { return error() == EAGAIN || error() == EINTR; }
    @Override String errorDetail() { return "errno " + error(); }
    @Override String readinessFailure() { return "poll reported an invalid endpoint"; }
    private void check(int result, String operation) throws IOException {
        if (result < 0) throw new IOException(operation + " failed with errno " + error());
    }
    @Override public void close() throws IOException {
        if (!masked) return;
        masked = false;
        try {
            int error = (int) LinuxSignals.SIGMASK.invokeExact(SIG_SETMASK, previousSignals, MemorySegment.NULL);
            if (error != 0) throw new IOException("Signal mask restoration failed with code " + error);
        } catch (Throwable failure) { throw io(failure); }
    }
    private static MethodHandle bind(String name, FunctionDescriptor descriptor, Linker.Option... options) {
        return LINKER.downcallHandle(LIBC.find(name).orElseThrow(), descriptor, options);
    }
    private static IOException io(Throwable failure) {
        return failure instanceof IOException value ? value : new IOException("POSIX operation failed", failure);
    }
}
