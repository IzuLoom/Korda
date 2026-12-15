package acceptance.performance;

import static acceptance.parity.Observations.require;

import acceptance.parity.Observations;
import acceptance.parity.PolicyCorpus;
import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.tests.NativeLifetimeFixture;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/** Timed public-SDK workload. Each recorded interval includes confirmed native release. */
public final class PerformanceProbe {
    private static final boolean MACOS = System.getProperty("os.name").equals("Mac OS X");
    private static final Object SEATBELT_ADMISSION = new Object();
    private static final Duration DEADLINE = Duration.ofSeconds(60);
    private static final byte[] BLOCK = Observations.sequence(65536);

    /** Prevents construction of the standalone performance observation program. */
    private PerformanceProbe() {}

    /** Defines a workload command and its expected input, output and terminal behavior. */
    record Work(String command, int input, int stdout, int stderr, boolean pty, int delayMillis) {
        /** Selects a workload for the requested transfer pattern and builds its comparison dimensions. */
        static Work of(String kind, int bytes, String stream) {
            return switch (kind) {
                case "empty", "retention" -> new Work("empty", 0, 0, 0, false, 0);
                case "emit" -> new Work("emit " + bytes + " " + stream, 0,
                        stream.equals("stderr") ? 0 : bytes, stream.equals("stdout") ? 0 : bytes, false, 0);
                case "ping", "ping-buffered", "buffered-control" -> new Work("ping " + bytes, bytes, bytes, 0, false, 0);
                case "duplex" -> new Work("duplex " + bytes, bytes, bytes, bytes, false, 0);
                case "pty", "pty-stalled" -> new Work("pty-large " + bytes, 0, bytes, 0, true,
                        kind.equals("pty-stalled") ? 1500 : 0);
                default -> throw new IllegalArgumentException("Unknown workload " + kind);
            };
        }
    }

