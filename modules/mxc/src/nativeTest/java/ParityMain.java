package acceptance.parity;

import static acceptance.parity.Observations.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.FilesystemPolicy;
import io.github.izuloom.korda.mxc.config.LifecyclePolicy;
import io.github.izuloom.korda.mxc.dev.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Genuine SDK cases with exact request documents retained for independent upstream replay. */
public final class ParityMain {
    private final PolicyCorpus corpus;
    private final Path output;
    private final List<Map<String, Object>> observations = new ArrayList<>();
    private final Map<String, Object> report = new LinkedHashMap<>();
    private final int streamBufferBytes = Math.max(262144,
            4 * Integer.parseInt(System.getenv().getOrDefault("MXC_TEST_PIPE_CAPACITY", "65536")));
    private final int shortPtyBytes = streamBufferBytes / 2;

    /** Prepares the selected backend corpus and initializes its parity report. */
    private ParityMain(Path output, Path workload, String backend) throws Exception {
        this.output = output;
        String scratch = System.getenv("MXC_PARITY_SANDBOX");
        corpus = new PolicyCorpus(scratch == null ? output.resolve("sandbox") : Path.of(scratch), workload, backend);
        report.put("backend", backend);
        report.put("policy", "explicit filesystem grants; native default-deny network; no fallback");
        report.put("cases", observations);
    }

    /** Runs the matched runtime and backend scenarios, returning the suite's exit status. */
    public static int run(String[] arguments) throws Exception {
        if (arguments.length != 4) throw new IllegalArgumentException("output workload backend expected-runtime required");
        ParityMain suite = new ParityMain(Path.of(arguments[0]).toAbsolutePath(), Path.of(arguments[1]), arguments[2]);
        try (Mxc client = Mxc.create(ClientOptions.builder().streamBufferBytes(suite.streamBufferBytes)
                .drainTimeout(Duration.ofSeconds(10)).build())) {
            RuntimeInfo runtime = client.runtimeInfo();
            require(runtime.runtimeId().equals(arguments[3]), "SDK selected the wrong runtime family");
            require(runtime.nativeVersion().equals("1.1.0")
                    && runtime.upstreamCommit().equals("c66201839d63cae2239db5e92f1f1d6076cf5181"), "Wrong engine cohort");
            suite.report.put("runtimeId", runtime.runtimeId());
            suite.report.put("libraryPath", runtime.libraryPath().toString());
            suite.report.put("nativeImage", runtime.nativeImage());
            suite.unsupported(client);
            if ("1".equals(System.getenv("MXC_PARITY_LIFECYCLE_ONLY"))) {
                suite.report.put("status", "lifecycle-only");
                return 0;
            }
            ExecutionResult baseline;
            try {
                baseline = suite.capture(client, "baseline", suite.corpus.request("/usr/bin/printf mxc-isolated-baseline"), 0);
            } catch (MxcException failure) {
                suite.report.put("status", "baseline-unavailable");
                suite.report.put("errorCode", failure.code().name());
                suite.report.put("nativeMessage", failure.nativeDetail().flatMap(NativeErrorDetail::message).orElse(""));
                suite.report.put("nativeStatus", failure.nativeDetail().map(NativeErrorDetail::status).orElse(-1));
                return 2;
            }
            if (baseline.outcome().exitCode() != 0 || !baseline.stdoutUtf8().equals("mxc-isolated-baseline")) {
                suite.report.put("status", "baseline-unavailable");
                suite.report.put("baselineStderr", baseline.stderrUtf8());
                return 2;
            }
            suite.functional(client);
            suite.report.put("status", "passed");
            require(client.closeAsync().toCompletableFuture().get(30, TimeUnit.SECONDS).nativeResourcesReleased(),
                    "Client retained native resources after the completed corpus");
            require(ProcessHandle.current().descendants().noneMatch(ProcessHandle::isAlive),
                    "A native child or helper remained alive after client physical cleanup");
            return 0;
        } finally {
            write(suite.output.resolve("java-observations.json"), suite.report);
        }
    }

    /** Runs the suite as a separate process and returns its status to the test driver. */
    public static void main(String[] arguments) throws Exception { System.exit(run(arguments)); }

    /** Saves the effective request so the native C probe can run the same input. */
    private ContainerRequest recordRequest(String name, ContainerRequest request) throws Exception {
        Path path = output.resolve("requests").resolve(name + ".json");
        Files.createDirectories(path.getParent());
        Files.writeString(path, request.toJson());
        return request;
    }

