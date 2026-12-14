import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.RuntimeInfo;
import io.github.izuloom.korda.mxc.SpawnOptions;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/** Measures verified ProcessContainer workloads through one installed Windows SDK. */
public final class WindowsPerformanceProbe {
    private static final Duration WAVE_TIMEOUT = Duration.ofSeconds(75);
    private static final Duration FIRST_REPLY_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration CHECKPOINT_TIMEOUT = Duration.ofSeconds(10);
    private static final int EXCHANGE_BYTES = 4096;
    private static final byte[] BLOCK = new byte[65536];

    static {
        for (int i = 0; i < BLOCK.length; i++) BLOCK[i] = (byte) i;
    }

    /** Prevents construction of the standalone benchmark program. */
    private WindowsPerformanceProbe() {}

    /** Selects the exact stream lengths and the stdin protocol for one verified child. */
    private record Work(String kind, int input, int stdout, int stderr) {
        /** Derives the expected wire behavior from the selected workload and output mode. */
        static Work from(String kind, String bytes, String stream) {
            int size = boundedInt(bytes, 0, Integer.MAX_VALUE, "workload size");
            if (!stream.equals("stdout") && !stream.equals("stderr") && !stream.equals("both")) {
                throw new IllegalArgumentException("Unknown stream mode " + stream);
            }
            return switch (kind) {
                case "empty", "retention" -> {
                    if (size != 0) throw new IllegalArgumentException("Empty workloads must have zero payload");
                    yield new Work(kind, 0, 0, 0);
                }
                case "emit" -> new Work(kind, 0, stream.equals("stderr") ? 0 : size,
                        stream.equals("stdout") ? 0 : size);
                case "ping", "ping-buffered", "buffered-control" -> new Work(kind, size, size, 0);
                case "duplex" -> new Work(kind, size, size, size);
                default -> throw new IllegalArgumentException("Unknown workload " + kind);
            };
        }

        /** Whether the writer must wait for one verified response before supplying more input. */
        boolean interactive() {
            return kind.equals("ping") || kind.equals("ping-buffered");
        }
    }

    /** Holds all children at admission until their stream readers are ready. */
    private record Admission(AtomicInteger readers, CompletableFuture<Void> ready, CompletableFuture<Void> release) {
        /** Allocates a gate with two reader positions per child. */
        static Admission forWidth(int width) {
            return new Admission(new AtomicInteger(width * 2), new CompletableFuture<>(), new CompletableFuture<>());
        }

        /** Records a claimed reader before waiting for the common release. */
        void awaitRelease(long deadline) throws Exception {
            if (readers.decrementAndGet() == 0) ready.complete(null);
            release.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        }
    }

    /** Identifies a first reply deadline without mistaking other timeouts for the buffered control. */
    private static final class FirstReplyTimeout extends TimeoutException {
        private static final long serialVersionUID = 1L;

        /** Records the time spent awaiting the first response after a full block was delivered. */
        FirstReplyTimeout(long elapsed) {
            super("PING_REPLY_REQUIRED_BEFORE_EOF delivered=4096 replyBytes=0 afterDelivery=" + elapsed + "ns");
        }
    }

    /** Holds the observations needed for interactive delivery and validation. */
    private static final class Ping {
        private final Semaphore reply = new Semaphore(0);
        private final AtomicInteger received = new AtomicInteger();

        /** Begins the exchange before any reply has been read. */
        private Ping() {}

        /** Reads and verifies every ping reply before permitting the next request block. */
        void read(InputStream input, int length) throws Exception {
            byte[] block = new byte[EXCHANGE_BYTES];
            for (int offset = 0; offset < length;) {
                int count = Math.min(block.length, length - offset);
                for (int consumed = 0; consumed < count;) {
                    int n = input.read(block, consumed, count - consumed);
                    if (n < 0) throw new AssertionError("ProcessContainer ping reply ended early");
                    received.addAndGet(n);
                    verifyBytes("stdout", block, consumed, n, offset + consumed);
                    consumed += n;
                }
                offset += count;
                reply.release();
            }
            if (input.read() != -1) throw new AssertionError("ProcessContainer sent excess ping reply bytes");
        }