    /** Returns the lowercase SHA-256 digest of the transferred bytes. */
    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /** Computes the expected digest of a deterministic output without retaining the full payload. */
    private static String expected(int length) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (int offset = 0; offset < length; offset += BLOCK.length)
            digest.update(BLOCK, 0, Math.min(length - offset, BLOCK.length));
        return HexFormat.of().formatHex(digest.digest());
    }

    /** Tracks the last verified progress across concurrent stream tasks for the stall watchdog. */
    private static final class IoProgress {
        private final AtomicLong last = new AtomicLong(System.nanoTime());
        /** Records a monotonic timestamp for verified IO progress. */
        void observed() { last.accumulateAndGet(System.nanoTime(), Math::max); }
        /** Waits for a stream task until it completes or no progress occurs within the deadline. */
        <T> T await(Future<T> result) throws Exception {
            while (true) {
                long previous = last.get();
                long remaining = DEADLINE.toNanos() - (System.nanoTime() - previous);
                try {
                    return result.get(Math.max(0, remaining), TimeUnit.NANOSECONDS);
                } catch (TimeoutException stalled) {
                    if (last.get() == previous) throw new TimeoutException("No verified stream progress within " + DEADLINE);
                }
            }
        }
    }

    /** Drains an output stream, verifying its byte pattern and count while recording read progress. */
    private static String drain(InputStream input, int length, int delay, CyclicBarrier firstRead,
                                CyclicBarrier readerReady, IoProgress progress) throws Exception {
        if (delay > 0) Thread.sleep(delay);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        int total = 0;
        try (input) {
            byte[] buffer = new byte[65536];
            if (readerReady != null) readerReady.await(DEADLINE.toSeconds(), TimeUnit.SECONDS);
            progress.observed();
            for (int n; (n = input.read(buffer)) >= 0;) {
                if (total == 0 && n > 0 && firstRead != null) firstRead.await(DEADLINE.toSeconds(), TimeUnit.SECONDS);
                total = Math.addExact(total, n);
                require(total <= length, "Excess bytes from isolated command");
                digest.update(buffer, 0, n);
                if (n > 0) progress.observed();
            }
        }
        require(total == length, "Truncated output " + total + "/" + length);
        progress.observed();
        return HexFormat.of().formatHex(digest.digest());
    }

    /** Transfers the expected input pattern to process stdin and closes it when the transfer ends. */
    private static void feed(OutputStream output, int bytes, IoProgress progress) throws Exception {
        try (output) {
            for (int offset = 0; offset < bytes; offset += BLOCK.length) {
                output.write(BLOCK, 0, Math.min(bytes - offset, BLOCK.length));
                progress.observed();
            }
        }
        progress.observed();
    }

    /** Tracks the delivery and first reply times of the buffered stream control case. */
    private static final class FirstExchange {
        private final CompletableFuture<Long> delivery = new CompletableFuture<>();
        private final CompletableFuture<Long> reply = new CompletableFuture<>();

        /** Requires the first reply to arrive within five seconds of the verified delivery time. */
        void requireReply(IoProgress progress) throws Exception {
            long sent = progress.await(delivery);
            long limit = TimeUnit.SECONDS.toNanos(5);
            try {
                long received = reply.get(Math.max(0, limit - (System.nanoTime() - sent)), TimeUnit.NANOSECONDS);
                if (received - sent > limit) throw new TimeoutException("Late first reply");
            } catch (TimeoutException overdue) {
                throw new AssertionError("PING_REPLY_REQUIRED_BEFORE_EOF after first 4096 bytes delivered", overdue);
            }
        }
    }

    /** Alternates bounded writes and reads and checks the round trip payload and progress. */
    private static String ping(MxcProcess process, int total, IoProgress progress, FirstExchange first) throws Exception {
        final int step = 4096;
        byte[] reply = new byte[step];
        var hash = MessageDigest.getInstance("SHA-256");
        try (InputStream input = process.stdout().orElseThrow()) {
            try (OutputStream output = process.stdin().orElseThrow()) {
                for (int offset = 0; offset < total; offset += step) {
                    int length = Math.min(step, total - offset);
                    output.write(BLOCK, offset % BLOCK.length, length);
                    output.flush();
                    if (offset == 0) first.delivery.complete(System.nanoTime());
                    progress.observed();
                    require(input.readNBytes(reply, 0, length) == length, "Interactive reply ended early");
                    for (int i = 0; i < length; i++) require(reply[i] == (byte) (offset + i), "Wrong interactive byte");
                    hash.update(reply, 0, length);
                    if (offset == 0) first.reply.complete(System.nanoTime());
                    progress.observed();
                }
            }
            require(input.read() == -1, "Unexpected trailing interactive output");
        } catch (Exception | Error failure) {
            first.delivery.completeExceptionally(failure);
            first.reply.completeExceptionally(failure);
            throw failure;
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    /** Samples simultaneous used heap while the operation is running. */
    static final class HeapObserver implements AutoCloseable {
        private final Thread worker;
        private volatile long peak;
        private volatile long samples;

        /** Starts a daemon that samples managed heap use every ten milliseconds. */
        HeapObserver() {
            worker = Thread.ofPlatform().daemon(true).name("performance-heap-sampler").start(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    Runtime runtime = Runtime.getRuntime();
                    peak = Math.max(peak, runtime.totalMemory() - runtime.freeMemory());
                    samples++;
                    try { Thread.sleep(10); }
                    catch (InterruptedException done) { return; }
                }
            });
        }

        /** Stops the heap sampler and restores caller interruption if shutdown was interrupted. */
        @Override public void close() {
            worker.interrupt();
            try { worker.join(java.time.Duration.ofSeconds(5)); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }

        /** Reports the measured peak heap, sample count and interval. */
        Map<String, Long> measurement() {
            return Map.of("sampledPeakHeapBytes", peak, "samples", samples, "intervalMillis", 10L);
        }
    }

    /** Skips a procfs task that exited before open or read, preserving unrelated I/O failures. */
    static <T> T readProcTask(Callable<T> read) throws Exception {
        try {
            return read.call();
        } catch (IOException failure) {
            String reason = failure instanceof FileSystemException file ? file.getReason() : failure.getMessage();
            if (failure instanceof NoSuchFileException || "No such process".equals(reason)) return null;
            throw failure;
        }
    }

    /**
     * Collects an already completed or cancelled cohort in submission order, preserving all failures
     * and reporting an originating failure ahead of its broken-barrier or cancellation consequences.
     */
    static <T> List<T> collectResults(List<? extends Future<T>> results) throws Exception {
        var values = new ArrayList<T>();
        var failures = new ArrayList<Exception>();
        for (var result : results) {
            try { values.add(result.get()); }
            catch (ExecutionException | CancellationException failure) { failures.add(failure); }
        }
        if (!failures.isEmpty()) {
            Exception primary = failures.stream().filter(failure -> !(failure instanceof CancellationException)
                    && !(failure.getCause() instanceof BrokenBarrierException)
                    && !(failure.getCause() instanceof CancellationException)).findFirst().orElse(failures.getFirst());
            for (var failure : failures) if (failure != primary) primary.addSuppressed(failure);
            throw primary;
        }
        return values;
    }

    /** Samples Linux process resources and identifies live owner and bridge threads by kernel name. */
    private static void linuxSnapshot(Map<String, Long> counts) throws Exception {
        long descriptors, threads, owners = 0, bridges = 0;
        try (var children = Files.list(Path.of("/proc/self/fd"))) { descriptors = children.count(); }
        try (var tasks = Files.list(Path.of("/proc/self/task"))) {
            List<Path> ids = tasks.toList();
            threads = ids.size();
            for (Path task : ids) {
                String name = readProcTask(() -> Files.readString(task.resolve("comm")).strip());
                if (name == null) continue;
                if (name.equals("mxc-io") || name.equals("mxc-control")) owners++;
                if (name.startsWith("mxc-pty-output-") || name.startsWith("mxc-pty-input-b")) bridges++;
            }
        }
        counts.put("fds", descriptors);
        counts.put("osThreads", threads);
        counts.put("owners", owners);
        counts.put("ptyBridges", bridges);
        for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
            if (line.startsWith("VmRSS:")) counts.put("rssBytes", Long.parseLong(line.split("\\s+")[1]) * 1024);
        }
    }

    /** Samples real descriptor, thread, native owner and PTY bridge counts from the current process. */
    public static Map<String, Long> snapshot() throws Exception {
        var counts = new LinkedHashMap<String, Long>(sdkCounters());
        if (MACOS) counts.putAll(NativeLifetimeFixture.macSnapshot());
        else linuxSnapshot(counts);
        long gc = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(bean -> Math.max(0, bean.getCollectionCount())).sum();
        counts.put("heapBytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory());
        counts.put("gcCollections", gc);
        if (ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean bean
                && bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled()) {
            long allocated = bean.getTotalThreadAllocatedBytes();
            if (allocated >= 0) counts.put("totalThreadAllocatedBytes", allocated);
        }
        return counts;
    }

    /** Exports the SDK's live and peak resource counters for the performance report. */
    private static Map<String, Long> sdkCounters() {
        var sdk = ResourceCounters.snapshot();
        return Map.ofEntries(Map.entry("liveHandles", sdk.liveHandles()), Map.entry("peakHandles", sdk.peakHandles()),
                Map.entry("liveDescriptors", sdk.liveDescriptors()), Map.entry("peakDescriptors", sdk.peakDescriptors()),
                Map.entry("controlOwners", sdk.controlOwners()), Map.entry("peakControlOwners", sdk.peakControlOwners()),
                Map.entry("ioOwners", sdk.ioOwners()), Map.entry("peakIoOwners", sdk.peakIoOwners()),
                Map.entry("queryLeases", sdk.queryLeases()), Map.entry("queuedBytes", sdk.queuedBytes()),
                Map.entry("peakQueuedBytes", sdk.peakQueuedBytes()), Map.entry("bufferBytes", sdk.endpointBufferBytes()),
                Map.entry("peakBufferBytes", sdk.peakEndpointBufferBytes()), Map.entry("captureBytes", sdk.captureBytes()),
                Map.entry("peakCaptureBytes", sdk.peakCaptureBytes()), Map.entry("handlesAcquired", sdk.handlesAcquired()),
                Map.entry("handlesReleased", sdk.handlesReleased()), Map.entry("descriptorsAcquired", sdk.descriptorsAcquired()),
                Map.entry("descriptorsReleased", sdk.descriptorsReleased()));
    }

    /** Waits for resource counts to return to the allowed baseline after the workload. */
    private static Map<String, Long> quiescent(Map<String, Long> baseline, boolean checkFds) throws Exception {
        long deadline = System.nanoTime() + DEADLINE.toNanos();
        do {
            Map<String, Long> now = snapshot();
            if (now.get("liveHandles") == 0 && now.get("owners") == 0 && now.get("ptyBridges") == 0
                    && now.get("liveDescriptors") == 0 && now.get("controlOwners") == 0 && now.get("ioOwners") == 0
                    && now.get("queryLeases") == 0 && now.get("queuedBytes") == 0 && now.get("bufferBytes") == 0
                    && now.get("captureBytes") == 0 && now.get("handlesAcquired").equals(now.get("handlesReleased"))
                    && now.get("descriptorsAcquired").equals(now.get("descriptorsReleased"))
                    && (!checkFds || now.get("fds") <= baseline.get("fds"))) return now;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Resources remained after physical cleanup: baseline=" + baseline + " now=" + snapshot());
    }

    /** Carries measured spawn, transfer, wait and cleanup timings for a verified workload. */
    record Timing(long total, long spawn, long streams, long waiting, long cleanup) {}

    /** Avoids overlapping Seatbelt launches while retaining all children for the transfer barrier. */
    private static MxcProcess spawn(Mxc client, ContainerRequest request, Work work, int width) throws InterruptedException {
        if (MACOS && width > 1) {
            synchronized (SEATBELT_ADMISSION) {
                return work.pty() ? client.spawnPty(request, PtySize.defaults()) : client.spawn(request);
            }
        }
        return work.pty() ? client.spawnPty(request, PtySize.defaults()) : client.spawn(request);
    }

    /**
     * Runs one matched backend workload and checks IO completion and output correctness before recording
     * its timings.
     */
    private static Timing child(Mxc client, ContainerRequest request, Work work, CyclicBarrier started, CyclicBarrier readerReady,
                              int wireOutBytes, String expectedOut, String expectedErr, boolean verifyFairness, String kind) throws Exception {
        long start = System.nanoTime();
        long spawned, streamEnded, waited, cleaned, transferStart;
        try (MxcProcess process = spawn(client, request, work, started.getParties())) {
            spawned = System.nanoTime();
            var io = Executors.newVirtualThreadPerTaskExecutor();
            Throwable failure = null;
            try {
                started.await(DEADLINE.toSeconds(), TimeUnit.SECONDS);
                transferStart = System.nanoTime();
                var progress = new IoProgress();
                var fairness = verifyFairness && work.stdout() > BLOCK.length && work.stderr() > BLOCK.length
                        ? new CyclicBarrier(2) : null;
                var err = work.pty() ? null : io.submit(() -> drain(process.stderr().orElseThrow(), work.stderr(), 0, fairness, null, progress));
                if (work.pty()) require(process.stderr().isEmpty(), "PTY output must be merged");
                if (kind.equals("ping") || kind.equals("ping-buffered")) {
                    var first = new FirstExchange();
                    var echo = io.submit(() -> ping(process, work.input(), progress, first));
                    if (kind.equals("ping-buffered")) first.requireReply(progress);
                    require(progress.await(echo).equals(expectedOut), "Wrong interactive checksum");
                } else {
                    var out = io.submit(() -> drain(process.stdout().orElseThrow(), wireOutBytes, work.delayMillis(), fairness, readerReady, progress));
                    // Closing a Darwin PTY before the child selects raw mode echoes VEOF as ^D and
                    // two backspaces. These output-only cases keep stdin open through the last read.
                    boolean deferEof = MACOS && work.pty();
                    if (!deferEof) {
                        var writer = io.submit(() -> { feed(process.stdin().orElseThrow(), work.input(), progress); return true; });
                        progress.await(writer);
                    }
                    require(progress.await(out).equals(expectedOut), "Wrong stdout checksum");
                    if (deferEof) process.stdin().orElseThrow().close();
                }
                if (err != null) require(progress.await(err).equals(expectedErr), "Wrong stderr checksum");
                streamEnded = System.nanoTime();
                require(process.waitFor(DEADLINE).succeeded(), "Isolated command did not exit successfully");
                waited = System.nanoTime();
            } catch (Exception | Error problem) {
                failure = problem;
                throw problem;
            } finally {
                var closing = process.closeAsync();
                io.shutdownNow();
                CleanupReport cleanup = closing.toCompletableFuture().get(DEADLINE.toSeconds(), TimeUnit.SECONDS);
                cleaned = System.nanoTime();
                if (!cleanup.succeeded()) {
                    var problem = new AssertionError("Native child cleanup failed: " + cleanup.failures());
                    if (failure == null) throw problem;
                    failure.addSuppressed(problem);
                }
            }
        }
        return new Timing(cleaned - start, spawned - start, streamEnded - transferStart, waited - streamEnded, cleaned - waited);
    }

    /**
     * Measures the terminal transformation using an actual short isolated workload.
     *
     * @param args mode, sandbox path, workload path, and backend
     * @throws Exception if the launch, stream drain, or process cleanup fails
     */
    private static void terminalCalibration(String[] args) throws Exception {
        var corpus = new PolicyCorpus(Path.of(args[1]), Path.of(args[2]), args[3]);
        try (Mxc client = Mxc.create();
             MxcProcess process = client.spawnPty(corpus.workload("pty-large 4096"), PtySize.defaults())) {
            byte[] data = process.stdout().orElseThrow().readNBytes(8193);
            require(data.length <= 8192, "Calibration produced too much terminal data");
            require(process.waitFor(DEADLINE).succeeded(), "Calibration workload failed");
            System.out.println(Observations.value(Map.of("bytes", data.length, "sha256", hash(data))).toJson());
        }
    }

    /**
     * Runs the requested profile and reports timings and resource observations.
     *
     * @param args probe mode and workload parameters
     * @throws Exception if the probe cannot complete the requested observation
     */
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("probe-controls")) {
            PerformanceProbeControls.run();
            return;
        }
        if (args.length == 4 && args[0].equals("terminal-calibration")) {
            terminalCalibration(args);
            return;
        }
        if (args.length == 1 && args[0].equals("ffm-crossing")) {
            // Separate probe: no backend launch, JSON parsing, Java executor, or string decoding.
            long address = NativeGateway.mxc_version().address();
            require(address != 0, "Pinned native version pointer is absent");
            for (int iteration = -10; iteration < 30; iteration++) {
                long start = System.nanoTime();
                for (int n = 0; n < 1024; n++)
                    require(NativeGateway.mxc_version().address() == address, "Pinned native version pointer changed");
                long elapsed = System.nanoTime() - start;
                if (iteration >= 0) System.out.println("SAMPLE " + Observations.value(
                        Map.of("latencyNanos", elapsed, "calls", 1024)).toJson());
            }
            return;
        }
        if (args.length == 2 && args[0].equals("embedded")) {
            long count = 0, bytes = 0;
            for (String line : Files.readAllLines(Path.of(args[1]))) {
                String[] fields = line.split(" ", 2);
                try (var resource = Mxc.class.getResourceAsStream("/" + fields[1])) {
                    require(resource != null, "Missing runtime-selected resource " + fields[1]);
                    byte[] content = resource.readAllBytes();
                    require(hash(content).equals(fields[0]), "Embedded resource differs from main JAR: " + fields[1]);
                    bytes += content.length;
                    count++;
                }
            }
            System.out.println(Observations.value(Map.of("resourceCount", count, "uncompressedBytes", bytes)).toJson());
            return;
        }
        if (args.length == 6 && args[0].equals("retention-probe")) {
            io.github.izuloom.korda.mxc.tests.RetentionProbe.run(args);
            return;
        }
        // root workload profile kind bytes stream concurrency warmups iterations
        if (args.length != 9 && args.length != 11) throw new IllegalArgumentException("Expected the performance workload parameters");
        var corpus = new PolicyCorpus(Path.of(args[0]), Path.of(args[1]), args[2]);
        boolean cohort = args[3].startsWith("cohort-");
        String kind = cohort ? args[3].substring("cohort-".length()) : args[3];
        Work work = Work.of(kind, Integer.parseInt(args[4]), args[5]);
        int width = Integer.parseInt(args[6]), warmups = Integer.parseInt(args[7]), iterations = Integer.parseInt(args[8]);
        ContainerRequest request = args[3].equals("ping-buffered") || args[3].equals("buffered-control")
                ? corpus.request("/bin/sh -c " + PolicyCorpus.quote("cat > delayed-input.bin && cat delayed-input.bin")) : corpus.workload((cohort ? "cohort " : "") + work.command());
        String requestHash = hash(request.toJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path requests = corpus.root.resolveSibling("requests");
        Files.createDirectories(requests);
        Files.writeString(requests.resolve(requestHash + ".json"), request.toJson());
        if (args.length == 11 && !work.pty()) throw new IllegalArgumentException("Only PTY workloads have a terminal wire contract");
        int wireOutBytes = args.length == 11 ? Integer.parseInt(args[9]) : work.stdout();
        String out = args.length == 11 ? args[10] : expected(work.stdout());
        String err = expected(work.stderr());
        Path gate = cohort ? corpus.root.resolve(".korda-c07-transfer") : null;
        if (gate != null && Files.exists(gate)) throw new IllegalStateException("Concurrent workload gate already exists");
        long beforeOpen = System.nanoTime();
        boolean preflight = System.getenv("MXC_PERF_VERIFY") != null;
        boolean cold = System.getenv("MXC_PERF_COLD_LAUNCH") != null;
        int capacity = Integer.parseInt(System.getenv().getOrDefault("MXC_PERF_STREAM_BYTES",
                Integer.toString(ClientOptions.defaults().streamBufferBytes())));
        var options = ClientOptions.builder().streamBufferBytes(capacity).build();
        try (Mxc client = Mxc.create(options); var pool = Executors.newVirtualThreadPerTaskExecutor();
             var heap = cold ? null : new HeapObserver()) {
            var identity = client.runtimeInfo();
            long openNanos = System.nanoTime() - beforeOpen;
            Map<String, Long> before = null;
            for (int n = -warmups; n < iterations; n++) {
                if (n == 0) {
                    if (!cold) System.gc();
                    before = cold ? Map.of() : snapshot();
                }
                var peak = new LinkedHashMap<String, Long>();
                var started = new CyclicBarrier(width, () -> {
                    try { peak.putAll(preflight ? snapshot() : sdkCounters()); }
                    catch (Exception failure) { throw new IllegalStateException(failure); }
                });
                var readerReady = !cohort ? null : new CyclicBarrier(width, () -> {
                    peak.put("readyReaders", (long) width);
                    try { Files.createFile(gate); }
                    catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                });
                List<Callable<Timing>> children = new ArrayList<>();
                for (int i = 0; i < width; i++)
                    children.add(() -> child(client, request, work, started, readerReady, wireOutBytes, out, err, preflight, kind));
                long start = System.nanoTime();
                var results = pool.invokeAll(children, DEADLINE.multipliedBy(3).toMillis(), TimeUnit.MILLISECONDS);
                long elapsed = System.nanoTime() - start;
                List<Timing> timings;
                try {
                    timings = collectResults(results);
                } finally {
                    if (cohort) Files.deleteIfExists(gate);
                }
                if (n >= 0) {
                    var row = new LinkedHashMap<String, Object>();
                    row.put("latencyNanos", elapsed);
                    row.put("childrenNanos", timings.stream().map(Timing::total).toList());
                    row.put("spawnNanos", timings.stream().map(Timing::spawn).toList());
                    row.put("transferNanos", timings.stream().map(Timing::streams).toList());
                    row.put("waitNanos", timings.stream().map(Timing::waiting).toList());
                    row.put("cleanupNanos", timings.stream().map(Timing::cleanup).toList());
                    row.put("openNanos", openNanos); row.put("atAdmission", peak);
                    row.put("bytes", (long) width * (work.input() + work.stdout() + work.stderr()));
                    row.put("wireBytes", (long) width * (work.input() + wireOutBytes + work.stderr()));
                    row.put("requestSha256", requestHash); row.put("runtimeId", identity.runtimeId());
                    row.put("nativeImage", identity.nativeImage());
                    System.out.println("SAMPLE " + Observations.value(row).toJson());
                } else {
                    System.out.println("VERIFIED_WARMUP");
                }
            }
            require(client.closeAsync().toCompletableFuture().get(60, TimeUnit.SECONDS).succeeded(), "Client cleanup failed");
            if (!cold) {
                System.gc();
                var after = quiescent(before, warmups > 0);
                require(after.get("peakQueuedBytes") <= 3L * width * capacity, "Configured stream queue budget exceeded");
                require(after.get("peakCaptureBytes") == 0, "Streaming workload retained a capture");
                require(after.get("peakHandles") <= width, "More native handles than admitted children");
                if (System.getenv("MXC_PERF_STREAM_BYTES") != null)
                    require(after.get("peakBufferBytes") < 3L * width * capacity, "Endpoint buffers were allocated eagerly");
                System.out.println("QUIESCENT " + Observations.value(Map.of("before", before, "after", after, "heapUnderLoad", heap.measurement())).toJson());
            }
        }
    }
}
