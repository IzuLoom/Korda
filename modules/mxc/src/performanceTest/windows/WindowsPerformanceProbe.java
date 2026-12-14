import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.RuntimeInfo;
import io.github.izuloom.korda.mxc.TerminationReason;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Measures verified ProcessContainer workloads through one installed Windows SDK. */
public final class WindowsPerformanceProbe {
    private static final int MAX_INPUT_BYTES = 16 * 1024 * 1024;
    private static final long READY_SECONDS = 15;
    private static final long WAVE_NANOS = TimeUnit.SECONDS.toNanos(75);
    private static final byte[] EMPTY = new byte[0];

    /** Prevents construction of the standalone benchmark program. */
    private WindowsPerformanceProbe() {}

    /** Verifies the runtime and runs the selected workload waves or confirms missing backend support. */
    public static void main(String[] args) throws Exception {
        boolean unavailable = args.length == 4 && args[2].equals("unavailable");
        if ((!unavailable && args.length != 7) || !args[0].matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(
                    "Expected DLL digest and request path, followed by input bytes, width, warmups and iterations"
                            + " or 'unavailable', then execution mode");
        }
        String mode = args[args.length - 1];
        boolean nativeImage = switch (mode) {
            case "jvm" -> false;
            case "native-image" -> true;
            default -> throw new IllegalArgumentException("Unknown execution mode " + mode);
        };
        Path document = Path.of(args[1]);
        ExactRequest request = ExactRequest.of(Files.readString(document));
        var root = (JsonValue.ObjectValue) JsonValue.parse(request.json());
        if (!new JsonValue.StringValue("processcontainer").equals(root.values().get("containment"))) {
            throw new IllegalArgumentException("Expected an explicit ProcessContainer request");
        }
        if (unavailable) {
            try (var client = Mxc.create()) {
                verifyRuntime(client.runtimeInfo(), args[0], nativeImage);
                verifyUnavailable(MxcDev.attach(client), request);
            }
            System.out.println("BACKEND_UNAVAILABLE");
            return;
        }
        int size = boundedInt(args[2], 0, MAX_INPUT_BYTES, "input bytes");
        int width = boundedInt(args[3], 1, 4096, "concurrency width");
        int warmups = boundedInt(args[4], 0, Integer.MAX_VALUE, "warmups");
        int iterations = boundedInt(args[5], 1, Integer.MAX_VALUE, "iterations");
        int waves = Math.addExact(warmups, iterations);
        byte[] input = new byte[size];
        for (int i = 0; i < size; i++) input[i] = (byte) i;
        byte[] stderr = document.getFileName().toString().startsWith("dual") ? input : EMPTY;
        var capture = CaptureOptions.defaults()
                .withMaxStdoutBytes(input.length).withMaxStderrBytes(stderr.length).withInput(input);
        var clientOptions = ClientOptions.builder().maxActiveProcesses(width).build();
        try (var client = Mxc.create(clientOptions)) {
            verifyRuntime(client.runtimeInfo(), args[0], nativeImage);
            var sdk = MxcDev.attach(client);
            var workers = Executors.newFixedThreadPool(width,
                    Thread.ofPlatform().daemon().name("windows-performance-", 0).factory());
            try {
                for (int i = 0; i < waves; i++) {
                    long elapsed = wave(workers, width, sdk, request, capture, input, stderr);
                    if (i < warmups) {
                        System.out.println("WARMUP");
                    } else {
                        System.out.println("SAMPLE " + elapsed + " " + (long) width * input.length
                                + " " + (long) width * stderr.length);
                    }
                }
            } finally {
                workers.shutdownNow();
            }
        }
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
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException("Invalid " + name + " " + value);
        }
        return parsed;
    }

    /** Confirms the execution mode and compares the installed DLL to the C reference's input. */
    private static void verifyRuntime(RuntimeInfo runtime, String expectedDigest, boolean nativeImage) throws Exception {
        if (!runtime.runtimeId().equals("windows-x86_64") || runtime.nativeImage() != nativeImage) {
            throw new AssertionError("Unexpected runtime or execution mode " + runtime.runtimeId());
        }
        var digest = MessageDigest.getInstance("SHA-256");
        try (var library = Files.newInputStream(runtime.libraryPath())) {
            byte[] block = new byte[65536];
            for (int size; (size = library.read(block)) != -1;) digest.update(block, 0, size);
        }
        if (!expectedDigest.equals(HexFormat.of().formatHex(digest.digest()))) {
            throw new AssertionError("The installed Windows SDK loaded a different DLL");
        }
    }

    /** Releases all workers together and bounds the whole wave from admission to verified completion. */
    private static long wave(ExecutorService workers, int width, MxcDev sdk, ExactRequest request,
                             CaptureOptions capture, byte[] stdout, byte[] stderr) throws Exception {
        var ready = new CountDownLatch(width);
        var start = new CountDownLatch(1);
        var completions = new ExecutorCompletionService<Void>(workers);
        var pending = new ArrayList<Future<Void>>(width);
        var options = JsonOptions.defaults();
        try {
            for (int i = 0; i < width; i++) {
                pending.add(completions.submit(() -> {
                    ready.countDown();
                    if (!start.await(2 * READY_SECONDS, TimeUnit.SECONDS)) {
                        throw new TimeoutException("The ProcessContainer wave did not start");
                    }
                    verifyResult(sdk.run(request, options, capture), stdout, stderr);
                    return null;
                }));
            }
            if (!ready.await(READY_SECONDS, TimeUnit.SECONDS)) {
                throw new TimeoutException("ProcessContainer workers did not reach the starting gate");
            }
            long started = System.nanoTime();
            start.countDown();
            for (int i = 0; i < width; i++) {
                var complete = completions.poll(WAVE_NANOS - (System.nanoTime() - started), TimeUnit.NANOSECONDS);
                if (complete == null) throw new TimeoutException("The ProcessContainer wave did not finish");
                complete.get();
            }
            long elapsed = System.nanoTime() - started;
            if (elapsed <= 0) throw new AssertionError("Invalid ProcessContainer wave duration");
            return elapsed;
        } finally {
            for (var operation : pending) {
                if (!operation.isDone()) operation.cancel(true);
            }
        }
    }

    /** Checks natural exit and every output byte before accepting a workload result. */
    private static void verifyResult(ExecutionResult result, byte[] stdout, byte[] stderr) {
        var outcome = result.outcome();
        if (outcome.exitCode() != 0 || outcome.timedOut() || outcome.reason() != TerminationReason.EXITED) {
            throw new AssertionError("ProcessContainer did not exit normally with code zero: " + outcome);
        }
        if (result.stdoutTruncated() || result.stderrTruncated()) {
            throw new AssertionError("ProcessContainer truncated its captured output");
        }
        verifyStream("stdout", result.stdout(), stdout);
        verifyStream("stderr", result.stderr(), stderr);
    }

    /** Reports the first difference in a stream without dumping payloads. */
    private static void verifyStream(String stream, byte[] actual, byte[] expected) {
        int difference = Arrays.mismatch(actual, expected);
        if (difference != -1) {
            throw new AssertionError(stream + " differs at byte " + difference + " with " + actual.length
                    + " actual and " + expected.length + " expected bytes");
        }
    }
}
