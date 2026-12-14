import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.config.*;
import io.github.izuloom.korda.mxc.dev.*;
import io.github.izuloom.korda.mxc.internal.io.MacPipeTest;
import io.github.izuloom.korda.mxc.internal.process.MacExitPollTest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/** Exercises the packaged macOS SDK against native Seatbelt observations. */
public final class Seatbelt {
    /** Prevents construction of the standalone macOS consumer fixture. */
    private Seatbelt() {}

    /** Fails when the Seatbelt result differs from the expected contract. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /** Builds a test request with a fixed execution deadline. */
    private static ContainerRequest request(String command) {
        return ContainerRequest.builder(command).timeoutMillis(10_000).build();
    }

    /** Prints the workload outcome and both stream digests for native comparison. */
    private static void observe(String name, WaitResult outcome, byte[] stdout, byte[] stderr) throws Exception {
        var hash = MessageDigest.getInstance("SHA-256");
        System.out.printf("%s %d %b %s %s%n", name, outcome.exitCode(), outcome.timedOut(),
                HexFormat.of().formatHex(hash.digest(stdout)), HexFormat.of().formatHex(hash.digest(stderr)));
    }

    /** Converts a captured SDK result to the shared native observation format. */
    private static void observe(String name, ExecutionResult result) throws Exception {
        observe(name, result.outcome(), result.stdout(), result.stderr());
    }

    /** Verifies the packaged macOS runtime and exercises the supported Seatbelt scenarios. */
    public static void main(String[] args) throws Exception {
        try (var client = Mxc.create()) {
            require(client.runtimeInfo().runtimeId().equals("macos-aarch64"), "Expected packaged macOS runtime");
            System.out.println("library " + client.runtimeInfo().libraryPath());
            var backend = new BackendId("seatbelt");
            var support = client.platformSupport();
            require(support.supported() && support.availableMethods().contains(backend)
                    && client.availableBackends().stream().anyMatch(value -> value.backend().equals(backend)),
                    "Seatbelt must be available through both public discovery methods");
            MacExitPollTest.verify();
            MacPipeTest.verify(client);
            var dev = MxcDev.attach(client);
            var exact = ExactRequest.of("""
                    {"version":"1.0.0","containment":"seatbelt","process":{
                    "commandLine":"/bin/sh -c 'echo out; echo err >&2; exit 7'","timeout":10000}}
                    """);
            observe("separate", dev.run(exact, JsonOptions.defaults(), CaptureOptions.defaults()));
            byte[] input = new byte[131072];
            for (int i = 0; i < input.length; i++) input[i] = (byte) i;
            observe("binary", client.run(request("/bin/cat"), CaptureOptions.defaults().withInput(input)));
            try (var pty = client.spawnPty(request("/bin/stty -echo; /bin/stty size; read line; /bin/stty size"),
                                           new PtySize(80, 24))) {
                require(pty.stderr().isEmpty(), "PTY output should be merged");
                var output = pty.stdout().orElseThrow();
                byte[] initial = "24 80\r\n".getBytes(StandardCharsets.US_ASCII);
                require(Arrays.equals(output.readNBytes(initial.length), initial), "Initial terminal size");
                pty.resize(new PtySize(92, 37));
                try (var stdin = pty.stdin().orElseThrow()) {
                    stdin.write("x\n".getBytes(StandardCharsets.US_ASCII));
                }
                var transcript = new java.io.ByteArrayOutputStream();
                transcript.write(initial);
                output.transferTo(transcript);
                observe("pty", pty.waitFor(), transcript.toByteArray(), new byte[0]);
            }
            var timed = client.run(ContainerRequest.builder("/bin/sleep 10").timeoutMillis(200).build());
            require(timed.outcome().reason() == TerminationReason.EXECUTION_TIMEOUT, "Native timeout mapping");
            observe("timeout", timed);

            var marker = List.of(Path.of(args[0]));
            var read = request(args[1]).toBuilder();
            observe("read-allowed", client.run(read.filesystem(FilesystemPolicy.builder().readonlyPaths(marker).build()).build()));
            observe("read-denied", client.run(read.filesystem(FilesystemPolicy.builder().deniedPaths(marker).build()).build()));

            // The same valid Linux selection is refused locally by Stable and Dev.
            var linux = request("/usr/bin/true").toBuilder().containment(Containment.bubblewrap()).build();
            for (boolean useDev : new boolean[]{false, true}) {
                try {
                    if (useDev) dev.run(ExactRequest.from(linux), JsonOptions.defaults(), CaptureOptions.defaults());
                    else client.run(linux);
                    throw new AssertionError("Linux containment executed on macOS");
                } catch (MxcException expected) {
                    require(expected.code() == ErrorCode.UNSUPPORTED_CONTAINMENT && expected.nativeDetail().isEmpty(),
                            "Expected local refusal before native dispatch");
                }
            }
        }
    }
}
