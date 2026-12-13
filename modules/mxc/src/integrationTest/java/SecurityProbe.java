package acceptance.security;

import acceptance.parity.PolicyCorpus;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.FilesystemPolicy;
import io.github.izuloom.korda.mxc.config.Environment;
import io.github.izuloom.korda.mxc.config.EnvironmentEntry;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/** Exercises the public SDK against a disposable marker and a deliberately unavailable backend. */
public final class SecurityProbe {
    static final String MARKER = "korda-mxc-public-security-control";

    /** Prevents construction of the standalone security fixture. */
    private SecurityProbe() {}

    /** Fails the fixture when an observed security behavior differs from the expected result. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /**
     * Recognizes the native diagnostic used to report missing LXC tools without accepting unrelated
     * failures.
     */
    private static boolean missingTools(int status, String message) {
        return status == 12 && message.contains("LXC runtime is not available")
                && message.contains("lxc-ls --version");
    }

    /** Requires the control workload to read the exact allowed marker and exit successfully. */
    private static void allowed(Mxc client, ContainerRequest request) throws Exception {
        ExecutionResult result = client.run(request);
        require(result.outcome().succeeded() && result.stdoutUtf8().equals(MARKER + "\n"),
                "The allowed workload must read the exact public marker");
    }

    /** Executes valid and invalid schema fixtures and verifies their typed results. */
    private static void schema(Mxc client, Path file) throws Exception {
        var dev = MxcDev.attach(client);
        var request = ExactRequest.of(Files.readString(file));
        if (file.getFileName().toString().endsWith("-control.json")) {
            var result = dev.run(request, JsonOptions.defaults(), CaptureOptions.defaults());
            require(result.outcome().succeeded() && result.stdoutUtf8().equals(MARKER + "\n"),
                    "Unmodified versioned request failed: " + file.getFileName());
        } else {
            try {
                dev.run(request, JsonOptions.defaults(), CaptureOptions.defaults());
                throw new AssertionError("Unsupported Linux UI reached execution: " + file.getFileName());
            } catch (MxcException failure) {
                require(failure.code() == ErrorCode.POLICY_VALIDATION && failure.nativeDetail().isEmpty(),
                        "Expected local UI refusal: " + file.getFileName() + " " + failure.code());
            }
        }
        System.out.println("SCHEMA_VERIFIED " + file.getFileName());
    }

    /** Verifies that the replacement environment hides parent variables and exposes explicit input. */
    private static void environment(Mxc client, PolicyCorpus corpus) throws Exception {
        String variable = "MXC_SECURITY_PUBLIC_PARENT";
        require(MARKER.equals(System.getenv(variable)), "Parent environment control is absent");
        var inspect = corpus.request("/usr/bin/printenv " + variable);
        var hidden = client.run(inspect);
        require(hidden.outcome().exitCode() == 1 && hidden.stdout().length == 0, "Unexpected ambient environment inheritance");
        var explicit = inspect.toBuilder().environment(Environment.replace(List.of(new EnvironmentEntry(variable, MARKER)))).build();
        allowed(client, explicit);
        System.out.println("ENVIRONMENT_VERIFIED");
    }

    /**
     * Checks whether a controlled parent descriptor is inherited by the backend and records the
     * observation.
     */
    private static void descriptor(Mxc client, PolicyCorpus corpus, Path marker, int descriptor, Path evidence) throws Exception {
        require(Files.isSameFile(marker, Path.of("/proc/self/fd/" + descriptor)), "Parent descriptor control is absent");
        // Observe only the disposable marker's identity. A reused descriptor
        // for some other file is a normal outcome and is never read.
        var request = corpus.request("/usr/bin/test /proc/self/fd/" + descriptor + " -ef " + PolicyCorpus.quote(marker.toString()));
        Files.writeString(evidence.resolve("descriptor.json"), request.toJson());
        for (boolean closeOnExec : new boolean[] {false, true}) {
            if (closeOnExec) io.github.izuloom.korda.mxc.internal.io.DescriptorControl.closeOnExec(descriptor);
            String flags = Files.readAllLines(Path.of("/proc/self/fdinfo/" + descriptor)).stream()
                    .filter(line -> line.startsWith("flags:")).findFirst().orElseThrow().substring(6).strip();
            require(((Long.parseLong(flags, 8) & 02000000) != 0) == closeOnExec, "Parent close-on-exec state differs");
            var observation = client.run(request);
            int exit = observation.outcome().exitCode();
            require(!observation.outcome().timedOut() && observation.stderr().length == 0
                    && (exit == 1 || (!closeOnExec && exit == 0)), "Unexpected child descriptor identity exit " + exit);
            System.out.println("CALLER_DESCRIPTOR " + closeOnExec + " " + exit);
        }
        System.out.println("DESCRIPTOR_VERIFIED");
    }

