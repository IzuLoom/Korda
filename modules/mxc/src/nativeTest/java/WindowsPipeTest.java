package io.github.izuloom.korda.mxc.internal.io;

import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static java.lang.foreign.MemorySegment.NULL;
import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Exercises real Win32 pipes without requiring a ProcessContainer backend. */
@SuppressWarnings("restricted")
public final class WindowsPipeTest {
    private static final int CAPACITY = 4096;
    private static final int ERROR_BROKEN_PIPE = 109, ERROR_NO_DATA = 232;
    private static final long WAIT_SECONDS = 10;
    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup KERNEL = SymbolLookup.libraryLookup("kernel32.dll", Arena.global());
    private static final Linker.Option LAST_ERROR = Linker.Option.captureCallState("GetLastError");
    private static final MemoryLayout ERROR_LAYOUT = Linker.Option.captureStateLayout();
    private static final long ERROR_OFFSET =
            ERROR_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("GetLastError"));
    private static final MethodHandle CREATE = bind("CreatePipe",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT));
    private static final MethodHandle WRITE = bind("WriteFile",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
    private static final MethodHandle CLOSE = bind("CloseHandle", FunctionDescriptor.of(JAVA_INT, ADDRESS));

    /** Prevents construction of the pipe verification suite. */
    private WindowsPipeTest() {}

    /** Checks streaming and cancellation using the installed SDK with an initialized native runtime. */
    public static void verify() throws Exception {
        WindowsPipeWaitTest.verify();
        var before = ResourceCounters.snapshot();
        drainsOutput();
        cancelsBlockedStreams();
        var after = ResourceCounters.snapshot();
        require(after.liveDescriptors() == before.liveDescriptors()
                        && after.ioOwners() == before.ioOwners()
                        && after.queuedBytes() == before.queuedBytes()
                        && after.endpointBufferBytes() == before.endpointBufferBytes(),
                "Windows IO retained descriptors, owners or buffers after both cases");
        require(after.descriptorsAcquired() - before.descriptorsAcquired() == 4
                        && after.descriptorsReleased() - before.descriptorsReleased() == 4,
                "Expected four transferred descriptors and four confirmed releases");
    }

    /** Delivers output after a blocked read, then drains a full Java queue and the final pipe bytes. */
    private static void drainsOutput() throws Exception {
        try (var arena = Arena.ofConfined(); var stdout = Pipe.create(arena)) {
            var io = transfer(null, stdout.reader(), null);
            try {
                io.start();
                io.awaitReady();
                var output = io.stdout().orElseThrow();
                var first = startBlocked(output::read);
                require(stdout.writer().write(arena, new byte[] {42}) == 1, "Could not write the first byte");
                require(first.get(WAIT_SECONDS, TimeUnit.SECONDS) == 42, "Did not receive output after an idle read");

                byte[] expected = new byte[CAPACITY + 257];
                for (int i = 0; i < expected.length; i++) expected[i] = (byte) (i * 17);
                require(stdout.writer().write(arena, Arrays.copyOf(expected, CAPACITY)) == CAPACITY,
                        "Could not fill the SDK output queue");
                await(() -> output.available() == CAPACITY, "The output queue did not reach its capacity");
                byte[] tail = Arrays.copyOfRange(expected, CAPACITY, expected.length);
                require(stdout.writer().write(arena, tail) == tail.length, "Could not write the final pipe bytes");
                require(output.available() == CAPACITY, "The output queue exceeded its capacity");
                stdout.writer().close();
                require(Arrays.equals(expected, start(output::readAllBytes).get(WAIT_SECONDS, TimeUnit.SECONDS)),
                        "Resuming the consumer did not preserve the queued data and the pipe tail through EOF");
                require(output.read() == -1, "Natural EOF did not remain observable");
                awaitReleased(io);
                require(io.failures().isEmpty(), "Normal Windows pipe drain reported an IO failure");
            } finally {
                io.forceClose();
                awaitReleased(io);
            }
        }
    }

    /** Cancels a reader with no producer and a writer whose peer never reads. */
    private static void cancelsBlockedStreams() throws Exception {
        try (var arena = Arena.ofConfined(); var stdin = Pipe.create(arena);
             var stdout = Pipe.create(arena); var stderr = Pipe.create(arena)) {
            var io = transfer(stdin.writer(), stdout.reader(), stderr.reader());
            try {
                io.start();
                io.awaitReady();
                var input = io.stdin().orElseThrow();
                var output = io.stdout().orElseThrow();
                var reader = startBlocked(() -> closes(() -> output.read()));
                byte[] payload = new byte[1024 * 1024];
                var writer = startBlocked(() -> closes(() -> {
                    input.write(payload);
                    input.flush();
                }));
                io.forceClose();
                require(reader.get(WAIT_SECONDS, TimeUnit.SECONDS), "Forced close did not fail the blocked reader");
                require(writer.get(WAIT_SECONDS, TimeUnit.SECONDS), "Forced close did not fail the blocked writer");
                awaitReleased(io);
                int standard = stdout.writer().write(arena, new byte[1]);
                int diagnostics = stderr.writer().write(arena, new byte[1]);
                require(disconnectedWriter(standard) && disconnectedWriter(diagnostics),
                        "Unexpected result after closing Windows output pipes: " + standard + ", " + diagnostics);
            } finally {
                io.forceClose();
                awaitReleased(io);
            }
        }
    }

    /** Recognizes a synchronous pipe writer whose reading peer has closed. */
    private static boolean disconnectedWriter(int transfer) {
        return transfer == -ERROR_BROKEN_PIPE || transfer == -ERROR_NO_DATA;
    }

    /** Transfers the selected native handles to the SDK and keeps fixture ownership of their peers. */
    private static IoEngine transfer(Handle stdin, Handle stdout, Handle stderr) {
        Handle[] handles = {stdin, stdout, stderr};
        long[] descriptors = new long[handles.length];
        for (int index = 0; index < handles.length; index++) {
            descriptors[index] = handles[index] == null ? IoEngine.absentDescriptor() : handles[index].value.address();
        }
        var engine = new IoEngine(descriptors, ClientOptions.builder().streamBufferBytes(CAPACITY).build(),
                false, error -> {});
        for (Handle handle : handles) if (handle != null) handle.value = NULL;
        return engine;
    }

    /** Waits within a broad deadline for the owner to finish and confirm resource release. */
    private static void awaitReleased(IoEngine io) throws Exception {
        io.finished().get(WAIT_SECONDS, TimeUnit.SECONDS);
        require(io.nativeResourcesReleased(), "Windows IO ended without confirming all releases");
    }

    /** Starts a bounded fixture observation on a daemon thread. */
    private static <T> FutureTask<T> start(Callable<T> action) {
        var task = new FutureTask<>(action);
        Thread.ofPlatform().daemon(true).start(task);
        return task;
    }

    /** Waits for a reader or writer to reach the Java endpoint's untimed queue wait. */
    private static <T> FutureTask<T> startBlocked(Callable<T> action) throws Exception {
        var task = new FutureTask<>(action);
        var thread = Thread.ofPlatform().daemon(true).start(task);
        await(() -> thread.getState() == Thread.State.WAITING, "The stream operation did not block");
        return task;
    }

    /** Waits for an observable fixture state without assuming a scheduler interval. */
    private static void await(Callable<Boolean> observed, String message) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!observed.call()) {
            require(System.nanoTime() - deadline < 0, message);
            Thread.sleep(1);
        }
    }

    /** Runs a stream call and reports whether closing the endpoint prevented its completion. */
    private static boolean closes(StreamCall call) {
        try {
            call.run();
            return false;
        } catch (IOException closed) {
            return true;
        }
    }

    /** Binds Win32 calls with explicit error capture for checking physical handle behavior. */
    private static MethodHandle bind(String name, FunctionDescriptor signature) {
        return LINKER.downcallHandle(KERNEL.find(name).orElseThrow(), signature, LAST_ERROR);
    }

    /** Fails the Windows pipe control when an observation violates the stream contract. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /** A stream call that may be unblocked by asynchronous closure. */
    @FunctionalInterface
    private interface StreamCall {
        /** Completes the selected read or write unless the endpoint is closed. */
        void run() throws IOException;
    }

    /** Two ends of one kernel pipe, with explicit transfer of each SDK-owned handle. */
    private record Pipe(Handle reader, Handle writer) implements AutoCloseable {
        /** Creates a synchronous byte pipe matching the handles originally passed to the SDK. */
        static Pipe create(Arena arena) {
            var read = arena.allocate(ADDRESS);
            var write = arena.allocate(ADDRESS);
            var error = arena.allocate(ERROR_LAYOUT);
            try {
                int result = (int) CREATE.invokeExact(error, read, write, NULL, CAPACITY);
                require(result != 0, "CreatePipe failed with Win32 error " + error.get(JAVA_INT, ERROR_OFFSET));
                return new Pipe(new Handle(read.get(ADDRESS, 0)), new Handle(write.get(ADDRESS, 0)));
            } catch (Throwable failure) {
                throw new AssertionError("Could not create the Windows test pipe", failure);
            }
        }

        /** Releases the ends that remain owned by the fixture. */
        @Override public void close() throws IOException {
            try {
                writer.close();
            } finally {
                reader.close();
            }
        }
    }

    /** An exclusively owned kernel handle, or NULL once closed or transferred. */
    private static final class Handle implements AutoCloseable {
        private MemorySegment value;

        /** Takes fixture ownership of a newly created native pipe handle. */
        Handle(MemorySegment value) { this.value = value; }

        /** Offers bytes to the pipe and returns the transfer count or negative Win32 error. */
        int write(Arena arena, byte[] data) {
            var error = arena.allocate(ERROR_LAYOUT);
            var buffer = arena.allocateFrom(JAVA_BYTE, data);
            var written = arena.allocate(JAVA_INT);
            try {
                int result = (int) WRITE.invokeExact(error, value, buffer, data.length, written, NULL);
                return result == 0 ? -error.get(JAVA_INT, ERROR_OFFSET) : written.get(JAVA_INT, 0);
            } catch (Throwable failure) {
                throw new AssertionError("Could not write to the Windows test pipe", failure);
            }
        }

        /** Closes a fixture-owned handle exactly once. */
        @Override public void close() throws IOException {
            if (value.equals(NULL)) return;
            var handle = value;
            value = NULL;
            try (var arena = Arena.ofConfined()) {
                var error = arena.allocate(ERROR_LAYOUT);
                int result = (int) CLOSE.invokeExact(error, handle);
                if (result == 0) throw new IOException("CloseHandle failed with Win32 error " + error.get(JAVA_INT, ERROR_OFFSET));
            } catch (IOException failure) {
                throw failure;
            } catch (Throwable failure) {
                throw new AssertionError("Could not close a Windows test pipe handle", failure);
            }
        }
    }
}
