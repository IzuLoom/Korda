package io.github.izuloom.korda.mxc.internal.io;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises actual libc IO and SDK pipe ownership with explicitly controlled C pipe fixtures. */
@SuppressWarnings("restricted")
public final class IoSuite {
    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup FIXTURE = SymbolLookup.libraryLookup(Path.of(System.getenv("MXC_TEST_IO_FIXTURE")), Arena.global());
    private static final MethodHandle OPEN = function("fixture_open", FunctionDescriptor.of(ValueLayout.ADDRESS,
            ValueLayout.JAVA_INT,ValueLayout.JAVA_LONG,ValueLayout.JAVA_INT,ValueLayout.ADDRESS));
    private static final MethodHandle DONE = function("fixture_done", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle DESTROY = function("fixture_destroy", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    private static final MethodHandle FD_OPEN = function("fixture_fd_open", FunctionDescriptor.of(ValueLayout.JAVA_INT,ValueLayout.JAVA_INT));
    private static final MethodHandle DUPLICATE = function("fixture_duplicate", FunctionDescriptor.of(ValueLayout.JAVA_INT,ValueLayout.JAVA_INT));
    private static final MethodHandle CLOSE = function("fixture_close", FunctionDescriptor.of(ValueLayout.JAVA_INT,ValueLayout.JAVA_INT));
    private static final MethodHandle MOVE_TO_ZERO = function("fixture_move_to_zero", FunctionDescriptor.of(ValueLayout.JAVA_INT,ValueLayout.JAVA_INT));
    private static final MethodHandle PENDING = function("fixture_sigpipe_pending", FunctionDescriptor.of(ValueLayout.JAVA_INT));
    private static final MethodHandle RAISE = function("fixture_raise_sigpipe", FunctionDescriptor.of(ValueLayout.JAVA_INT));
    private static final MethodHandle DRAIN = function("fixture_drain_sigpipe", FunctionDescriptor.of(ValueLayout.JAVA_INT));
    private static final ClientOptions OPTIONS = new ClientOptions(8, 4096, Duration.ofSeconds(4), Duration.ofMillis(300), Optional.empty());
    /** Prevents construction of the standalone stream ownership suite. */
    private IoSuite() {}

    /**
     * Runs queue, descriptor, capture, signal and exceptional cleanup cases using controlled local pipes.
     */
    public static void main(String[] arguments) throws Throwable {
        closedPipes();
        pollWakeup();
        quietStderrWakeup();
        incrementalQueues();
        pagedQueue();
        forcedWriteCompletion();
        closeDuringOutputRead();
        fullDuplexCapture();
        slowDirectReaders();
        retainedLimits();
        descendantDrainTimeout();
        endpointInterruptAndClose();
        writeCloseSuppression();
        sigpipeIsolation();
        partialTransfer();
        descriptorZero();
        transferredDescriptorFlags();
        var resources = ResourceCounters.snapshot();
        check(resources.liveDescriptors() == 0 && resources.ioOwners() == 0 && resources.queuedBytes() == 0
                && resources.endpointBufferBytes() == 0 && resources.captureBytes() == 0,
                "SDK descriptor, IO owner, queued byte, queue allocation and retained capture counters return to zero");
        check(resources.descriptorsAcquired() == resources.descriptorsReleased(), "Transferred descriptor accounting has exact acquire/release parity");
        passed("Controlled POSIX pipe and bounded-IO mechanisms (not backend evidence)");
    }

    /** Checks queue transitions against an empty poll set without asserting scheduler timing. */
    private static void pollWakeup() throws Throwable {
        var wake = new LinuxPipeWakeup();
        var input = new StreamEndpoint(true, 4096, Duration.ofSeconds(1), wake);
        var output = new StreamEndpoint(false, 4096, Duration.ofSeconds(1), wake);
        int fd;
        try (Arena arena = Arena.ofConfined(); Posix posix = new Posix(arena, new long[3], wake)) {
            wake.open(arena);
            byte[] block = new byte[4096];
            check(output.enqueue(block, 0, block.length) == block.length, "The output queue starts full");
            var read = new FutureTask<Integer>(() -> output.reader().read());
            Thread.ofPlatform().start(read);
            check(read.get(5, TimeUnit.SECONDS) == 0 && !posix.await(0) && (posix.events(0) & PipeIo.READABLE) != 0,
                    "Space freed before entering poll wakes the owner even without active pipe slots");
            fd = wake.descriptor();
            MethodHandle flags = function("fixture_has_cloexec", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            check((int) flags.invokeExact(fd) == 1, "The private wake descriptor cannot survive exec");
            check(!wake.drain(), "The owner drained the notification and can block again");
            input.enqueue(block, 0, 1);
            check(!posix.await(0) && (posix.events(0) & PipeIo.READABLE) != 0, "New stdin bytes invalidate an empty poll set");
            input.requestClose(true);
            output.requestClose(true);
            check(wake.drain() && !wake.drain(), "One read consumes all pending close notifications");
        } finally {
            input.discard();
            output.discard();
            input.releasedByOwner();
            output.releasedByOwner();
        }
        wake.signal();
        check((int) FD_OPEN.invokeExact(fd) == 0, "Closing the owner disarms notifications and releases the wake descriptor");
    }

    /** A full stdout queue leaves only idle stderr in the old poll set until a reader frees space. */
    private static void quietStderrWakeup() throws Throwable {
        try (Fixture fixture = new Fixture(0, 0, 0)) {
            var wake = new LinuxPipeWakeup();
            var stdout = new StreamEndpoint(false, 4096, Duration.ofSeconds(1), wake);
            try (Arena arena = Arena.ofConfined(); Posix posix = new Posix(arena, fixture.fds, wake)) {
                // An unavailable counter must not consume a poll slot, even when all three pipes are active.
                posix.interest(0, 2);
                posix.interest(1, 1);
                posix.interest(2, 0);
                posix.interest(3, 0);
                check(posix.await(3) && posix.events(2) == PipeIo.READY && posix.events(3) == 0
                                && posix.polls.get(ValueLayout.JAVA_INT, 3 * 8L) == fixture.fds[0],
                        "An unavailable wake descriptor leaves the original poll set unchanged");
                wake.open(arena);
                stdout.enqueue(new byte[4096], 0, 4096);
                posix.interest(0, 2);
                check(stdout.reader().read() == 0 && !posix.await(1) && posix.events(0) == 0
                                && (posix.events(1) & PipeIo.READABLE) != 0,
                        "A reader wakes poll without attributing activity to idle stderr");
                posix.interest(1, 1);
                posix.interest(2, 0);
                wake.signal();
                check(posix.await(3) && posix.events(2) == PipeIo.READY
                                && (posix.events(3) & PipeIo.READABLE) != 0 && !wake.drain(),
                        "The wake slot preserves simultaneous stdin readiness and drains once");
            } finally {
                stdout.discard();
                stdout.releasedByOwner();
                for (long fd : fixture.fds) check((int) CLOSE.invokeExact((int) fd) == 0, "Release the test pipe");
            }
        }
    }

    /** Checks closed pipe readiness and drain behavior with empty and buffered output. */
    private static void closedPipes() throws Throwable {
        check(ResourceCounters.snapshot().peakEndpointBufferBytes() == 0,
                "The fresh stream suite starts before any endpoint queue allocation");
        for (int length : new int[]{0, 257}) {
            try (Fixture fixture = new Fixture(5, length, 0)) {
                fixture.waitDone();
                int events = closedPipeEvents((int) fixture.fds[1]);
                int expected = length == 0 ? Posix.POLLHUP : Posix.POLLIN | Posix.POLLHUP;
                check(events == expected, "The kernel reported the expected readiness on the closed test pipe");
                IoEngine engine = fixture.engine(OPTIONS);
                engine.start();
                engine.awaitReady();
                InputStream output = engine.stdout().orElseThrow();
                engine.terminalObserved();
                await(engine.finished());
                check(readPattern(output, new byte[256], 0, length + 1) == length && output.read() == -1,
                        "A closed writer preserves its last readable bytes and reports EOF");
                if (length == 0) {
                    check(ResourceCounters.snapshot().peakEndpointBufferBytes() == 0,
                            "An empty pipe hangup consumes no queue backing allocation");
                }
                check(engine.nativeResourcesReleased() && engine.failures().isEmpty(),
                        "Writer hangup released all three descriptors without an IO error");
            }
        }
    }

    /** Waits for the native poll result of a closed fixture pipe within a fixed budget. */
    private static int closedPipeEvents(int descriptor) throws IOException {
        try (Arena arena = Arena.ofConfined(); Posix posix = new Posix(arena)) {
            posix.polls.set(ValueLayout.JAVA_INT, 0, descriptor);
            posix.polls.set(ValueLayout.JAVA_SHORT, 4, (short) Posix.POLLIN);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                int ready = posix.poll(1);
                if (ready < 0 && posix.error() != Posix.EINTR) throw new IOException("Test pipe poll failed");
                int events = Short.toUnsignedInt(posix.polls.get(ValueLayout.JAVA_SHORT, 6));
                if (ready > 0 && (events & Posix.POLLHUP) != 0) return events;
            } while (System.nanoTime() < deadline);
            throw new AssertionError("The fixture writer did not close its test pipe");
        }
    }

    /**
     * Verifies that idle endpoints allocate lazily and queue storage grows within its configured bound.
     */
    private static void incrementalQueues() {
        long initial = ResourceCounters.snapshot().endpointBufferBytes();
        StreamEndpoint endpoint = new StreamEndpoint(false, 1024 * 1024, Duration.ofSeconds(1));
        check(ResourceCounters.snapshot().endpointBufferBytes() == initial,
                "An idle endpoint allocates no byte queue at its configured maximum");
        byte[] first = bytes(4000), second = bytes(2000), third = bytes(7000);
        endpoint.enqueue(first, 0, first.length);
        check(ResourceCounters.snapshot().endpointBufferBytes() - initial == 4096,
                "Small output allocates only an initial 4 KiB ring");
        endpoint.remove(3900);
        endpoint.enqueue(second, 0, second.length);
        endpoint.enqueue(third, 0, third.length);
        byte[] actual = new byte[9100], expected = new byte[9100];
        System.arraycopy(first, 3900, expected, 0, 100);
        System.arraycopy(second, 0, expected, 100, second.length);
        System.arraycopy(third, 0, expected, 2100, third.length);
        check(endpoint.peek(actual, actual.length) == actual.length && Arrays.equals(actual, expected),
                "Demand growth preserves wrapped queued bytes in order");
        check(ResourceCounters.snapshot().endpointBufferBytes() - initial < 32 * 1024,
                "A partially occupied ring does not allocate its 1 MiB maximum");
        int room = endpoint.remaining();
        check(endpoint.enqueue(new byte[1024 * 1024], 0, 1024 * 1024) == room && endpoint.remaining() == 0,
                "Demand growth retains the configured byte capacity and backpressure boundary");
        check(endpoint.enqueue(new byte[] {1}, 0, 1) == 0, "A full ring cannot exceed its fixed byte budget");
        endpoint.releasedByOwner();
        check(ResourceCounters.snapshot().endpointBufferBytes() > initial,
                "Unread output retains its backing bytes after native endpoint release");
        endpoint.discard();
        check(ResourceCounters.snapshot().endpointBufferBytes() == initial,
                "Explicit consumer discard releases incrementally allocated backing bytes");
    }

    /** Checks wrapped growth, a partial last page and offset reads across multiple page boundaries. */
    private static void pagedQueue() throws IOException {
        int page = 1024 * 1024, capacity = 3 * page + 19;
        long initial = ResourceCounters.snapshot().endpointBufferBytes();
        StreamEndpoint endpoint = new StreamEndpoint(false, capacity, Duration.ofSeconds(1));
        byte[] source = new byte[capacity + 2 * page];
        new java.util.Random(73).nextBytes(source);
        int first = page + 47, consumed = page - 29;
        check(endpoint.enqueue(source, 0, first) == first, "The initial ring spans two pages");
        endpoint.remove(consumed);
        check(endpoint.enqueue(source, first, consumed) == consumed, "The full ring wraps through its short last page");
        int rest = capacity - first;
        check(endpoint.enqueue(source, first + consumed, rest) == rest && endpoint.remaining() == 0,
                "Growth preserves the wrapped prefix and fills the exact non-aligned capacity");
        check(ResourceCounters.snapshot().endpointBufferBytes() - initial == capacity,
                "The final page only accounts for its used capacity");
        byte[] actual = new byte[capacity + 2];
        check(endpoint.peek(actual, capacity) == capacity &&
                        Arrays.equals(actual, 0, capacity, source, consumed, consumed + capacity),
                "Peeking crosses pages in FIFO order without consuming data");
        int refill = page + 11;
        endpoint.remove(refill);
        check(endpoint.enqueue(source, consumed + capacity, refill) == refill,
                "Appending at capacity reuses the space before the wrapped head");
        consumed += refill;
        endpoint.releasedByOwner();
        check(endpoint.reader().read(actual, 1, capacity) == capacity &&
                        Arrays.equals(actual, 1, 1 + capacity, source, consumed, consumed + capacity),
                "The reader preserves offsets when the slice crosses the ring boundary");
        check(ResourceCounters.snapshot().endpointBufferBytes() == initial,
                "Consuming the last retained byte releases all pages");
    }

    /** Closes a borrowed reader while an output read is in flight and verifies cleanup and accounting. */
    private static void closeDuringOutputRead() throws Exception {
        StreamEndpoint output = new StreamEndpoint(false, 4096, Duration.ofSeconds(10));
        byte[] data = {1};
        var before = ResourceCounters.snapshot();
        check(output.remaining() >= data.length, "IO owner can begin the native output read");
        var close = new FutureTask<Void>(() -> { output.reader().close(); return null; });
        Thread.ofPlatform().start(close);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!output.closing() && System.nanoTime() < deadline) Thread.sleep(1);
            check(output.closing(), "The application closed its reader before the native read returned");
            check(output.enqueue(data, 0, data.length) == 0, "Late native output is discarded after close");
        } finally {
            output.releasedByOwner();
            close.get(5, TimeUnit.SECONDS);
        }
        expect(IOException.class, output.reader()::read);
        var after = ResourceCounters.snapshot();
        check(after.queuedBytes() == before.queuedBytes() && after.endpointBufferBytes() == before.endpointBufferBytes(),
                "Completed output close retains no late bytes or queue allocations");
    }