        /** Writes one block at a time and requires its first response while stdin is still open. */
        void write(OutputStream output, int length, long deadline) throws Exception {
            for (int offset = 0; offset < length;) {
                int count = Math.min(EXCHANGE_BYTES, length - offset);
                output.write(BLOCK, offset % BLOCK.length, count);
                output.flush();
                long delivered = System.nanoTime();
                long waitNanos = offset == 0 ? FIRST_REPLY_TIMEOUT.toNanos() : deadline - delivered;
                if (!reply.tryAcquire(waitNanos, TimeUnit.NANOSECONDS)) {
                    if (offset == 0 && count == EXCHANGE_BYTES && received.get() == 0) {
                        throw new FirstReplyTimeout(System.nanoTime() - delivered);
                    }
                    throw new TimeoutException("Incomplete ProcessContainer ping reply after offset " + offset);
                }
                offset += count;
            }
        }
    }

    /** Verifies the runtime and invokes the selected benchmark, capability probe or control. */
    public static void main(String[] args) throws Exception {
        if (args.length < 3 || !args[0].matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Expected DLL digest and the Windows performance command");
        }
        String mode = args[args.length - 1];
        boolean nativeImage = switch (mode) {
            case "jvm" -> false;
            case "native-image" -> true;
            default -> throw new IllegalArgumentException("Unknown execution mode " + mode);
        };
        String digest = args[0];
        if (args.length == 3 && args[1].equals("ffm-version")) {
            try (var client = Mxc.create()) {
                verifyRuntime(client.runtimeInfo(), digest, nativeImage);
                measureVersionCalls();
            }
            return;
        }
        if (args.length == 4 && args[1].equals("embedded")) {
            try (var client = Mxc.create()) {
                verifyRuntime(client.runtimeInfo(), digest, nativeImage);
                verifyInventory(Path.of(args[2]));
            }
            return;
        }
        if (args.length == 6 && args[2].equals("lifecycle")) {
            String placement = args[3];
            int iterations = boundedInt(args[4], 1, Integer.MAX_VALUE, "iterations");
            Path fixture = Path.of(args[1]);
            if (placement.startsWith("fixture-")) {
                try (var client = Mxc.create()) {
                    verifyRuntime(client.runtimeInfo(), digest, nativeImage);
                    WindowsLifetimeFixture.run(fixture, placement, iterations);
                }
            } else {
                WindowsRetentionProbe.run(digest, fixture, placement, iterations, nativeImage);
            }
            return;
        }
        boolean unavailable = args.length == 4 && args[2].equals("unavailable");
        if (!unavailable && args.length != 9) {
            throw new IllegalArgumentException(
                    "Expected DLL digest, request path, kind, bytes, stream, width, warmups, iterations and mode");
        }
        ExactRequest request = ExactRequest.of(Files.readString(Path.of(args[1])));
        var root = (JsonValue.ObjectValue) JsonValue.parse(request.json());
        if (!new JsonValue.StringValue("processcontainer").equals(root.values().get("containment"))) {
            throw new IllegalArgumentException("Expected an explicit ProcessContainer request");
        }
        if (unavailable) {
            try (var client = Mxc.create()) {
                verifyRuntime(client.runtimeInfo(), digest, nativeImage);
                verifyUnavailable(MxcDev.attach(client), request);
            }
            System.out.println("BACKEND_UNAVAILABLE");
            return;
        }
        Work work = Work.from(args[2], args[3], args[4]);
        int width = boundedInt(args[5], 1, 64, "concurrency width");
        int warmups = boundedInt(args[6], 0, Integer.MAX_VALUE, "warmups");
        int iterations = boundedInt(args[7], 1, Integer.MAX_VALUE, "iterations");
        measureWorkload(digest, nativeImage, request, work, width, warmups, iterations);
    }

    /** Requires the SDK to observe a native refusal of this valid ProcessContainer launch. */
    private static void verifyUnavailable(MxcDev sdk, ExactRequest request) throws InterruptedException {
        try {
            sdk.run(request, JsonOptions.defaults(), CaptureOptions.defaults());
        } catch (MxcException failure) {
            if (failure.code() == ErrorCode.BACKEND_UNAVAILABLE && failure.nativeDetail().isPresent()) return;
            throw failure;
        }
        throw new AssertionError("The SDK completed the ProcessContainer launch described as unavailable");
    }