    /** Selects and runs one sandbox policy, schema or packaged runtime validation scenario. */
    public static void main(String[] args) throws Exception {
        if (args[0].equals("external") || args[0].equals("external-writable")) {
            Path root = Path.of(args[1]);
            try (var client = Mxc.create(ClientOptions.builder().runtimeDirectory(root).build())) {
                require(args[0].equals("external") && client.runtimeInfo().libraryPath().equals(root.resolve("native/libmxc_ffi.so")),
                        "Expected verified in-place external runtime");
            } catch (MxcException failure) {
                require(args[0].equals("external-writable") && failure.code() == ErrorCode.RUNTIME_MISMATCH,
                        "Unexpected external runtime result: " + failure.code());
            }
            System.out.println("EXTERNAL_VERIFIED " + args[0]);
            return;
        }
        if (args[0].equals("schema")) {
            try (var client = Mxc.create()) { schema(client, Path.of(args[1])); }
            return;
        }
        if (args[0].equals("exact")) {
            try (var client = Mxc.create()) {
                var dev = MxcDev.attach(client);
                var result = dev.run(ExactRequest.of(Files.readString(Path.of(args[1]))),
                        JsonOptions.defaults(), CaptureOptions.defaults());
                require(!result.outcome().timedOut(), "Isolated test workload exceeded its bounded session");
                byte[] bytes = result.stdout();
                String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                System.out.println("EXACT_STDOUT " + bytes.length + " " + sha256);
                System.out.println("EXACT_RESULT " + result.outcome().exitCode() + " " + result.stdoutUtf8().strip());
            } catch (MxcException failure) {
                var detail = failure.nativeDetail().orElseThrow(() -> failure);
                System.out.println("EXACT_SETUP " + detail.status() + " " + detail.message().orElse("").replace('\n', ' '));
            }
            return;
        }
        if (args[0].equals("pristine")) {
            try (var client = Mxc.create()) {
                var runtime = client.runtimeInfo();
                require(runtime.nativeVersion().equals("1.1.0") && runtime.nativeImage() == args[1].equals("native-image"),
                        "Genuine runtime identity differs from the expected mode or engine");
            }
            System.out.println("PRISTINE_RUNTIME_VERIFIED");
            return;
        }
        if (args[0].equals("classifier")) {
            require(!missingTools(Integer.parseInt(args[1]), args[2]) && !missingTools(12, args[2]),
                    "Unrelated native error misclassified as missing LXC tools");
            System.out.println("REFUSAL_CLASSIFIER_VERIFIED");
            return;
        }
        if (args[0].equals("damaged")) {
            try (var client = Mxc.create()) {
                throw new AssertionError("Damaged runtime loaded: " + client.runtimeInfo().runtimeId());
            } catch (MxcException failure) {
                require(failure.code() == ErrorCode.RUNTIME_MISMATCH, "Unexpected loader result: " + failure.code());
            }
            System.out.println("DAMAGED_RUNTIME_REJECTED");
            return;
        }
        var corpus = new PolicyCorpus(Path.of(args[1]), Path.of(args[2]), args[3]);
        Path evidence = Path.of(args[4]);
        Path marker = corpus.root.resolve("marker.txt");
        Path sentinel = corpus.root.resolve("touched-by-workload");
        ContainerRequest touch = corpus.request("/usr/bin/touch " + PolicyCorpus.quote(sentinel.toString()));
        var allow = corpus.request("/usr/bin/grep -Fx " + MARKER + " " + PolicyCorpus.quote(marker.toString()));
        var fs = allow.filesystem().orElseThrow();
        var denied = new FilesystemPolicy(fs.readonlyPaths(), fs.readwritePaths(), Optional.of(List.of(marker)));
        var deny = allow.toBuilder().filesystem(denied).build();
        if (args[0].equals("prepare")) {
            Files.writeString(evidence.resolve("allow.json"), allow.toJson());
            Files.writeString(evidence.resolve("deny.json"), deny.toJson());
            System.out.println("CORPUS_PREPARED");
            return;
        }
        try (var client = Mxc.create()) {
            require(client.runtimeInfo().nativeImage() == args[5].equals("native-image"), "Unexpected execution mode");
            if (args[0].equals("unavailable")) {
                require(Files.readString(evidence.resolve("touch.json")).equals(touch.toJson()), "Sentinel request changed");
                Path check = corpus.root.resolve("ordinary-write-control");
                Files.writeString(check, MARKER);
                Files.delete(check);
                try {
                    ExecutionResult failed = client.run(touch);
                    String diagnostic = failed.stderrUtf8().toLowerCase(java.util.Locale.ROOT);
                    require(args[3].equals("bubblewrap") && failed.outcome().exitCode() != 0
                            && diagnostic.contains("bwrap:") && diagnostic.contains("namespace"),
                            "No confirmed backend startup refusal, exit " + failed.outcome().exitCode());
                    System.out.println("NATIVE_BACKEND_REFUSED NAMESPACE_CREATION");
                } catch (MxcException failure) {
                    var detail = failure.nativeDetail().orElseThrow();
                    String message = detail.message().orElse("");
                    boolean refused = args[3].startsWith("lxc-") && missingTools(detail.status(), message);
                    require(failure.code() == ErrorCode.BACKEND_ERROR && refused,
                            "Unrelated native error: " + failure.code() + "/" + detail.status());
                    System.out.println("NATIVE_BACKEND_REFUSED " + failure.code());
                }
                require(Files.notExists(sentinel), "Sentinel was created while the backend was unavailable");
                return;
            }
            if (args[0].equals("environment")) {
                environment(client, corpus);
                return;
            }
            if (args[0].equals("descriptor")) {
                descriptor(client, corpus, marker, Integer.parseInt(args[6]), evidence);
                return;
            }
            if (args[0].equals("sentinel-control")) {
                require(Files.notExists(sentinel), "Sentinel fixture must start absent");
                Files.writeString(evidence.resolve("touch.json"), touch.toJson());
                require(client.run(touch).outcome().succeeded() && Files.isRegularFile(sentinel), "Allowed sentinel failed");
                Files.delete(sentinel);
                System.out.println("ALLOWED_SENTINEL_VERIFIED");
                return;
            }
            require(args[0].equals("policy"), "Unknown security case");
            allowed(client, allow);
            ExecutionResult result = client.run(deny);
            int exit = result.outcome().exitCode();
            require((exit == 1 || exit == 2) && !result.outcome().timedOut() && result.stdout().length == 0,
                    "Deny failed to prevent reading the marker: " + exit);
            allowed(client, allow);
            System.out.println("ALLOW_DENY_ALLOW " + exit);
        }
    }
}