    /** Verifies that forced stdin closure preserves accounting for native writes already in flight. */
    private static void forcedWriteCompletion() throws IOException {
        var before = ResourceCounters.snapshot();
        byte[] input = {1, 2, 3, 4};
        for (int accepted : new int[] {1, input.length}) {
            StreamEndpoint endpoint = new StreamEndpoint(true, 4096, Duration.ofSeconds(1));
            endpoint.writer().write(input);
            byte[] copy = new byte[input.length];
            check(endpoint.peek(copy, copy.length) == input.length && Arrays.equals(input, copy),
                    "IO owner took the exact input prefix before forced close");
            endpoint.requestClose(true);
            endpoint.completeWrite(accepted);
            if (accepted == input.length) {
                endpoint.writer().flush();
            } else {
                expect(IOException.class, endpoint.writer()::flush);
            }
            endpoint.releasedByOwner();
            check(endpoint.size() == 0 && endpoint.released(), "Late write acknowledgement cannot resurrect discarded input");
        }
        var after = ResourceCounters.snapshot();
        check(after.queuedBytes() == before.queuedBytes() && after.endpointBufferBytes() == before.endpointBufferBytes(),
                "Forced discard and late write completion account for the queue only once");
    }

    /** Verifies that a write failure remains primary when closing the same stream also fails. */
    private static void writeCloseSuppression() throws Throwable {
        try (Fixture fixture = new Fixture(2, 0, 50)) {
            IoEngine io = fixture.engine(OPTIONS);
            io.start(); io.awaitReady();
            IOException primary = expect(IOException.class, () -> {
                try (OutputStream input = io.stdin().orElseThrow()) { input.write(new byte[256 * 1024]); }
            });
            check(primary.getSuppressed().length == 1 && primary.getSuppressed()[0] instanceof IOException,
                    "Write/close preserves the primary IOException and a separate suppressed close failure");
            check(primary != primary.getSuppressed()[0], "Repeated observations never reuse a thrown IOException instance");
            fixture.waitDone(); io.terminalObserved(); await(io.finished());
            fixture.checkReleased();
        }
    }