    /** Parses a decimal parameter within the benchmark or SDK limits. */
    private static int boundedInt(String value, int min, int max, String name) {
        int parsed = Integer.parseInt(value);
        if (parsed < min || parsed > max) throw new IllegalArgumentException("Invalid " + name + " " + value);
        return parsed;
    }

    /** Confirms the execution mode and compares the installed DLL to the C reference's input. */
    static void verifyRuntime(RuntimeInfo runtime, String expectedDigest, boolean nativeImage) throws Exception {
        if (!runtime.runtimeId().equals("windows-x86_64") || runtime.nativeImage() != nativeImage) {
            throw new AssertionError("Unexpected runtime or execution mode " + runtime.runtimeId());
        }
        try (var library = Files.newInputStream(runtime.libraryPath())) {
            verifyDigest(library, expectedDigest, "Windows SDK native library");
        }
    }

    /** Verifies the content of an input stream and returns its exact byte count. */
    private static long verifyDigest(InputStream input, String expected, String label) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        long bytes = 0;
        byte[] block = new byte[65536];
        for (int size; (size = input.read(block)) != -1;) {
            digest.update(block, 0, size);
            bytes += size;
        }
        if (!expected.equals(HexFormat.of().formatHex(digest.digest()))) {
            throw new AssertionError("Unexpected digest for " + label);
        }
        return bytes;
    }

    /** Verifies each resource selected from the candidate JAR in this execution mode. */
    private static void verifyInventory(Path inventory) throws Exception {
        long bytes = 0;
        var resources = Files.readAllLines(inventory);
        if (resources.isEmpty()) throw new IllegalArgumentException("Empty runtime resource inventory");
        for (String line : resources) {
            String[] fields = line.split(" ", 2);
            if (fields.length != 2 || !fields[0].matches("[0-9a-f]{64}") || fields[1].isEmpty()) {
                throw new IllegalArgumentException("Invalid runtime resource inventory entry");
            }
            try (var resource = Mxc.class.getResourceAsStream("/" + fields[1])) {
                if (resource == null) throw new AssertionError("Missing embedded resource " + fields[1]);
                bytes += verifyDigest(resource, fields[0], fields[1]);
            }
        }
        System.out.println("EMBEDDED " + resources.size() + " " + bytes);
    }

    /** Times only native version calls and pointer checks after the SDK has loaded. */
    private static void measureVersionCalls() {
        long address = NativeGateway.mxc_version().address();
        if (address == 0) throw new AssertionError("Expected a native version pointer");
        for (int i = -10; i < 30; i++) {
            long started = System.nanoTime();
            for (int call = 0; call < 1024; call++) {
                if (NativeGateway.mxc_version().address() != address) {
                    throw new AssertionError("Native version pointer changed");
                }
            }
            long elapsed = System.nanoTime() - started;
            if (elapsed <= 0) throw new AssertionError("Invalid native version call duration");
            System.out.println(i < 0 ? "WARMUP" : "SAMPLE " + elapsed + " 0 0");
        }
    }

    /** Runs warmed and timed waves with bounded streaming and releases the entire SDK client. */
    private static void measureWorkload(String digest, boolean nativeImage, ExactRequest request, Work work,
                                        int width, int warmups, int iterations) throws Exception {
        int waves = Math.addExact(warmups, iterations);
        String capacityOverride = System.getenv("MXC_PERF_STREAM_BYTES");
        int capacity = capacityOverride == null ? ClientOptions.defaults().streamBufferBytes()
                : boundedInt(capacityOverride, 4096, 16 * 1024 * 1024, "stream buffer capacity");
        var options = ClientOptions.builder().maxActiveProcesses(width).streamBufferBytes(capacity)
                .closeTimeout(Duration.ofSeconds(15)).build();
        String retention = System.getenv("MXC_PERF_RETENTION_DIR");
        Path checkpoint = retention == null || !work.kind().equals("retention") ? null : Path.of(retention);
        boolean cold = "1".equals(System.getenv("MXC_PERF_COLD_LAUNCH"));
        long beforeOpen = System.nanoTime();
        try (var client = Mxc.create(options)) {
            long open = System.nanoTime() - beforeOpen;
            verifyRuntime(client.runtimeInfo(), digest, nativeImage);
            var sdk = MxcDev.attach(client);
            var workers = Executors.newVirtualThreadPerTaskExecutor();
            try {
                for (int i = 0; i < waves; i++) {
                    if (i == warmups) {
                        if (checkpoint != null) checkpoint(checkpoint, 0);
                        if (cold) System.out.println("OPEN " + open);
                    }
                    long elapsed = wave(workers, width, sdk, request, work);
                    if (i < warmups) {
                        System.out.println("WARMUP");
                    } else {
                        System.out.println("SAMPLE " + elapsed + " " + (long) width * work.stdout()
                                + " " + (long) width * work.stderr());
                        int measured = i - warmups + 1;
                        if (checkpoint != null && measured % 200 == 0) checkpoint(checkpoint, measured);
                    }
                }
                var counts = quiescent();
                if (counts.peakHandles() > width || counts.peakQueuedBytes() > 3L * width * capacity
                        || counts.peakCaptureBytes() != 0) {
                    throw new AssertionError("ProcessContainer exceeded the streaming resource budget " + counts);
                }
                if (capacityOverride != null && counts.peakEndpointBufferBytes() >= 3L * width * capacity) {
                    throw new AssertionError("ProcessContainer allocated its endpoint buffers eagerly " + counts);
                }
            } finally {
                workers.shutdownNow();
            }
        } catch (FirstReplyTimeout stalled) {
            if (stalled.getSuppressed().length == 0) System.err.println(stalled.getMessage());
            throw stalled;
        }
    }

    /** Waits for confirmed release of all stream and native resources owned by this launcher. */
    private static ResourceCounters.Snapshot quiescent() throws InterruptedException {
        long deadline = System.nanoTime() + CHECKPOINT_TIMEOUT.toNanos();
        ResourceCounters.Snapshot counts;
        do {
            counts = ResourceCounters.snapshot();
            if (counts.liveHandles() == 0 && counts.liveDescriptors() == 0 && counts.controlOwners() == 0
                    && counts.ioOwners() == 0 && counts.queryLeases() == 0 && counts.queuedBytes() == 0
                    && counts.endpointBufferBytes() == 0 && counts.captureBytes() == 0
                    && counts.handlesAcquired() == counts.handlesReleased()
                    && counts.descriptorsAcquired() == counts.descriptorsReleased()) return counts;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("ProcessContainer resources remained after cleanup " + counts);
    }

    /** Pairs a quiescent SDK observation with the external monitor outside measured wave timing. */
    private static void checkpoint(Path directory, int measured) throws Exception {
        quiescent();
        Files.createFile(directory.resolve(measured + ".ready"));
        Path acknowledged = directory.resolve(measured + ".ack");
        long deadline = System.nanoTime() + CHECKPOINT_TIMEOUT.toNanos();
        while (!Files.isRegularFile(acknowledged)) {
            if (System.nanoTime() >= deadline) throw new TimeoutException("No retention acknowledgement " + measured);
            Thread.sleep(10);
        }
    }

    /** Launches each child, observes the complete cohort and waits for verified completion and release. */
    private static long wave(ExecutorService workers, int width, MxcDev sdk, ExactRequest request, Work work)
            throws Exception {
        var admission = Admission.forWidth(width);
        var completions = new ExecutorCompletionService<Void>(workers);
        var pending = new ArrayList<Future<Void>>(width);
        long started = System.nanoTime();
        long deadline = started + WAVE_TIMEOUT.toNanos();
        try {
            for (int i = 0; i < width; i++) {
                pending.add(completions.submit(() -> {
                    try {
                        child(workers, sdk, request, work, admission, deadline);
                    } catch (Exception | Error problem) {
                        admission.ready().completeExceptionally(problem);
                        throw problem;
                    }
                    return null;
                }));
            }
            admission.ready().get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (work.kind().equals("emit") && ResourceCounters.snapshot().liveHandles() != width) {
                throw new AssertionError("Expected " + width + " simultaneous native ProcessContainer owners");
            }
            admission.release().complete(null);
            awaitCompletions(completions, width, deadline);
            long elapsed = System.nanoTime() - started;
            if (elapsed <= 0) throw new AssertionError("Invalid ProcessContainer wave duration");
            return elapsed;
        } finally {
            for (var operation : pending) {
                if (!operation.isDone()) operation.cancel(true);
            }
        }
    }

    /** Drains both outputs and feeds stdin without retaining a complete payload in memory. */
    private static void child(ExecutorService workers, MxcDev sdk, ExactRequest request, Work work,
                              Admission admission, long deadline) throws Exception {
        try (var process = sdk.spawn(request, JsonOptions.defaults(), SpawnOptions.defaults())) {
            var stdout = process.stdout().orElseThrow();
            var stderr = process.stderr().orElseThrow();
            var stdin = process.stdin().orElseThrow();
            var ping = work.interactive() ? new Ping() : null;
            var io = new ExecutorCompletionService<Void>(workers);
            var out = io.submit(() -> {
                try (stdout) {
                    admission.awaitRelease(deadline);
                    if (ping == null) drain("stdout", stdout, work.stdout());
                    else ping.read(stdout, work.stdout());
                }
                return null;
            });
            var err = io.submit(() -> {
                try (stderr) {
                    admission.awaitRelease(deadline);
                    drain("stderr", stderr, work.stderr());
                }
                return null;
            });
            var input = io.submit(() -> {
                try (stdin) {
                    admission.release().get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                    if (work.kind().equals("emit")) stdin.write(0);
                    if (ping == null) feed(stdin, work.input());
                    else ping.write(stdin, work.input(), deadline);
                }
                return null;
            });
            try {
                awaitCompletions(io, 3, deadline);
                var outcome = process.waitFor(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
                if (!outcome.succeeded()) {
                    throw new AssertionError("ProcessContainer exited with code " + outcome.exitCode()
                            + ", reason " + outcome.reason() + ", timeout " + outcome.timedOut());
                }
            } finally {
                for (var task : new Future<?>[] {out, err, input}) {
                    if (!task.isDone()) task.cancel(true);
                }
            }
        }
    }

    /** Observes tasks in completion order under one monotonic deadline. */
    private static void awaitCompletions(ExecutorCompletionService<Void> tasks, int count, long deadline)
            throws Exception {
        for (int i = 0; i < count; i++) {
            var complete = tasks.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (complete == null) throw new TimeoutException("The ProcessContainer wave did not finish");
            try {
                complete.get();
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof FirstReplyTimeout stalled) throw stalled;
                throw failure;
            }
        }
    }

    /** Sends repeated deterministic blocks without allocating a full input payload. */
    private static void feed(OutputStream output, int length) throws Exception {
        for (int remaining = length; remaining > 0;) {
            int count = Math.min(remaining, BLOCK.length);
            output.write(BLOCK, 0, count);
            remaining -= count;
        }
    }

    /** Verifies the exact stream bytes and length, including natural end of file. */
    private static void drain(String name, InputStream input, int length) throws Exception {
        byte[] data = new byte[BLOCK.length];
        int offset = 0;
        for (int count; (count = input.read(data)) != -1;) {
            if (count > length - offset) throw new AssertionError("Excess ProcessContainer " + name + " bytes");
            verifyBytes(name, data, 0, count, offset);
            offset += count;
        }
        if (offset != length) {
            throw new AssertionError("ProcessContainer " + name + " ended after " + offset + " of " + length + " bytes");
        }
    }

    /** Compares a block against the modulo-256 byte sequence at its absolute stream offset. */
    private static void verifyBytes(String stream, byte[] bytes, int from, int count, int offset) {
        for (int i = 0; i < count; i++) {
            if (bytes[from + i] != (byte) (offset + i)) {
                throw new AssertionError("ProcessContainer " + stream + " differs at byte " + (offset + i));
            }
        }
    }
}