    /** Records the outcome, transfer sizes and stream digests for one workload. */
    private Map<String, Object> record(String name, WaitResult outcome, byte[] stdout, byte[] stderr,
                                       int input, String transport) throws Exception {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", name); row.put("transport", transport); row.put("inputBytes", input);
        row.put("exitCode", outcome.exitCode()); row.put("timedOut", outcome.timedOut());
        row.put("reason", outcome.reason().name());
        row.put("stdoutBytes", stdout.length); row.put("stdoutSha256", hash(stdout));
        row.put("stderrBytes", stderr.length); row.put("stderrSha256", hash(stderr));
        observations.add(row);
        return row;
    }

    /** Runs a bounded input and output capture and records the result without silent truncation. */
    private ExecutionResult capture(Mxc client, String name, ContainerRequest request, int input) throws Exception {
        CaptureOptions options = CaptureOptions.defaults().withInput(sequence(input)).withDrainTimeout(Duration.ofSeconds(10));
        ExecutionResult result = client.run(recordRequest(name, request), options);
        require(!result.stdoutTruncated() && !result.stderrTruncated(), "Parity capture silently truncated output");
        record(name, result.outcome(), result.stdout(), result.stderr(), input, "pipes");
        return result;
    }

    /** Verifies expected lifecycle refusals from unsupported runtime routes. */
    private void unsupported(Mxc client) throws Exception {
        var refusals = new ArrayList<Map<String, Object>>();
        report.put("lifecycleRefusals", refusals);
        MxcDev dev = MxcDev.attach(client);
        for (String backend : List.of("process", "bubblewrap", "lxc")) {
            for (LifecyclePhase phase : List.of(LifecyclePhase.START, LifecyclePhase.STOP, LifecyclePhase.DEPROVISION)) {
                String request = "{\"version\":\"1.1.0-alpha\",\"phase\":\"" + phase.wireName()
                        + "\",\"sandboxId\":\"" + backend + ":unregistered-parity\"}";
                for (boolean dryRun : List.of(false, true)) {
                    try {
                        dev.lifecycleJson(ExactRequest.of(request), phase, dryRun, JsonOptions.defaults());
                        throw new AssertionError("Generic local lifecycle returned fabricated success");
                    } catch (MxcException failure) {
                        require(failure.code() == ErrorCode.UNSUPPORTED_CONTAINMENT && failure.nativeDetail().isPresent(),
                                "Pinned native parser has no generic local lifecycle identifier route");
                        refusals.add(Map.of("request", request, "dryRun", dryRun,
                                "status", failure.nativeDetail().orElseThrow().status()));
                    }
                }
            }
        }
        for (String backend : List.of("iso", "microvm", "wsb", "wslc", "w365")) {
            String request = "{\"version\":\"1.1.0-alpha\",\"phase\":\"stop\",\"sandboxId\":\"" + backend + ":unparsed\"}";
            try {
                dev.lifecycleJson(ExactRequest.of(request), LifecyclePhase.STOP, false, JsonOptions.defaults());
                throw new AssertionError("Excluded remote/non-Linux lifecycle reached a native route");
            } catch (MxcException failure) {
                require(failure.code() == ErrorCode.UNSUPPORTED_CONTAINMENT && failure.nativeDetail().isEmpty(),
                        "Excluded platform must be refused before any remote or native action");
            }
        }
        report.put("excludedRemoteAndWindowsRoutes", "Java preflight refused; deliberately never invoked by native reference");
    }