    /** Verifies cleanup after an abandoned or incomplete native descriptor transfer. */
    private static void partialTransfer() throws Throwable {
        IoEngine untransferred = IoEngine.pending(OPTIONS, false, error -> {});
        untransferred.start(); untransferred.abandonTransfer();
        await(untransferred.finished());
        check(untransferred.drainBarrier(), "Abandoned transfer cannot strand a waiting IO owner");
        try (Fixture fixture = new Fixture(4, 0, 30)) {
            check((int) CLOSE.invokeExact((int) fixture.fds[1]) == 0, "Fixture owns its deliberately omitted descriptor");
            IoEngine partial = IoEngine.pending(OPTIONS, false, error -> {});
            partial.start();
            partial.acceptDescriptors(new long[]{fixture.fds[0], -2, fixture.fds[2]});
            check(expect(MxcException.class, partial::awaitReady).code() == ErrorCode.IO_ERROR, "Invalid transferred fd refuses process publication");
            await(partial.finished());
            fixture.checkReleased();
            check(partial.drainBarrier(), "Partial-transfer failure releases every valid output before the drain barrier");
        }
    }

    /** Verifies that the IO owner marks transferred descriptors close-on-exec. */
    private static void transferredDescriptorFlags() throws Throwable {
        MethodHandle clear = function("fixture_clear_cloexec", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        MethodHandle flags = function("fixture_has_cloexec", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        try (Fixture fixture = new Fixture(0, 0, 0)) {
            for (long fd : fixture.fds) {
                check((int) clear.invokeExact((int) fd) == 0 && (int) flags.invokeExact((int) fd) == 0,
                        "Each test-owned pipe starts open with close-on-exec unset");
            }
            IoEngine io = fixture.engine(OPTIONS);
            io.start();
            try {
                io.awaitReady();
                for (long fd : fixture.fds) {
                    check((int) flags.invokeExact((int) fd) == 1,
                            "The SDK IO owner sets close-on-exec on every transferred pipe");
                }
            } finally {
                io.forceClose();
                await(io.finished());
            }
        }
    }

    /** Verifies that descriptor zero is accepted, serviced and released by the owner. */
    private static void descriptorZero() throws Throwable {
        MethodHandle save = function("fixture_save_stdin", FunctionDescriptor.of(ValueLayout.JAVA_INT));
        MethodHandle restore = function("fixture_restore_stdin", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        int saved = (int) save.invokeExact();
        check(saved >= 0 || saved == -2, "The test preserves the process input before exercising descriptor zero");
        try (Fixture fixture = new Fixture(0, 0, 0)) {
            int transferred = (int) MOVE_TO_ZERO.invokeExact((int) fixture.fds[0]);
            check(transferred == 0, "The isolated fixture transfers its stdin endpoint to descriptor zero");
            fixture.fds[0] = transferred;
            byte[] input = bytes(65536);
            IoEngine io = fixture.engine(OPTIONS);
            io.capture(new CaptureOptions(input.length, input.length, CaptureOverflow.FAIL, Duration.ofSeconds(4), input));
            io.start(); io.awaitReady(); await(io.finished());
            check(Arrays.equals(input, io.capturedStdout()) && Arrays.equals(input, io.capturedStderr()),
                    "Descriptor zero is a valid transferred stdin endpoint with binary byte fidelity");
            io.releaseCapture();
            fixture.checkReleased();
            check(io.nativeResourcesReleased(), "Descriptor zero participates in exact physical cleanup");
        } finally {
            check((int) restore.invokeExact(saved) == 0, "Restore the original descriptor and its close-on-exec flag");
        }
    }

    /** Checks fail-closed cleanup when a single output cannot allocate its buffered state. */
    public static void allocationFailure() throws Throwable { allocationFailure(false); }

    /** Checks fail-closed cleanup under allocation pressure from both output streams. */
    public static void doubleOutputPressure() throws Throwable { allocationFailure(true); }

    /** Exercises buffer exhaustion and verifies that transferred native descriptors are released. */
    private static void allocationFailure(boolean dualOutput) throws Throwable {
        // Production control owners initialize the verified gateway before transfer.
        io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway.handle("mxc_native_pipe_close");
        ClientOptions large = new ClientOptions(1, 16 * 1024 * 1024, Duration.ofSeconds(1), Duration.ofMillis(200), Optional.empty());
        try (Fixture fixture = new Fixture(4, 0, 30)) {
            IoEngine engine = fixture.engine(large);
            engine.start(); engine.awaitReady();
            check(ResourceCounters.snapshot().endpointBufferBytes() == 0,
                    "Three idle 16 MiB-capacity endpoints initialize under a constrained heap without preallocation");
            fixture.waitDone(); engine.terminalObserved(); await(engine.finished()); fixture.checkReleased();
        }
        // Mode 5 forces a single stdout queue to grow toward 16 MiB in a 14 MiB heap.
        // Mode 1 is the separate whole-heap observation with both output queues.
        try (Fixture fixture = new Fixture(dualOutput ? 1 : 5, 32L * 1024 * 1024, 0)) {
            Path[] transferred = new Path[fixture.fds.length];
            for (int i = 0; i < transferred.length; i++) {
                transferred[i] = Path.of("/proc/self/fd/" + fixture.fds[i]);
                check(Files.exists(transferred[i]), "Kernel sees the open transferred descriptor before ownership");
            }
            IoEngine engine = fixture.engine(large);
            engine.start(); engine.awaitReady();
            await(engine.finished());
            check(engine.drainBarrier() && engine.nativeResourcesReleased(), "Native cleanup finished before consumer discard");
            for (Path descriptor : transferred) {
                check(Files.notExists(descriptor), "Transferred OS descriptor closed before consumer discard");
            }
            engine.forceClose();
            try (Mxc client = Mxc.create()) {
                check(client.runtimeInfo().nativeVersion().equals("1.1.0") && !client.telemetry().needsConsentPrompt(),
                        "A fresh client and first telemetry FFM query still work after allocation failure and consumer release");
            }
            fixture.checkReleased();
            check(engine.failureCode().orElseThrow() == ErrorCode.IO_ERROR
                            && engine.failures().stream().anyMatch(failure -> failure.getCause() instanceof OutOfMemoryError),
                    "Actual unread native output triggers demand-growth failure under the deliberately small heap");
            check(ResourceCounters.snapshot().endpointBufferBytes() == 0 && ResourceCounters.snapshot().queuedBytes() == 0,
                    "Closing the failed consumer releases retained incremental queues");
        }
        if (dualOutput) System.out.println("Dual-output process completed its cleanup and public telemetry query");
        else {
            retainedPrefixAfterGrowthFailure(large);
            passed("Controlled incremental allocation and post-transfer growth rollback");
        }
    }

    /** Verifies that already received pipe bytes retain their order even when buffer growth fails. */
    private static void retainedPrefixAfterGrowthFailure(ClientOptions options) throws Throwable {
        int length = 32 * 1024 * 1024;
        byte[] scratch = new byte[8192];
        // This independently opened test fd keeps the pipe readable after the
        // owner has closed its own fd. No test reader competes with the owner.
        try (Fixture fixture = new Fixture(5, length, 0);
             InputStream remaining = Files.newInputStream(Path.of("/proc/self/fd/" + fixture.fds[1]))) {
            IoEngine engine = fixture.engine(options);
            engine.start();
            engine.awaitReady();
            InputStream retained = engine.stdout().orElseThrow();
            await(engine.finished());
            check(engine.nativeResourcesReleased(), "The owner closed its acquired pipe before verifying residual data");
            int queued = retained.available();
            check(queued > 0 && readPattern(retained, scratch, 0, queued) == queued,
                    "Every buffered prefix byte remains readable after the growth error");
            expect(IOException.class, () -> retained.read(scratch));
            int total = readPattern(remaining, scratch, queued, length + 1);
            fixture.waitDone();
            engine.forceClose();
            check(engine.failureCode().orElseThrow() == ErrorCode.IO_ERROR
                            && engine.failures().stream().anyMatch(failure -> failure.getCause() instanceof OutOfMemoryError),
                    "The prefix ends in the original allocation failure");
            System.out.println("Queued prefix bytes=" + queued + ", unread pipe bytes=" + (total - queued)
                    + ", generated bytes=" + length);
            check(total == length && total > queued, "Growth failure cannot consume and lose a native read");
        }
    }

    /** Reads and validates an ordered portion of the deterministic pipe payload. */
    private static int readPattern(InputStream source, byte[] scratch, int position, int limit) throws IOException {
        while (position < limit) {
            int count = source.read(scratch, 0, Math.min(scratch.length, limit - position));
            if (count < 0) break;
            for (int index = 0; index < count; index++) {
                if (scratch[index] != (byte) (position + index)) {
                    throw new AssertionError("Out-of-order pipe byte at " + (position + index));
                }
            }
            position += count;
        }
        return position;
    }

    /** Transfers a large payload with bounded duplex capture and compares both output streams. */
    private static void fullDuplexCapture() throws Throwable {
        byte[] input = bytes(4 * 1024 * 1024);
        try (Fixture fixture = new Fixture(0, 0, 0)) {
            IoEngine io = fixture.engine(OPTIONS);
            io.capture(new CaptureOptions(input.length, input.length, CaptureOverflow.FAIL, Duration.ofSeconds(4), input));
            io.start(); io.awaitReady();
            await(io.finished());
            check(Arrays.equals(input, io.capturedStdout()) && Arrays.equals(input, io.capturedStderr()),
                    "Full-duplex input and both outputs exceed pipe capacity without deadlock or byte loss");
            check(io.failures().isEmpty(), "Completed full-duplex capture has no incomplete-IO failure");
            io.releaseCapture();
            fixture.checkReleased();
            int reused = (int) DUPLICATE.invokeExact((int) fixture.fds[1]);
            check(reused == fixture.fds[1], "Descriptor number reused after release");
            io.forceClose(); io.forceClose();
            check((int) FD_OPEN.invokeExact(reused) == 1, "Repeated close never closes a reused numeric fd");
            check((int) CLOSE.invokeExact(reused) == 0, "Test-owned descriptor released");
        }
    }

    /**
     * Drains borrowed readers at different rates and checks that each wrapper retains one ordered byte
     * sequence.
     */
    private static void slowDirectReaders() throws Throwable {
        int length = 512 * 1024;
        try (Fixture fixture = new Fixture(1, length, 0)) {
            IoEngine io = fixture.engine(OPTIONS);
            io.start(); io.awaitReady();
            InputStream stdout = io.stdout().orElseThrow(), stderr = io.stderr().orElseThrow();
            check(io.stdout().orElseThrow() == stdout, "Repeated getter returns same claimed wrapper");
            expect(IllegalStateException.class, () -> io.capture(CaptureOptions.defaults()));
            var out = readSlow(stdout);
            var err = readSlow(stderr);
            check(Arrays.equals(await(out), bytes(length)) && Arrays.equals(await(err), bytes(length)),
                    "Slow readers preserve bounded backpressure and exact bytes on both outputs");
            fixture.waitDone(); io.terminalObserved(); await(io.finished());
            check(io.drainBarrier() && io.failures().isEmpty(), "Natural EOF establishes the owner drain barrier");
            fixture.checkReleased();
        }
    }

    /** Checks each capture overflow mode against the configured retained output limits. */
    private static void retainedLimits() throws Throwable {
        for (CaptureOverflow overflow : CaptureOverflow.values()) {
            try (Fixture fixture = new Fixture(1, 512 * 1024, 0)) {
                AtomicInteger signals = new AtomicInteger();
                IoEngine io = new IoEngine(fixture.fds, OPTIONS, false, error -> signals.incrementAndGet());
                io.capture(new CaptureOptions(8192, 8192, overflow, Duration.ofSeconds(4), new byte[0]));
                io.start(); io.awaitReady(); await(io.finished());
                check(io.capturedStdout().length == 8192 && io.capturedStderr().length == 8192
                        && io.stdoutTruncated() && io.stderrTruncated(), "Capture retains bounded prefixes");
                check(Arrays.equals(io.capturedStdout(), bytes(8192)), "Retained prefix byte accuracy");
                if (overflow == CaptureOverflow.FAIL) {
                    check(io.failureCode().orElseThrow() == ErrorCode.CAPTURE_LIMIT && signals.get() == 1,
                            "FAIL limit requests one owned termination and records CAPTURE_LIMIT");
                    check(io.cleanupFailures().isEmpty(), "Handled capture overflow has no endpoint cleanup failure");
                } else {
                    check(io.failures().isEmpty() && signals.get() == 0, "TRUNCATE completes explicitly without a false failure");
                }
                io.releaseCapture();
                fixture.checkReleased();
            }
        }
    }

    /** Verifies bounded output draining when a descendant holds a pipe open after termination. */
    private static void descendantDrainTimeout() throws Throwable {
        try (Fixture fixture = new Fixture(3, 4096, 0)) {
            IoEngine io = fixture.engine(OPTIONS);
            io.capture(new CaptureOptions(16384, 16384, CaptureOverflow.FAIL, Duration.ofMillis(50), new byte[0]));
            io.start(); io.awaitReady(); fixture.waitDone(); io.terminalObserved();
            await(io.finished());
            check(io.failureCode().orElseThrow() == ErrorCode.DRAIN_TIMEOUT, "Inherited output hold produces DRAIN_TIMEOUT");
            check(io.capturedStdout().length == 4096 && io.drainBarrier(), "Partial bytes retained before explicit incomplete-output barrier");
            io.releaseCapture();
            fixture.checkReleased();
        }
    }

    /** Verifies interruption, explicit stream close and confirmed descriptor cleanup. */
    private static void endpointInterruptAndClose() throws Throwable {
        try (Fixture fixture = new Fixture(4, 0, 600)) {
            IoEngine io = fixture.engine(OPTIONS);
            io.start(); io.awaitReady();
            InputStream stdout = io.stdout().orElseThrow();
            CountDownLatch entered = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread reader = Thread.ofPlatform().start(() -> {
                entered.countDown();
                try { stdout.read(); failure.set(new AssertionError("Blocked read unexpectedly completed")); }
                catch (InterruptedIOException expected) { if (!Thread.currentThread().isInterrupted()) failure.set(new AssertionError("Interrupt flag lost")); }
                catch (Throwable problem) { failure.set(problem); }
            });
            check(entered.await(5, TimeUnit.SECONDS), "Reader entered");
            reader.interrupt(); reader.join(2000);
            check(!reader.isAlive() && failure.get() == null, "Blocked read is interruptible and preserves interrupt flag");
            Thread blocked = Thread.ofPlatform().start(() -> {
                try { stdout.read(); }
                catch (IOException expected) { return; }
                failure.set(new AssertionError("Closed reader did not fail"));
            });
            stdout.close(); blocked.join(2000);
            check(!blocked.isAlive() && failure.get() == null, "Stream close unblocks an existing reader without reader-lock deadlock");
            io.forceClose(); await(io.finished()); fixture.checkReleased();
        }
    }

    /** Checks that pipe handling preserves signals pending outside the IO owner's ownership. */
    private static void sigpipeIsolation() throws Throwable {
        try (Fixture fixture = new Fixture(2, 0, 20); Arena arena = Arena.ofConfined(); Posix posix = new Posix(arena)) {
            fixture.waitDone();
            posix.configure((int) fixture.fds[0]);
            posix.buffer.set(ValueLayout.JAVA_BYTE, 0, (byte) 1);
            check((int) PENDING.invokeExact() == 0, "No preexisting SIGPIPE at isolated fixture entry");
            check(posix.write((int) fixture.fds[0], 1) == -1 && posix.error() == Posix.EPIPE,
                    "Closed native read endpoint reports EPIPE");
            check((int) PENDING.invokeExact() == 0, "Only the newly generated SIGPIPE was consumed");
            check((int) RAISE.invokeExact() == 0 && (int) PENDING.invokeExact() == 1, "Fixture queues a preexisting blocked SIGPIPE");
            check(posix.write((int) fixture.fds[0], 1) == -1 && posix.error() == Posix.EPIPE, "Repeated broken pipe preserves errno");
            check((int) PENDING.invokeExact() == 1, "An earlier pending signal is preserved");
            check((int) DRAIN.invokeExact() == 13, "Fixture removes its own pending signal before mask restoration");
            for (long fd : fixture.fds) check((int) CLOSE.invokeExact((int) fd) == 0, "Direct test owns and closes each descriptor");
        }
    }

    /** Drains a borrowed stream asynchronously in deliberately small increments. */
    private static CompletableFuture<byte[]> readSlow(InputStream input) {
        CompletableFuture<byte[]> result = new CompletableFuture<>();
        Thread.ofPlatform().start(() -> {
            try {
                var bytes = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                int count;
                while ((count = input.read(buffer)) >= 0) { bytes.write(buffer, 0, count); Thread.sleep(1); }
                result.complete(bytes.toByteArray());
            } catch (Throwable failure) { result.completeExceptionally(failure); }
        });
        return result;
    }
    /** Generates the deterministic wrapping byte pattern sent to the fixture. */
    private static byte[] bytes(int count) {
        byte[] result = new byte[count];
        for (int i = 0; i < count; i++) result[i] = (byte) (i % 256);
        return result;
    }
    /** Binds a test fixture symbol with its expected native signature. */
    private static MethodHandle function(String name, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(FIXTURE.find(name).orElseThrow(), descriptor);
    }
    /** Owns a controlled C pipe fixture and records the descriptor carriers transferred by it. */
    private static final class Fixture implements AutoCloseable {
        final MemorySegment handle;
        final long[] fds = new long[3];
        /** Starts the C fixture in the requested mode and copies its endpoint carriers. */
        Fixture(int mode, long length, int delay) throws Throwable {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment out = arena.allocate(24, 8);
                handle = (MemorySegment) OPEN.invokeExact(mode, length, delay, out);
                if (handle.address() == 0) throw new IOException("C pipe fixture could not start");
                for (int i = 0; i < 3; i++) fds[i] = out.get(ValueLayout.JAVA_LONG, i * 8L);
            }
        }
        /** Creates the SDK IO owner with the descriptors supplied by this fixture. */
        IoEngine engine(ClientOptions options) { return new IoEngine(fds, options, false, error -> {}); }
        /** Waits up to ten seconds for the controlled C workload to finish. */
        void waitDone() throws Throwable {
            long began = System.nanoTime();
            while ((int) DONE.invokeExact(handle) == 0) {
                if (System.nanoTime() - began > Duration.ofSeconds(10).toNanos()) throw new AssertionError("C fixture timed out");
                Thread.sleep(1);
            }
        }
        /** Checks that each transferred descriptor has physically closed. */
        void checkReleased() throws Throwable {
            for (long fd : fds) check((int) FD_OPEN.invokeExact((int) fd) == 0, "Transferred descriptor physically released");
        }
        /** Destroys the controlled native fixture and reports cleanup failure. */
        @Override public void close() {
            try { DESTROY.invokeExact(handle); }
            catch (Throwable failure) { throw new AssertionError("C fixture cleanup failed", failure); }
        }
    }
}
