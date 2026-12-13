package acceptance.platform;

import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static java.lang.foreign.ValueLayout.JAVA_SHORT;

import acceptance.parity.Observations;
import io.github.izuloom.korda.mxc.config.JsonValue;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemoryLayout.PathElement;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Calls the candidate's C ABI without using the SDK loader, bindings, or execution paths. */
@SuppressWarnings("restricted")
final class PlatformNative implements AutoCloseable {
    static final int SUCCESS = 0;
    static final int MALFORMED = 1;
    static final int UNSUPPORTED = 2;
    static final int UNAVAILABLE = 4;
    static final byte[] EMPTY = new byte[0];
    static final Linker LINKER = Linker.nativeLinker();
    private static final int INTERRUPTED = 4;
    private static final int INPUT_OUTPUT_ERROR = 5;
    private static final short POLLIN = 1;
    private static final short POLLOUT = 4;
    private static final short POLLERR = 8;
    private static final short POLLHUP = 16;
    private static final short POLLNVAL = 32;
    private static final boolean DARWIN = System.getProperty("os.name").startsWith("Mac");
    private static final int WOULD_BLOCK = DARWIN ? 35 : 11;
    private static final int O_NONBLOCK = DARWIN ? 4 : 2048;
    final Arena arena = Arena.ofConfined();
    private final Arena systemArena = Arena.ofShared();
    private final boolean windows;
    private final SymbolLookup library;
    private final SymbolLookup system;
    private final Map<String, MethodHandle> handles = new HashMap<>();
    private final MethodHandle read;
    private final MethodHandle write;
    private final MethodHandle poll;
    private final MethodHandle fcntl;
    private final MemoryLayout readState;
    private final VarHandle operatingSystemError;