    /** Exercises process results, arguments and binary stdio against the chosen backend. */
    private void functional(Mxc client) throws Exception {
        ExecutionResult exited = capture(client, "nonzero", corpus.workload("exit 7"), 0);
        require(exited.outcome().exitCode() == 7 && exited.outcome().reason() == TerminationReason.EXITED,
                "Nonzero child exit changed into an SDK failure");
        ExecutionResult arguments = capture(client, "argument-boundaries", corpus.workload("arguments '' 'alpha beta' 'αβ'"), 0);
        require(Arrays.equals(arguments.stdout(), "\0alpha beta\0αβ\0".getBytes(StandardCharsets.UTF_8)),
                "Empty, Unicode or spaced argument boundary changed");
        for (String stream : List.of("stdout", "stderr", "both")) {
            ExecutionResult binary = capture(client, "binary-" + stream, corpus.workload("emit 1048576 " + stream), 0);
            require(binary.outcome().exitCode() == 0, "Binary child failed");
            verify(binary.stdout(), stream.equals("stderr") ? 0 : 1048576);
            verify(binary.stderr(), stream.equals("stdout") ? 0 : 1048576);
        }
        ExecutionResult ping = capture(client, "ping-pong", corpus.workload("ping 65536"), 65536);
        verify(ping.stdout(), 65536); require(ping.outcome().succeeded(), "Ping-pong child failed");
        ExecutionResult duplex = capture(client, "full-duplex", corpus.workload("duplex 1048576"), 1048576);
        verify(duplex.stdout(), 1048576); verify(duplex.stderr(), 1048576);
        require(duplex.outcome().succeeded(), "Full-duplex child failed");
        ExecutionResult timeout = capture(client, "execution-timeout",
                corpus.workload("ready-sleep 12000").toBuilder().timeoutMillis(2000).build(), 0);
        require(timeout.stdoutUtf8().equals("workload started\n"), "Execution timeout fired before the child started");
        require(timeout.outcome().timedOut() && timeout.outcome().reason() == TerminationReason.EXECUTION_TIMEOUT,
                "Native execution timeout lost its independent state");
        ContainerRequest terminate = recordRequest("forced-termination", corpus.workload("termination-ready 10000"));
        try (MxcProcess process = client.spawn(terminate)) {
            var pipes = new TerminationPipes(process, false);
            try { process.waitFor(Duration.ofMillis(10)); throw new AssertionError("Observation timeout did not expire"); }
            catch (TimeoutException expected) { require(process.poll().isEmpty(), "Observation timeout killed the process"); }
            WaitResult result = process.terminate().toCompletableFuture().get(30, TimeUnit.SECONDS);
            require(result.reason() == TerminationReason.TERMINATED && !result.timedOut(), "Forced termination changed cause");
            require(result.equals(process.waitFor()) && result.equals(process.poll().orElseThrow()), "Terminal result changed");
            recordTermination("forced-termination", result, pipes);
            require(process.closeAsync().toCompletableFuture().get(30, TimeUnit.SECONDS).nativeResourcesReleased(), "Termination left a live owner");
        }
        if (corpus.backend.equals("bubblewrap")) {
            try (MxcProcess process = client.spawn(recordRequest("inherited-stdio", corpus.workload("empty")), SpawnOptions.inherited())) {
                require(process.stdin().isEmpty() && process.stdout().isEmpty() && process.stderr().isEmpty(), "Inherited stdio exposed owned pipes");
                record("inherited-stdio", process.waitFor(), new byte[0], new byte[0], 0, "inherited");
            }
        } else {
            try { client.spawn(corpus.workload("empty"), SpawnOptions.inherited()); throw new AssertionError("LXC accepted inherited stdio"); }
            catch (MxcException expected) { require(expected.code() == ErrorCode.UNSUPPORTED_CONTAINMENT
                    && expected.nativeDetail().isEmpty(), "Wrong LXC inherited-stdio refusal"); }
        }
        terminal(client);
        filesystem(client);
        containerStop();
    }

    /** Compares allowed and denied reads of a controlled fixture file. */
    private void filesystem(Mxc client) throws Exception {
        Path secret = corpus.root.resolve("policy-marker");
        Files.writeString(secret, "controlled-policy-marker");
        // A backend can mask the file with an empty object. Match its contents
        // so both a masked file and a refused open produce a nonzero exit.
        ContainerRequest allowed = corpus.request("/bin/grep -Fx controlled-policy-marker " + PolicyCorpus.quote(secret.toString()));
        require(capture(client, "filesystem-allow", allowed, 0).stdoutUtf8().equals("controlled-policy-marker\n"),
                "A working same-policy file allow control is required before denial");
        FilesystemPolicy original = allowed.filesystem().orElseThrow();
        ContainerRequest denied = allowed.toBuilder().filesystem(FilesystemPolicy.builder()
                .readonlyPaths(original.readonlyPaths().orElseThrow()).readwritePaths(original.readwritePaths().orElseThrow())
                .deniedPaths(List.of(secret)).build()).build();
        ExecutionResult failure = capture(client, "filesystem-deny", denied, 0);
        require(failure.outcome().exitCode() != 0 && !failure.stdoutUtf8().contains("controlled-policy-marker"),
                "An enforced deny must differ from the working allow control");
        require(capture(client, "filesystem-allow-after-deny", allowed, 0).stdoutUtf8().equals("controlled-policy-marker\n"),
                "Allow-after-deny must still work on the same host and backend");
    }

