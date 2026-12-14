import io.github.izuloom.korda.mxc.CancellationDisposition;
import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.SpawnOptions;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Measures SDK observation cancellation and physical cleanup against blocked Windows workloads. */
final class WindowsRetentionProbe {
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final byte[] INPUT = new byte[64 * 1024];
    private static final int WARMUPS = 10;

    /** Prevents instantiation of the standalone lifecycle probe. */
    private WindowsRetentionProbe() {}

    /** Waits for an observed placement or resource release within the cleanup budget. */
    private static void await(BooleanSupplier condition, String failure) throws InterruptedException {
        long deadline = System.nanoTime() + LIMIT.toNanos();
        while (!condition.getAsBoolean()) {
            require(System.nanoTime() < deadline, failure);
            Thread.sleep(1);
        }
    }

    /** Fails qualification when an observable lifecycle contract is violated. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /** Uses the workload executable itself as a long-lived OS handle observer outside ProcessContainer. */
    private static final class HandleObserver implements AutoCloseable {
        private final Process process;
        private final BufferedReader responses;

        /** Opens an observer for this launcher, with fixed instrumentation handle overhead. */
        HandleObserver(Path workload) throws IOException {
            process = new ProcessBuilder(workload.toString(), "resources", Long.toString(ProcessHandle.current().pid()))
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            responses = process.inputReader(StandardCharsets.US_ASCII);
        }

        /** Queries the launcher's current Windows HANDLE count. */
        long count() throws IOException {
            process.getOutputStream().write('H');
            process.getOutputStream().flush();
            String result = responses.readLine();
            require(result != null && result.matches("[1-9][0-9]*"), "Missing Windows launcher HANDLE count");
            return Long.parseLong(result);
        }

        /** Waits for deferred runtime releases before comparing the final HANDLE count. */
        long quiescentCount(long baseline) throws IOException, InterruptedException {
            long deadline = System.nanoTime() + LIMIT.toNanos();
            long handles;
            do {
                handles = count();
                if (handles <= baseline) return handles;
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Launcher retained Windows HANDLEs: " + baseline + " -> " + handles);
        }

        /** Closes inputs and waits for the helper to release its observation handle. */
        @Override public void close() throws IOException {
            try {
                process.getOutputStream().close();
                require(process.waitFor(LIMIT.toSeconds(), TimeUnit.SECONDS) && process.exitValue() == 0,
                        "Windows handle observer did not exit cleanly");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while closing the HANDLE observer", interrupted);
            } finally {
                process.destroyForcibly();
                responses.close();
            }
        }
    }

    /** Builds one fixed ProcessContainer command and grants access to its workload file. */
    private static ExactRequest request(Path workload, String placement) {
        String command = "\"" + workload + "\" " + switch (placement) {
            case "blocked-input", "blocked-output" -> placement;
            case "descendant" -> "spawn-descendant";
            default -> throw new IllegalArgumentException("Unknown lifecycle placement " + placement);
        };
        return ExactRequest.of(new JsonValue.ObjectValue(Map.of(
                "version", new JsonValue.StringValue("1.0.0"),
                "containment", new JsonValue.StringValue("processcontainer"),
                "filesystem", new JsonValue.ObjectValue(Map.of("readonlyPaths",
                        new JsonValue.ArrayValue(List.of(new JsonValue.StringValue(workload.toString()))))),
                "process", new JsonValue.ObjectValue(Map.of("commandLine", new JsonValue.StringValue(command),
                        "timeout", new JsonValue.NumberValue(BigDecimal.valueOf(60_000)))))).toJson());
    }

    /** Reads the descendant's own PID from the inherited output pipe. */
    private static long descendantPid(InputStream output) throws IOException {
        long pid = 0;
        for (int digits = 0; digits <= 10; digits++) {
            int value = output.read();
            if (value == '\n' && pid > 0 && pid <= 0xffff_ffffL) return pid;
            require(digits < 10 && value >= '0' && value <= '9', "Invalid descendant PID marker");
            pid = pid * 10 + value - '0';
        }
        throw new AssertionError("Incomplete descendant PID marker");
    }

    /** Looks up the live process before cancelling, so release checks bind to the same process identity. */
    private static ProcessHandle liveProcess(long pid) {
        return ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
                .orElseThrow(() -> new AssertionError("Expected live Windows process " + pid));
    }

