package io.github.izuloom.korda.mxc.internal.io;

import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.TerminationReason;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Verifies interactive Seatbelt processes and controlled Darwin pipe transitions against the installed SDK. */
@SuppressWarnings("restricted")
public final class MacPipeTest {
    private static final int CAPACITY = 4096;
    private static final int WAIT_SECONDS = 10;
    private static final Linker LINKER = Linker.nativeLinker();
    private static final MethodHandle PIPE = LINKER.downcallHandle(LINKER.defaultLookup().find("pipe").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS));

    /** Prevents construction of the standalone pipe checks. */
    private MacPipeTest() {}

    /** Checks process and pipe behavior without adding rows to the native parity transcript. */
    public static void verify(Mxc client) throws Exception {
        var before = ResourceCounters.snapshot();
        MacPipeWakeupTest.verify();
        interactiveEcho(client);
        outputBeforeExit(client);
        resumeOutput();
        closeBlockedStreams();
        var after = ResourceCounters.snapshot();
        require(after.liveHandles() == before.liveHandles() && after.liveDescriptors() == before.liveDescriptors()
                        && after.ioOwners() == before.ioOwners() && after.controlOwners() == before.controlOwners()
                        && after.queuedBytes() == before.queuedBytes()
                        && after.endpointBufferBytes() == before.endpointBufferBytes(),
                "macOS process or pipe resources remained live after cleanup");
    }

    /** Sends a new binary request only after the previous flushed request was echoed in full. */
    private static void interactiveEcho(Mxc client) throws Exception {
        var request = ContainerRequest.builder("/bin/cat").timeoutMillis(30_000).build();
        try (var process = client.spawn(request)) {
            var output = process.stdout().orElseThrow();
            var error = process.stderr().orElseThrow();
            bounded(() -> {
                try (var input = process.stdin().orElseThrow()) {
                    byte[] ping = new byte[CAPACITY];
                    for (int round = 0; round < 16; round++) {
                        for (int i = 0; i < ping.length; i++) ping[i] = (byte) (i + round);
                        input.write(ping);
                        input.flush();
                        require(Arrays.equals(ping, output.readNBytes(ping.length)), "Incorrect echo at round " + round);
                    }
                }
                require(output.read() == -1 && error.read() == -1, "Unexpected output after the final echo");
            });
            require(process.waitFor(Duration.ofSeconds(WAIT_SECONDS)).succeeded(), "Interactive echo failed");
        }
    }

    /** Keeps the child waiting for stdin after closing both outputs to distinguish EOF from process exit. */
    private static void outputBeforeExit(Mxc client) throws Exception {
        var request = ContainerRequest.builder("exec 1>&- 2>&-; read line && exit 7").timeoutMillis(30_000).build();
        try (var process = client.spawn(request)) {
            var input = process.stdin().orElseThrow();
            var output = process.stdout().orElseThrow();
            var error = process.stderr().orElseThrow();
            bounded(() -> {
                require(output.read() == -1 && error.read() == -1, "Expected both outputs to close");
                require(process.poll().isEmpty(), "Output EOF published a premature terminal result");
                input.write('\n');
                input.flush();
            });
            var result = process.waitFor(Duration.ofSeconds(WAIT_SECONDS));
            require(result.exitCode() == 7 && result.reason() == TerminationReason.EXITED,
                    "The child did not exit normally after receiving stdin");
        }
    }

    /** Leaves stderr open and idle while stdout transitions from a full queue to buffered bytes and EOF. */
    private static void resumeOutput() throws Exception {
        try (var arena = Arena.ofConfined(); var peer = new Posix(arena);
             var stdout = new Pipe(arena); var stderr = new Pipe(arena)) {
            var io = transfer(null, stdout, stderr);
            try {
                io.start();
                io.awaitReady();
                var output = io.stdout().orElseThrow();
                byte[] expected = new byte[CAPACITY + 257];
                for (int i = 0; i < expected.length; i++) expected[i] = (byte) (i * 17);
                peer.configure(stdout.writer);
                MemorySegment.copy(expected, 0, peer.buffer, JAVA_BYTE, 0, CAPACITY);
                require(peer.write(stdout.writer, CAPACITY) == CAPACITY, "Could not fill the output queue");
                await(() -> output.available() == CAPACITY, "The output queue did not fill");
                int tail = expected.length - CAPACITY;
                MemorySegment.copy(expected, CAPACITY, peer.buffer, JAVA_BYTE, 0, tail);
                require(peer.write(stdout.writer, tail) == tail, "Could not buffer the final pipe bytes");
                stdout.closeWriter();
                require(output.available() == CAPACITY, "The output queue exceeded its bound");
                bounded(() -> {
                    require(Arrays.equals(expected, output.readAllBytes()), "Lost queued or buffered output at EOF");
                    require(output.read() == -1, "Natural EOF did not persist");
                });
                stderr.closeWriter();
                awaitReleased(io);
                require(io.failures().isEmpty(), "Normal macOS pipe drain reported an IO failure");
            } finally {
                io.forceClose();
                awaitReleased(io);
            }
        }
    }

    /** Forces cleanup with a blocked reader and a full stdin queue whose peer never reads. */
    private static void closeBlockedStreams() throws Exception {
        try (var arena = Arena.ofConfined(); var peer = new Posix(arena);
             var stdin = new Pipe(arena); var stdout = new Pipe(arena); var stderr = new Pipe(arena)) {
            // Fill the native pipe before transfer so flush must wait regardless of Darwin's pipe capacity.
            peer.configure(stdin.writer);
            long count;
            do { count = peer.write(stdin.writer, CAPACITY); } while (count > 0);
            require(count < 0 && peer.error() == Posix.EAGAIN, "Could not establish stdin backpressure");
            var io = transfer(stdin, stdout, stderr);
            try {
                io.start();
                io.awaitReady();
                var input = io.stdin().orElseThrow();
                var output = io.stdout().orElseThrow();
                var reader = blocked(output::read);
                var writer = blocked(() -> {
                    input.write(new byte[CAPACITY]);
                    input.flush();
                });
                io.forceClose();
                require(reader.get(WAIT_SECONDS, TimeUnit.SECONDS), "Forced close did not fail the blocked reader");
                require(writer.get(WAIT_SECONDS, TimeUnit.SECONDS), "Forced close did not fail the blocked writer");
            } finally {
                io.forceClose();
                awaitReleased(io);
            }
            peer.configure(stdin.reader);
            do { count = peer.read(stdin.reader, CAPACITY); } while (count > 0);
            require(count == 0, "Stdin remained open after forced release");
            for (var output : new Pipe[] {stdout, stderr}) {
                peer.configure(output.writer);
                require(peer.write(output.writer, 1) < 0 && peer.error() == Posix.EPIPE,
                        "Output reader remained open after forced release");
            }
        }
    }

    /** Transfers the process-side descriptors only after the IO owner accepts them. */
    private static IoEngine transfer(Pipe stdin, Pipe stdout, Pipe stderr) {
        long[] descriptors = {stdin == null ? IoEngine.absentDescriptor() : stdin.writer, stdout.reader, stderr.reader};
        var io = new IoEngine(descriptors, ClientOptions.builder().streamBufferBytes(CAPACITY).build(), false, error -> {});
        if (stdin != null) stdin.writer = -1;
        stdout.reader = stderr.reader = -1;
        return io;
    }

    /** Waits for physical release of all transferred descriptors within the deadlock guard. */
    private static void awaitReleased(IoEngine io) throws Exception {
        io.finished().get(WAIT_SECONDS, TimeUnit.SECONDS);
        require(io.nativeResourcesReleased(), "macOS IO ended with an unconfirmed descriptor release");
    }

    /** Bounds a potentially blocking stream exchange without asserting a specific polling interval. */
    private static void bounded(StreamCall action) throws Exception {
        var task = new FutureTask<>(() -> {
            action.run();
            return null;
        });
        Thread.ofPlatform().daemon(true).start(task);
        task.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    /** Starts a stream call and waits until it parks on its endpoint before the fixture requests closure. */
    private static FutureTask<Boolean> blocked(StreamCall action) throws Exception {
        var task = new FutureTask<>(() -> {
            try {
                action.run();
                return false;
            } catch (IOException closed) {
                return true;
            }
        });
        var thread = Thread.ofPlatform().daemon(true).start(task);
        await(() -> thread.getState() == Thread.State.WAITING, "Stream operation did not block");
        return task;
    }

    /** Waits for a visible queue or thread state within a broad deadline. */
    private static void await(Callable<Boolean> condition, String message) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (!condition.call()) {
            require(System.nanoTime() - deadline < 0, message);
            Thread.sleep(1);
        }
    }

    /** Fails the fixture when an observed stream transition violates the contract. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /** A stream operation that can be interrupted by forced closure. */
    @FunctionalInterface
    private interface StreamCall {
        /** Performs a blocking read or write. */
        void run() throws IOException;
    }

    /** Holds both Darwin pipe descriptors until each end is transferred or closed. */
    private static final class Pipe implements AutoCloseable {
        private int reader, writer;

        /** Opens a local byte pipe and records its read and write ends. */
        Pipe(Arena arena) throws IOException {
            var pair = arena.allocate(JAVA_INT, 2);
            try {
                int result = (int) PIPE.invokeExact(pair);
                if (result != 0) throw new IOException("pipe failed");
            } catch (Throwable failure) {
                throw new IOException("Could not open a macOS test pipe", failure);
            }
            reader = pair.getAtIndex(JAVA_INT, 0);
            writer = pair.getAtIndex(JAVA_INT, 1);
        }

        /** Delivers EOF after any bytes already buffered in the pipe. */
        void closeWriter() {
            if (writer >= 0) NativeGateway.mxc_native_pipe_close(writer);
            writer = -1;
        }

        /** Releases each fixture-owned end once, leaving transferred descriptors to the SDK. */
        @Override public void close() {
            closeWriter();
            if (reader >= 0) NativeGateway.mxc_native_pipe_close(reader);
            reader = -1;
        }
    }
}