    /** Loads the verified library and binds the host's pipe operations. */
    PlatformNative(Path libraryPath, boolean windows) {
        this.windows = windows;
        library = SymbolLookup.libraryLookup(libraryPath, arena);
        system = windows ? SymbolLookup.libraryLookup("kernel32.dll", systemArena) : LINKER.defaultLookup();
        var errorName = windows ? "GetLastError" : "errno";
        readState = Linker.Option.captureStateLayout();
        operatingSystemError = readState.varHandle(PathElement.groupElement(errorName));
        read = windows
                ? LINKER.downcallHandle(system.findOrThrow("ReadFile"),
                        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS),
                        Linker.Option.captureCallState(errorName))
                : LINKER.downcallHandle(system.findOrThrow("read"),
                        FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG),
                        Linker.Option.captureCallState(errorName));
        write = windows
                ? systemHandle("WriteFile", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS))
                : LINKER.downcallHandle(system.findOrThrow("write"),
                        FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, JAVA_LONG),
                        Linker.Option.captureCallState(errorName));
        poll = windows ? null : LINKER.downcallHandle(system.findOrThrow("poll"),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, DARWIN ? JAVA_INT : JAVA_LONG, JAVA_INT),
                Linker.Option.captureCallState(errorName));
        fcntl = windows ? null : LINKER.downcallHandle(system.findOrThrow("fcntl"),
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
                Linker.Option.captureCallState(errorName), Linker.Option.firstVariadicArg(2));
    }

    /** Releases the independent native library lookup after every sandbox and pipe has closed. */
    @Override
    public void close() {
        systemArena.close();
        arena.close();
    }

    /** Binds a function that returns a native status code. */
    int status(String name, MemoryLayout[] signature, Object... args) throws Throwable {
        return (int) call(name, FunctionDescriptor.of(JAVA_INT, signature), args);
    }

    /** Binds a function that returns a pointer. */
    MemorySegment pointer(String name, MemoryLayout[] signature, Object... args) throws Throwable {
        return (MemorySegment) call(name, FunctionDescriptor.of(ADDRESS, signature), args);
    }

    /** Invokes a C destructor with its original owning pointer. */
    void release(String name, MemorySegment pointer) throws Throwable {
        call(name, FunctionDescriptor.ofVoid(ADDRESS), pointer);
    }

    /** Calls a native symbol with the explicit C signature declared by the test. */
    private Object call(String name, FunctionDescriptor descriptor, Object... args) throws Throwable {
        return handles.computeIfAbsent(name, key ->
                LINKER.downcallHandle(library.findOrThrow(key), descriptor)).invokeWithArguments(args);
    }

    /** Creates a handle to a function in the host C runtime or Win32 system library. */
    private MethodHandle systemHandle(String name, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(system.findOrThrow(name), descriptor);
    }

    /** Allocates a UTF-8 NUL-terminated request that is valid until the native call returns. */
    MemorySegment request(String document) {
        return document == null ? NULL : arena.allocateFrom(document);
    }

    /** Checks a condition and identifies the failed native contract. */
    static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /** Checks for success and includes the native status otherwise. */
    static void requireSuccess(int status, String operation) {
        require(status == SUCCESS, operation + " returned native status " + status);
    }

    /** Copies a NUL-terminated UTF-8 native string given the C API's non-null validity guarantee. */
    static String text(MemorySegment value) {
        require(!value.equals(NULL), "Missing native UTF-8 string");
        return value.reinterpret(Integer.MAX_VALUE).getString(0);
    }

    /** Copies and then frees an owned UTF-8 C string. */
    String owned(MemorySegment value) throws Throwable {
        try {
            return text(value);
        } finally {
            release("mxc_string_free", value);
        }
    }

    /** Queries an owned native string through an output parameter. */
    String outString(String name, MemoryLayout[] extraSignature, Object... extras) throws Throwable {
        var out = arena.allocate(ADDRESS);
        var signature = Arrays.copyOf(extraSignature, extraSignature.length + 1);
        signature[signature.length - 1] = ADDRESS;
        var args = Arrays.copyOf(extras, extras.length + 1);
        args[args.length - 1] = out;
        requireSuccess(status(name, signature, args), name);
        return owned(out.get(ADDRESS, 0));
    }

    /** Copies a structured native error field while the enclosing result remains alive. */
    static String error(MemorySegment detail) {
        var message = detail.get(ADDRESS, 0);
        return message.equals(NULL) ? "" : text(message);
    }

    /** Verifies that the C destructor cleared every string pointer in the error structure. */
    static void clearedDetail(MemorySegment detail) {
        for (long offset = 0; offset < 32; offset += 8) {
            require(detail.get(ADDRESS, offset).equals(NULL), "Native error destructor left an owned pointer");
        }
    }

    /** Parses an object returned by the C ABI. */
    static Map<String, JsonValue> object(String json) {
        return ((JsonValue.ObjectValue) JsonValue.parse(json)).values();
    }

    /** Returns a required string value in a JSON record. */
    static String field(Map<String, JsonValue> object, String key) {
        return ((JsonValue.StringValue) object.get(key)).value();
    }

    /** Returns sorted string-array values for comparison with SDK discovery output. */
    static List<String> strings(JsonValue array) {
        return ((JsonValue.ArrayValue) array).values().stream().map(value -> ((JsonValue.StringValue) value).value())
                .sorted().toList();
    }

    /** Starts a sandbox and checks status, error ownership, and handle ownership before returning it. */
    MemorySegment spawn(String document, boolean pty, int expected) throws Throwable {
        var output = arena.allocate(ADDRESS);
        var detail = arena.allocate(32, 8);
        var request = request(document);
        var result = pty
                ? status("mxc_spawn_pty_json", new MemoryLayout[] {ADDRESS, JAVA_INT, JAVA_SHORT, JAVA_SHORT, ADDRESS, ADDRESS},
                        request, 0, (short) 24, (short) 80, output, detail)
                : status("mxc_spawn_json", new MemoryLayout[] {ADDRESS, JAVA_INT, ADDRESS, ADDRESS},
                        request, 0, output, detail);
        var handle = output.get(ADDRESS, 0);
        try {
            var message = error(detail);
            require(result == expected, "Native spawn returned " + result + ", expected " + expected + ": " + message);
            if (result == SUCCESS) {
                require(!handle.equals(NULL) && message.isEmpty(), "Successful spawn did not return a clean handle");
            } else {
                require(handle.equals(NULL) && !message.isEmpty(), "Failed spawn must return an owned error and no handle");
            }
            return handle;
        } catch (Throwable failure) {
            if (!handle.equals(NULL)) {
                status("mxc_sandbox_kill", new MemoryLayout[] {ADDRESS}, handle);
                release("mxc_sandbox_free", handle);
            }
            throw failure;
        } finally {
            release("mxc_error_detail_free", detail);
            clearedDetail(detail);
        }
    }

    /** Captures a process result from transferred pipes, reading stdout and stderr concurrently. */
    Result capture(String document, boolean pty, byte[] input) throws Throwable {
        var handle = spawn(document, pty, SUCCESS);
        long[] pipe = {absent(), absent(), absent()};
        boolean finished = false;
        try {
            var stdio = arena.allocate(24, 8);
            requireSuccess(status("mxc_sandbox_take_native_stdio", new MemoryLayout[] {ADDRESS, ADDRESS}, handle, stdio),
                    "mxc_sandbox_take_native_stdio");
            for (int i = 0; i < pipe.length; i++) pipe[i] = stdio.get(JAVA_LONG, i * 8L);
            require(pipe[0] != absent() && pipe[1] != absent() && (pipe[2] == absent()) == pty,
                    "Native stdio ownership did not match the selected terminal mode");
            require(Arrays.stream(pipe).distinct().count() == 3, "Native stdio handles are aliased");
            if (windows) {
                var duplicate = arena.allocate(24, 8).fill((byte) 0xff);
                require(status("mxc_sandbox_take_native_stdio", new MemoryLayout[] {ADDRESS, ADDRESS}, handle, duplicate)
                        == UNAVAILABLE, "Windows native pipe ownership was transferred twice");
                for (long offset = 0; offset < 24; offset += 8) {
                    require(duplicate.get(JAVA_LONG, offset) == 0, "Failed Windows transfer did not clear output slots");
                }
            } else {
                configurePosixPipes(pipe);
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            var stdout = new ByteArrayOutputStream();
            if (pty) {
                byte[] initial = "24 80\r\n".getBytes(StandardCharsets.US_ASCII);
                readInitial(pipe[1], initial, deadline);
                stdout.writeBytes(initial);
                requireSuccess(status("mxc_sandbox_pty_resize", new MemoryLayout[] {ADDRESS, JAVA_SHORT, JAVA_SHORT},
                        handle, (short) 37, (short) 92), "mxc_sandbox_pty_resize");
            }
            long output = pipe[1];
            long error = pipe[2];
            var reader = start(() -> drain(output, pty, deadline));
            var errors = start(() -> drain(error, false, deadline));
            writeAll(pipe[0], input, deadline);
            closePipe(pipe[0]);
            pipe[0] = absent();
            if (pty) stdout.writeBytes(reader.get(45, TimeUnit.SECONDS));
            var outcome = waitFor(handle);
            if (!pty) stdout.writeBytes(reader.get(45, TimeUnit.SECONDS));
            var stderr = errors.get(45, TimeUnit.SECONDS);
            finished = true;
            return new Result(outcome[0], outcome[1] == 1, stdout.toByteArray(), stderr);
        } finally {
            if (!finished) status("mxc_sandbox_kill", new MemoryLayout[] {ADDRESS}, handle);
            for (long descriptor : pipe) closePipe(descriptor);
            release("mxc_sandbox_free", handle);
        }
    }

    /** Finalizes the sandbox and reads the authoritative termination status. */
    int[] waitFor(MemorySegment handle) throws Throwable {
        var exit = arena.allocate(JAVA_INT);
        var timed = arena.allocate(JAVA_INT);
        requireSuccess(status("mxc_sandbox_wait", new MemoryLayout[] {ADDRESS, ADDRESS, ADDRESS}, handle, exit, timed),
                "mxc_sandbox_wait");
        var timeout = timed.get(JAVA_INT, 0);
        require(timeout == 0 || timeout == 1, "Native wait returned an invalid timeout flag");
        return new int[] {exit.get(JAVA_INT, 0), timeout};
    }

    /** Starts a confined I/O operation on its own thread and returns the result handle. */
    private static FutureTask<byte[]> start(Callable<byte[]> operation) {
        var task = new FutureTask<>(operation);
        Thread.ofVirtual().start(task);
        return task;
    }

    /** Makes transferred POSIX endpoints nonblocking and uses Darwin's per-descriptor SIGPIPE suppression. */
    private void configurePosixPipes(long[] pipes) throws Throwable {
        try (var work = Arena.ofConfined()) {
            var captured = work.allocate(readState);
            for (long pipe : pipes) {
                if (pipe == absent()) continue;
                int fd = Math.toIntExact(pipe);
                int flags = changeFlags(captured, fd, 3, 0);
                changeFlags(captured, fd, 4, flags | O_NONBLOCK);
            }
            if (DARWIN) changeFlags(captured, Math.toIntExact(pipes[0]), 73, 1);
        }
    }

    /** Gets or sets descriptor flags using the native variadic fcntl signature. */
    private int changeFlags(MemorySegment captured, int fd, int operation, int flags) throws Throwable {
        int result = (int) fcntl.invokeExact(captured, fd, operation, flags);
        if (result < 0) {
            throw new IllegalStateException("POSIX fcntl " + operation + " failed with errno " + operatingSystemError.get(captured, 0L));
        }
        return result;
    }

    /** Reads the initial PTY size before resize, keeping later bytes in the pipe. */
    private void readInitial(long pipe, byte[] expected, long deadline) throws Throwable {
        try (var work = Arena.ofConfined()) {
            var buffer = work.allocate(expected.length);
            var count = work.allocate(JAVA_INT);
            var captured = work.allocate(readState);
            var readiness = work.allocate(8, 4);
            int offset = 0;
            while (offset < expected.length) {
                int received = read(pipe, buffer.asSlice(offset), count, captured, readiness, true, deadline);
                require(received > 0, "Native PTY ended before the initial terminal dimensions");
                offset += received;
            }
            require(Arrays.equals(buffer.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE), expected),
                    "Native PTY did not start at 24 rows and 80 columns");
        }
    }

    /** Drains a pipe in a private arena, leaving ownership with the controlling thread. */
    private byte[] drain(long pipe, boolean pty, long deadline) throws Exception {
        if (pipe == absent()) return EMPTY;
        try (var work = Arena.ofConfined(); var output = new ByteArrayOutputStream()) {
            var buffer = work.allocate(8192);
            var count = work.allocate(JAVA_INT);
            var captured = work.allocate(readState);
            var readiness = work.allocate(8, 4);
            for (int size; (size = read(pipe, buffer, count, captured, readiness, pty, deadline)) > 0;) {
                output.writeBytes(buffer.asSlice(0, size).toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
            }
            return output.toByteArray();
        } catch (Throwable failure) {
            throw new IllegalStateException("Native pipe drain failed", failure);
        }
    }

    /** Reads from a Win32 HANDLE or a POSIX descriptor up to EOF. */
    private int read(long pipe, MemorySegment buffer, MemorySegment count, MemorySegment captured,
                     MemorySegment readiness, boolean pty, long deadline) throws Throwable {
        if (windows) {
            int ok = (int) read.invokeExact(captured, MemorySegment.ofAddress(pipe), buffer,
                    (int) buffer.byteSize(), count, NULL);
            if (ok != 0) return count.get(JAVA_INT, 0);
            int code = (int) operatingSystemError.get(captured, 0L);
            require(code == 109, "ReadFile failed with Win32 error " + code);
            return 0;
        }
        int fd = Math.toIntExact(pipe);
        while (true) {
            requirePipeTime(deadline);
            int result = (int) (long) read.invokeExact(captured, fd, buffer, buffer.byteSize());
            if (result >= 0) return result;
            int code = (int) operatingSystemError.get(captured, 0L);
            if (pty && code == INPUT_OUTPUT_ERROR) return 0;
            if (code == INTERRUPTED) continue;
            if (code != WOULD_BLOCK) throw new IllegalStateException("POSIX read failed with errno " + code);
            int events = awaitReady(captured, readiness, fd, POLLIN, deadline);
            if ((events & POLLIN) == 0 && (events & POLLHUP) != 0) return 0;
            if ((events & POLLIN) == 0 && (events & POLLERR) != 0) throw new IllegalStateException("POSIX reader endpoint failed");
        }
    }

    /** Writes the complete input before the caller closes its owned pipe. */
    private void writeAll(long pipe, byte[] input, long deadline) throws Throwable {
        if (input.length == 0) return;
        try (var work = Arena.ofConfined()) {
            var data = work.allocateFrom(java.lang.foreign.ValueLayout.JAVA_BYTE, input);
            var count = work.allocate(JAVA_INT);
            var captured = work.allocate(readState);
            var readiness = work.allocate(8, 4);
            while (data.byteSize() > 0) {
                int size;
                if (windows) {
                    int ok = (int) write.invokeExact(MemorySegment.ofAddress(pipe), data, (int) data.byteSize(), count, NULL);
                    require(ok != 0, "WriteFile could not write the native workload input");
                    size = count.get(JAVA_INT, 0);
                } else {
                    requirePipeTime(deadline);
                    int fd = Math.toIntExact(pipe);
                    size = (int) (long) write.invokeExact(captured, fd, data, data.byteSize());
                    if (size < 0) {
                        int code = (int) operatingSystemError.get(captured, 0L);
                        if (code == INTERRUPTED) continue;
                        if (code == WOULD_BLOCK) {
                            int events = awaitReady(captured, readiness, fd, POLLOUT, deadline);
                            require((events & (POLLERR | POLLHUP)) == 0, "POSIX input closed before all fixture bytes were sent");
                            continue;
                        }
                        throw new IllegalStateException("POSIX write failed with errno " + code);
                    }
                }
                require(size > 0 && size <= data.byteSize(), "The native pipe made no write progress");
                data = data.asSlice(size);
            }
        }
    }

    /** Returns the remaining fixture I/O budget, preventing indefinite interruption or backpressure retries. */
    private static long requirePipeTime(long deadline) {
        long left = deadline - System.nanoTime();
        require(left > 0, "POSIX fixture I/O exceeded its deadline");
        return left;
    }

    /** Waits for data, room or a terminal event on exactly one transferred POSIX descriptor. */
    private int awaitReady(MemorySegment captured, MemorySegment descriptor, int fd, short events, long deadline)
            throws Throwable {
        descriptor.set(JAVA_INT, 0, fd);
        descriptor.set(JAVA_SHORT, 4, events);
        while (true) {
            descriptor.set(JAVA_SHORT, 6, (short) 0);
            int timeout = (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(requirePipeTime(deadline)));
            int count = DARWIN
                    ? (int) poll.invokeExact(captured, descriptor, 1, timeout)
                    : (int) poll.invokeExact(captured, descriptor, 1L, timeout);
            if (count < 0) {
                int code = (int) operatingSystemError.get(captured, 0L);
                if (code == INTERRUPTED) continue;
                throw new IllegalStateException("POSIX poll failed with errno " + code);
            }
            if (count == 0) continue;
            int result = Short.toUnsignedInt(descriptor.get(JAVA_SHORT, 6));
            require((result & POLLNVAL) == 0, "POSIX poll observed an invalid transferred descriptor");
            require((result & (events | POLLERR | POLLHUP)) != 0, "POSIX poll returned no applicable event: " + result);
            return result;
        }
    }

    /** Returns the native absent descriptor for the active host. */
    private long absent() {
        return windows ? 0 : -1;
    }

    /** Releases a transferred endpoint. The peer observes closure through EOF. */
    private void closePipe(long pipe) throws Throwable {
        if (pipe == absent()) return;
        call("mxc_native_pipe_close", FunctionDescriptor.ofVoid(JAVA_LONG), pipe);
    }

    /** Holds the native outcome and literal captured bytes before SDK comparison. */
    record Result(int exitCode, boolean timedOut, byte[] stdout, byte[] stderr) {
        /** Compares literal bytes and outcomes against known workload behavior. */
        void expect(String name, int exit, boolean timed, byte[] out, byte[] err) {
            require(exitCode == exit && timedOut == timed && Arrays.equals(stdout, out) && Arrays.equals(stderr, err),
                    name + " returned an unexpected status or output. Exit " + exitCode + ", timed out " + timedOut);
        }

        /** Encodes this native result using the SDK probe's parity row format. */
        String row(String name) throws Exception {
            return name + " " + exitCode + " " + timedOut + " " + Observations.hash(stdout) + " " + Observations.hash(stderr);
        }
    }
}