    /** Verifies an explicitly retained container stops and its child reports termination. */
    private void containerStop() throws Exception {
        ContainerRequest request = recordRequest("container-stop", corpus.workload("termination-ready 10000").toBuilder()
                .containerId("mxc-parity-" + UUID.randomUUID())
                .lifecycle(new LifecyclePolicy(Optional.of(true), Optional.of(false))).build());
        try (Mxc owner = Mxc.create(); MxcProcess child = owner.spawn(request)) {
            var pipes = new TerminationPipes(child, true);
            if (corpus.backend.startsWith("lxc-")) {
                try { owner.spawn(request); throw new AssertionError("Two live LXC owners claimed the same container name"); }
                catch (MxcException expected) { require(child.poll().isEmpty(), "Duplicate name failure stopped the existing owner"); }
            }
            MxcOperation<WaitResult> observer = child.waitForAsync();
            require(owner.closeAsync().toCompletableFuture().get(30, TimeUnit.SECONDS).nativeResourcesReleased(),
                    "Container stop did not confirm physical teardown");
            WaitResult result = observer.await();
            require(result.reason() == TerminationReason.CLIENT_CLOSED, "Container stop lost its client-close cause");
            recordTermination("container-stop", result, pipes);
        }
    }

    private static final String READY_OUT = "termination stdout ready\n";
    private static final String READY_ERR = "termination stderr ready\n";

    /** Holds concurrent stdout and stderr reads for a termination observation. */
    private record TerminationPipes(FutureTask<byte[]> stdout, FutureTask<byte[]> stderr) {
        /** Claims both output streams and waits for their readiness markers before termination. */
        TerminationPipes(MxcProcess process, boolean ownerClosesPipes) throws Exception {
            this(readReady(process.stdout().orElseThrow(), READY_OUT, ownerClosesPipes),
                    readReady(process.stderr().orElseThrow(), READY_ERR, ownerClosesPipes));
        }

        /** Verifies the initial readiness marker and drains the remaining output on a separate task. */
        private static FutureTask<byte[]> readReady(InputStream stream, String marker, boolean ownerClosesPipes)
                throws Exception {
            byte[] expected = marker.getBytes(StandardCharsets.US_ASCII);
            byte[] actual = stream.readNBytes(expected.length);
            require(Arrays.equals(actual, expected), "Child did not acknowledge its termination pipe: " + marker.strip());
            var drain = new FutureTask<byte[]>(() -> {
                var bytes = new ByteArrayOutputStream();
                bytes.writeBytes(actual);
                try {
                    stream.transferTo(bytes);
                } catch (IOException failure) {
                    // Explicit client close releases claimed pipes. Natural terminate must drain to EOF.
                    if (!ownerClosesPipes || !"Output endpoint is closed".equals(failure.getMessage())) throw failure;
                }
                return bytes.toByteArray();
            });
            Thread.startVirtualThread(drain);
            return drain;
        }
    }

    /** Collects both bounded output observations and records the termination outcome. */
    private void recordTermination(String name, WaitResult result, TerminationPipes pipes) throws Exception {
        byte[] stdout = pipes.stdout().get(30, TimeUnit.SECONDS);
        byte[] stderr = pipes.stderr().get(30, TimeUnit.SECONDS);
        var row = record(name, result, stdout, stderr, 0, "pipes");
        row.put("killAfterOutput", Map.of("stdout", READY_OUT, "stderr", READY_ERR));
        row.put("stderrSample", new String(stderr, 0, Math.min(stderr.length, 256), StandardCharsets.UTF_8));
    }

    /** Verifies the PTY payload, accounting for platform terminal newline translation. */
    private void verifyTerminalSequence(byte[] actual, int size) {
        if (corpus.backend.equals("bubblewrap") || actual.length == size) {
            verify(actual, size);
            return;
        }
        // lxc-attach can retain ONLCR on an outer terminal after the child sets
        // its own slave to raw mode. The native reference must match the complete
        // observed length and digest, including each inserted carriage return.
        int read = 0;
        for (int index = 0; index < size; index++) {
            byte expected = (byte) index;
            if (expected == '\n') {
                require(read < actual.length && actual[read++] == '\r', "Invalid terminal newline expansion");
            }
            require(read < actual.length && actual[read++] == expected, "Lost or reordered terminal byte");
        }
        require(read == actual.length, "Unexpected trailing terminal output");
    }