    /** Performs one cancel and close when the workload's input, output or descendant is demonstrably blocked. */
    private static long[] race(MxcDev sdk, ExactRequest request, String placement, int capacity) throws Exception {
        var participantFailure = new AtomicReference<Throwable>();
        var closing = new AtomicBoolean();
        Thread participant = null;
        try (var child = sdk.spawn(request, JsonOptions.defaults(), SpawnOptions.defaults())) {
            ProcessHandle parent = liveProcess(child.pid());
            ProcessHandle descendant = null;
            if (placement.equals("blocked-input")) {
                var input = child.stdin().orElseThrow();
                participant = Thread.ofVirtual().start(() -> {
                    try {
                        while (!closing.get()) input.write(INPUT);
                    } catch (IOException failure) {
                        if (!closing.get()) participantFailure.set(failure);
                    } catch (Throwable failure) {
                        participantFailure.set(failure);
                    }
                });
            } else {
                var output = child.stdout().orElseThrow();
                if (placement.equals("descendant")) {
                    long pid = descendantPid(output);
                    require(pid != parent.pid(), "The direct child impersonated its descendant");
                    descendant = liveProcess(pid);
                }
                participant = Thread.ofVirtual().start(() -> {
                    try {
                        require(output.read() == -1 && closing.get(), "The child closed stdout before cancellation");
                    } catch (IOException failure) {
                        if (!closing.get()) participantFailure.set(failure);
                    } catch (Throwable failure) {
                        participantFailure.set(failure);
                    }
                });
            }
            Thread blocked = participant;
            long expectedQueued = placement.equals("descendant") ? 0 : capacity;
            await(() -> participantFailure.get() != null || (blocked.getState() == Thread.State.WAITING
                            && ResourceCounters.snapshot().queuedBytes() == expectedQueued),
                    "SDK stream did not reach the blocked " + placement + " placement");
            require(participantFailure.get() == null, "Blocked IO terminated prematurely: " + participantFailure.get());
            if (placement.equals("blocked-output")) {
                require(child.stderr().orElseThrow().available() == capacity, "The blocked queue was not stderr");
            }
            require(child.poll().isEmpty(), "The workload exited before the close request");
            var observation = child.waitForAsync();
            long start = System.nanoTime();
            require(observation.cancel() == CancellationDisposition.ACCEPTED, "The blocked wait could not be cancelled");
            try {
                observation.await(LIMIT);
                throw new AssertionError("A cancelled observer returned a result");
            } catch (CancellationException expected) {
                // Observation cancellation leaves physical cleanup to the owner.
            }
            long cancelled = System.nanoTime() - start;
            require(parent.isAlive() && (descendant == null || descendant.isAlive()),
                    "Cancelling an observation terminated its workload before physical close");
            closing.set(true);
            var report = child.closeAsync().toCompletableFuture().get(LIMIT.toSeconds(), TimeUnit.SECONDS);
            require(report.succeeded(), "Physical cleanup failed for " + placement + ": "
                    + report.failures().stream().map(failure -> failure.code() + " " + failure.message()).toList());
            blocked.join(LIMIT);
            require(!blocked.isAlive() && participantFailure.get() == null,
                    "Blocked IO survived or failed during cleanup: " + participantFailure.get());
            ProcessHandle endpointHolder = descendant;
            await(() -> !parent.isAlive() && (endpointHolder == null || !endpointHolder.isAlive()),
                    "A launcher or endpoint-holding descendant survived cleanup");
            return new long[]{cancelled, System.nanoTime() - start};
        } finally {
            if (participant != null && participant.isAlive()) {
                participant.interrupt();
                participant.join(LIMIT);
                require(!participant.isAlive(), "IO participant retained after cleanup");
            }
        }
    }

    /** Waits for physical SDK resources to return to zero after an operation closes. */
    private static ResourceCounters.Snapshot quiescent() throws InterruptedException {
        await(() -> {
            var now = ResourceCounters.snapshot();
            return now.liveHandles() == 0 && now.liveDescriptors() == 0 && now.controlOwners() == 0
                    && now.ioOwners() == 0 && now.queryLeases() == 0 && now.queuedBytes() == 0
                    && now.endpointBufferBytes() == 0 && now.captureBytes() == 0;
        }, "SDK resources remained live after Windows cleanup");
        return ResourceCounters.snapshot();
    }

    /** Exercises the requested placement and validates balanced SDK and OS resource accounting. */
    static void run(String dllSha256, Path workload, String placement, int iterations, boolean nativeImage) throws Exception {
        require(iterations > 0, "Expected at least one lifecycle repetition");
        workload = workload.toRealPath();
        var options = ClientOptions.defaults();
        var request = request(workload, placement);
        try (var client = Mxc.create(options); var observer = new HandleObserver(workload)) {
            WindowsPerformanceProbe.verifyRuntime(client.runtimeInfo(), dllSha256, nativeImage);
            var sdk = MxcDev.attach(client);
            for (int warmup = 0; warmup < WARMUPS; warmup++) {
                race(sdk, request, placement, options.streamBufferBytes());
                quiescent();
            }
            System.gc();
            var before = quiescent();
            long beforeHandles = observer.count();
            System.out.println("WARMUP");
            for (int index = 0; index < iterations; index++) {
                long[] result = race(sdk, request, placement, options.streamBufferBytes());
                quiescent();
                System.out.println("CLEANUP " + result[0] + " " + result[1]);
            }
            require(client.closeAsync().toCompletableFuture().get(LIMIT.toSeconds(), TimeUnit.SECONDS).succeeded(),
                    "Client resources remained live after close");
            System.gc();
            var after = quiescent();
            long handles = observer.quiescentCount(beforeHandles);
            long acquired = after.handlesAcquired() - before.handlesAcquired();
            long released = after.handlesReleased() - before.handlesReleased();
            require(acquired == iterations && acquired == released
                            && after.descriptorsAcquired() - before.descriptorsAcquired()
                                    == after.descriptorsReleased() - before.descriptorsReleased(),
                    "SDK acquired and released different numbers of handles or descriptors: " + after);
            System.out.println("QUIESCENT " + beforeHandles + " " + handles + " " + acquired + " " + released);
        }
    }
}
