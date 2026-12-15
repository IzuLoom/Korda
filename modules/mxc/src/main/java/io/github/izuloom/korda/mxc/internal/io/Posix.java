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

/** Linux and Darwin LP64 pipe adapter. nativeTest/c/posix-probe.c verifies its target ABI. */
@SuppressWarnings("restricted")
final class Posix extends PipeIo {
    /** Native poll event flags used to prepare and inspect endpoint interests. */
    static final int POLLIN = 1, POLLOUT = 4, POLLHUP = 16, POLLNVAL = 32;
    /** Selects Darwin constants and ABI carrier types where they differ from Linux. */
    private static final boolean MACOS = RuntimeTarget.isMacOs();
    /** Native error values used to distinguish interruption, temporary backpressure and broken pipes. */
    static final int EINTR = 4, EAGAIN = MACOS ? 35 : 11, EPIPE = 32;
    /** The fcntl commands used to read and change descriptor flags and file status flags. */
    private static final int F_GETFD = 1, F_SETFD = 2, F_GETFL = 3, F_SETFL = 4;
    /** Platform constants used for nonblocking IO, signal suppression and close-on-exec. */
    private static final int O_NONBLOCK = MACOS ? 4 : 2048, F_SETNOSIGPIPE = 73, FD_CLOEXEC = 1, SIGPIPE = 13;
    /** Linux signal mask actions used when entering and leaving the owner thread. */
    private static final int SIG_BLOCK = 0, SIG_SETMASK = 2;
    /** Foreign linker for host libc calls. */
    private static final Linker LINKER = Linker.nativeLinker();
    /** Default native symbol lookup used to resolve host libc. */
    private static final SymbolLookup LIBC = LINKER.defaultLookup();
    /** Downcall option that captures errno before another native call can replace it. */
    static final Linker.Option ERRNO = Linker.Option.captureCallState("errno");
    /** Layout of the native call state scratch segment. */
    static final MemoryLayout CAPTURE = Linker.Option.captureStateLayout();
    /** Byte position of errno within the captured native call state. */
    static final long ERRNO_OFFSET = CAPTURE.byteOffset(MemoryLayout.PathElement.groupElement("errno"));
    /** Reads bytes from the requested POSIX descriptor. */
    private static final MethodHandle READ = bind("read", FunctionDescriptor.of(ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT, ValueLayout.ADDRESS, LINKER.canonicalLayouts().get("size_t")), ERRNO);
    /** Writes bytes to the requested POSIX descriptor. */
    private static final MethodHandle WRITE = bind("write", FunctionDescriptor.of(ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT, ValueLayout.ADDRESS, LINKER.canonicalLayouts().get("size_t")), ERRNO);
    /** Waits for readiness across the POSIX descriptor slots. */
    private static final MethodHandle POLL = bind("poll", FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, MACOS ? ValueLayout.JAVA_INT : ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT), ERRNO);
    /** Reads or changes descriptor and status flags through the native variadic entry point. */
    private static final MethodHandle FCNTL = bind("fcntl", FunctionDescriptor.of(ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT), ERRNO, Linker.Option.firstVariadicArg(2));
    // Darwin suppresses SIGPIPE per descriptor. Linux requires a worker-thread signal mask.
    /** Resolves signal operations lazily for the Linux thread local SIGPIPE handling path. */
    private static final class LinuxSignals {
        /** Initializes an empty Linux signal set. */
        private static final MethodHandle SIGEMPTYSET = bind("sigemptyset", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS), ERRNO);
        /** Adds a signal to the selected Linux signal set. */
        private static final MethodHandle SIGADDSET = bind("sigaddset", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.JAVA_INT), ERRNO);
        /** Queries signals pending for the IO owner. */
        private static final MethodHandle SIGPENDING = bind("sigpending", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS), ERRNO);
        /** Checks whether SIGPIPE is already pending. */
        private static final MethodHandle SIGISMEMBER = bind("sigismember", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.JAVA_INT), ERRNO);
        /** Changes or restores the native owner thread's signal mask. */
        private static final MethodHandle SIGMASK = bind("pthread_sigmask", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        /** Drains a new pipe signal without waiting for future signals. */
        private static final MethodHandle SIGTIMEDWAIT = bind("sigtimedwait", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), ERRNO);
    }
    private final PosixPipeWakeup wakeup;
    private final MemorySegment errno;
    final MemorySegment polls;
    private final MemorySegment pipeSignals;
    private final MemorySegment previousSignals;
    private final MemorySegment pendingSignals;
    private final MemorySegment noWait;
    private boolean masked;

    /** Allocates POSIX IO scratch state with three initially empty Java carrier slots. */
    Posix(Arena arena) throws IOException {
        this(arena, new long[3], null);
    }

    /** Opens the Darwin queue or masks Linux SIGPIPE. Linux opens its counter after pipe validation. */
    Posix(Arena arena, long[] descriptors, PosixPipeWakeup wakeup) throws IOException {
        super(arena, descriptors);
        errno = arena.allocate(CAPTURE);
        this.wakeup = wakeup;
        polls = arena.allocate(wakeup == null ? 24 : 32, 4);
        if (MACOS) {
            if (wakeup instanceof MacPipeWakeup mac) mac.open(arena);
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

    /** Configures the endpoint's POSIX descriptor before the pump uses it. */
    @Override void configureEndpoint(int index) throws IOException { configure((int) descriptors[index]); }

    /** Enables nonblocking and close-on-exec flags and suppresses SIGPIPE on macOS. */
    void configure(int fd) throws IOException {
        if (MACOS) fcntl(fd, F_SETNOSIGPIPE, 1);
        int flags = fcntl(fd, F_GETFL, 0);
        fcntl(fd, F_SETFL, flags | O_NONBLOCK);
        int descriptorFlags = fcntl(fd, F_GETFD, 0);
        fcntl(fd, F_SETFD, descriptorFlags | FD_CLOEXEC);
    }
    /** Calls fcntl with a variadic integer argument and checks the captured errno on failure. */
    private int fcntl(int fd, int command, int value) throws IOException {
        try {
            int result = (int) FCNTL.invokeExact(errno, fd, command, value);
            check(result, "fcntl");
            return result;
        } catch (Throwable failure) { throw io(failure); }
    }
    /** Registers the POSIX descriptor and its read or write interest in the poll buffer. */
    @Override void interest(int slot, int index) {
        interest(slot, (int) descriptors[index], index == 0 ? POLLOUT : POLLIN);
    }
    /** Writes a fresh pollfd for an endpoint or a queue notification. */
    private void interest(int slot, int fd, int flags) {
        long offset = slot * 8L;
        polls.set(ValueLayout.JAVA_INT, offset, fd);
        polls.set(ValueLayout.JAVA_SHORT, offset + 4, (short) flags);
        polls.set(ValueLayout.JAVA_SHORT, offset + 6, (short) 0);
    }
    /** Returns true only for ready pipes. A wakeup alone causes the owner to rebuild its poll set. */
    @Override boolean await(int count) throws IOException {
        int wakeFd = wakeup == null ? -1 : wakeup.descriptor();
        if (wakeFd >= 0) interest(count, wakeFd, POLLIN);
        int ready = poll(wakeFd < 0 ? count : count + 1);
        if (ready < 0 && error() != EINTR) throw new IOException("poll failed with " + errorDetail());
        if (wakeFd >= 0 && ready > 0 && events(count) != 0) {
            if ((events(count) & READABLE) == 0) throw new IOException("Invalid POSIX pipe wakeup");
            wakeup.drain();
            ready--;
        }
        return ready > 0;
    }
    /** Maps POSIX poll flags to the IO owner's readiness bits. */
    @Override int events(int slot) {
        int events = Short.toUnsignedInt(polls.get(ValueLayout.JAVA_SHORT, slot * 8L + 6));
        if (events == 0) return 0;
        if ((events & POLLNVAL) != 0) return INVALID;
        return READY | ((events & POLLIN) == 0 ? 0 : READABLE);
    }
    /** Polls the active descriptor slots for 20 milliseconds using the host's count type. */
    int poll(int count) throws IOException {
        try {
            if (MACOS) return (int) POLL.invokeExact(errno, polls, count, 20);
            return (int) POLL.invokeExact(errno, polls, (long) count, 20);
        }
        catch (Throwable failure) { throw io(failure); }
    }
    /** Reads from the requested output descriptor into the transfer buffer. */
    @Override long readEndpoint(int index, int maximum) throws IOException {
        return read((int) descriptors[index], maximum);
    }
    /** Reads up to the supplied byte count and returns the native result with errno captured. */
    long read(int fd, int maximum) throws IOException {
        try { return (long) READ.invokeExact(errno, fd, buffer, (long) maximum); }
        catch (Throwable failure) { throw io(failure); }
    }
    /** Writes bytes from the transfer buffer to the process stdin descriptor. */
    @Override long writeInput(int length) throws IOException { return write((int) descriptors[0], length); }

    /** Writes input while preserving a previously pending SIGPIPE on the Linux owner thread. */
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
    /** Reads the errno captured from the most recent POSIX call. */
    int error() { return errno.get(ValueLayout.JAVA_INT, ERRNO_OFFSET); }
    /** Treats interrupted and temporarily blocked transfers as retryable. */
    @Override boolean retry(boolean writing) { return error() == EAGAIN || error() == EINTR; }
    /** Formats the captured POSIX error number. */
    @Override String errorDetail() { return "errno " + error(); }
    /** Returns the diagnostic for a poll slot containing an invalid descriptor. */
    @Override String readinessFailure() { return "poll reported an invalid endpoint"; }
    /** Rejects a negative POSIX result and includes the captured errno. */
    private void check(int result, String operation) throws IOException {
        if (result < 0) throw new IOException(operation + " failed with errno " + error());
    }
    /** Releases the notification descriptor and restores the Linux signal mask even if close fails. */
    @Override public void close() throws IOException {
        try {
            if (wakeup != null) wakeup.close();
        } catch (IOException failure) {
            try { restoreSignals(); }
            catch (IOException restore) { failure.addSuppressed(restore); }
            throw failure;
        }
        restoreSignals();
    }
    /** Restores the signal mask saved by the Linux IO owner exactly once. */
    private void restoreSignals() throws IOException {
        if (!masked) return;
        masked = false;
        try {
            int error = (int) LinuxSignals.SIGMASK.invokeExact(SIG_SETMASK, previousSignals, MemorySegment.NULL);
            if (error != 0) throw new IOException("Signal mask restoration failed with code " + error);
        } catch (Throwable failure) { throw io(failure); }
    }
    /** Binds a libc symbol to its exact ABI descriptor and capture options. */
    static MethodHandle bind(String name, FunctionDescriptor descriptor, Linker.Option... options) {
        return LINKER.downcallHandle(LIBC.find(name).orElseThrow(), descriptor, options);
    }
    /** Preserves an IO exception or wraps a failed foreign call. */
    static IOException io(Throwable failure) {
        return failure instanceof IOException value ? value : new IOException("POSIX operation failed", failure);
    }
}