    /** Exercises PTY output, resizing and terminal cleanup for the selected backend. */
    private void terminal(Mxc client) throws Exception {
        try (MxcPtyProcess process = client.spawnPty(recordRequest("pty-exit-before-reader", corpus.workload("pty-large " + shortPtyBytes)), PtySize.defaults())) {
            InputStream reader = process.stdout().orElseThrow();
            Thread.sleep(1500);
            WaitResult exited = process.waitFor(Duration.ofSeconds(5));
            require(exited.succeeded(), "Short PTY child must exit before its delayed Java reader starts");
            byte[] data = reader.readAllBytes(); verifyTerminalSequence(data, shortPtyBytes);
            record("pty-exit-before-reader", exited, data, new byte[0], 0, "pty").put("readDelayMillis", 1500);
        }
        int pressureBytes = 4 * streamBufferBytes;
        try (MxcPtyProcess process = client.spawnPty(recordRequest("pty-large-delayed", corpus.workload("pty-large " + pressureBytes)), PtySize.defaults())) {
            require(process.stderr().isEmpty(), "PTY exposed separate stderr");
            InputStream reader = process.stdout().orElseThrow();
            Thread.sleep(1500); // Exceeds the upstream bridge's historical one-second close grace.
            byte[] data = reader.readAllBytes();
            verifyTerminalSequence(data, pressureBytes);
            WaitResult result = process.waitFor(Duration.ofSeconds(20));
            require(result.succeeded(), "Large delayed PTY output failed");
            record("pty-large-delayed", result, data, new byte[0], 0, "pty").put("readDelayMillis", 1500);
        }
        try (MxcPtyProcess process = client.spawnPty(recordRequest("pty-resize", corpus.workload("pty-size")), PtySize.defaults())) {
            InputStream reader = process.stdout().orElseThrow();
            byte[] first = line(reader);
            require(new String(first, StandardCharsets.UTF_8).strip().equals("24 80"), "Wrong default PTY dimensions");
            process.resize(new PtySize(120, 40));
            require(process.size().equals(new PtySize(120, 40)), "PTY size cache missed resize");
            byte[] input = "go\n".getBytes(StandardCharsets.UTF_8);
            process.stdin().orElseThrow().write(input); process.stdin().orElseThrow().flush();
            byte[] rest = reader.readAllBytes();
            byte[] outputBytes = new byte[first.length + rest.length];
            System.arraycopy(first, 0, outputBytes, 0, first.length); System.arraycopy(rest, 0, outputBytes, first.length, rest.length);
            String text = new String(outputBytes, StandardCharsets.UTF_8);
            require(text.contains("40 120") && text.contains("merged-stderr"), "Resize/merged PTY output was lost");
            var row = record("pty-resize", process.waitFor(), outputBytes, new byte[0], input.length, "pty");
            row.put("resize", List.of(40, 120)); row.put("inputBase64", Base64.getEncoder().encodeToString(input));
        }
        try (MxcPtyProcess process = client.spawnPty(recordRequest("pty-raw", corpus.workload("pty-raw 1024")), PtySize.defaults())) {
            InputStream reader = process.stdout().orElseThrow();
            byte[] ready = line(reader);
            String prefix = new String(ready, StandardCharsets.US_ASCII);
            require(prefix.equals("READY\n") || prefix.equals("READY\r\n"), "Raw terminal readiness changed");
            byte[] input = sequence(1024);
            process.stdin().orElseThrow().write(input); process.stdin().orElseThrow().flush();
            byte[] data = reader.readAllBytes(); verifyTerminalSequence(data, 1024);
            byte[] combined = new byte[ready.length + data.length];
            System.arraycopy(ready, 0, combined, 0, ready.length); System.arraycopy(data, 0, combined, ready.length, data.length);
            var row = record("pty-raw", process.waitFor(), combined, new byte[0], input.length, "pty");
            row.put("inputBase64", Base64.getEncoder().encodeToString(input)); row.put("waitPrefix", prefix);
        }
        try (MxcPtyProcess process = client.spawnPty(recordRequest("pty-canonical", corpus.workload("pty-canonical")), PtySize.defaults())) {
            InputStream reader = process.stdout().orElseThrow();
            byte[] input = "hello\n\004".getBytes(StandardCharsets.UTF_8);
            process.stdin().orElseThrow().write(input); process.stdin().orElseThrow().flush();
            byte[] data = reader.readAllBytes();
            require(new String(data, StandardCharsets.UTF_8).contains("VEOF"), "Canonical VEOF was not observed");
            var row = record("pty-canonical", process.waitFor(), data, new byte[0], input.length, "pty");
            row.put("inputBase64", Base64.getEncoder().encodeToString(input));
        }
    }

    /** Reads one bounded PTY control line, rejecting premature EOF. */
    private static byte[] line(InputStream input) throws Exception {
        var result = new java.io.ByteArrayOutputStream();
        for (int value; (value = input.read()) != -1;) {
            result.write(value);
            if (value == '\n') return result.toByteArray();
            require(result.size() < 256, "Unexpected PTY control line");
        }
        throw new AssertionError("PTY control output ended prematurely");
    }
}
