import io.github.izuloom.korda.mxc.BackendCapability;
import io.github.izuloom.korda.mxc.BackendId;
import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.ConsentDecision;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.IsolationTier;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.PtySize;
import io.github.izuloom.korda.mxc.TerminationReason;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.Containment;
import io.github.izuloom.korda.mxc.config.FilesystemPolicy;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

public final class ProcessContainer {
    private static final String WORKLOAD = "mxc workload.exe";

    private ProcessContainer() {}

    @FunctionalInterface
    private interface Execution {
        void run() throws InterruptedException;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void observe(String name, ExecutionResult result) throws Exception {
        var sha = MessageDigest.getInstance("SHA-256");
        var hex = HexFormat.of();
        System.out.printf("%s %d %b %s %s%n", name, result.outcome().exitCode(), result.outcome().timedOut(),
                hex.formatHex(sha.digest(result.stdout())), hex.formatHex(sha.digest(result.stderr())));
    }

    private static void refusal(String name, ErrorCode code, Execution attempt) throws InterruptedException {
        try {
            attempt.run();
            throw new AssertionError("Unexpected successful execution: " + name);
        } catch (MxcException expected) {
            require(expected.code() == code, "Unexpected error code for " + name + ": " + expected);
            if (name.equals("foreign-backend")) {
                require(expected.nativeDetail().isEmpty(), "Foreign backends must be refused before native dispatch");
            }
            System.out.println(name + " " + expected.code());
        }
    }

    private static ContainerRequest request(Path fixtures, String name) throws Exception {
        var workload = fixtures.resolve(WORKLOAD);
        var marker = fixtures.resolve("policy marker 界.bin");
        var filesystem = FilesystemPolicy.builder().readonlyPaths(List.of(workload));
        if (name.equals("read-allowed")) filesystem.readonlyPaths(List.of(workload, marker));
        if (name.equals("read-denied")) filesystem.deniedPaths(List.of(marker));
        return ContainerRequest.builder(Files.readString(fixtures.resolve(name + ".command")))
                .filesystem(filesystem.build()).timeoutMillis(name.equals("timeout") ? 500 : 10_000).build();
    }

    public static void main(String[] args) throws Exception {
        Path fixtures = Path.of(args[0]);
        var selectedCases = Arrays.asList(args).subList(1, args.length);
        try (var client = Mxc.create()) {
            require(client.runtimeInfo().runtimeId().equals("windows-x86_64"), "Expected packaged Windows runtime");
            System.out.println("library " + client.runtimeInfo().libraryPath());
            var support = client.platformSupport();
            System.out.printf("support %b %s%n", support.supported(), String.join(",",
                    support.availableMethods().stream().map(BackendId::wireName).sorted().toList()));
            for (var backend : client.availableBackends()) {
                System.out.printf("backend %s %s %s%n", backend.backend().wireName(),
                        backend.tier().map(IsolationTier::wireName).orElse("-"),
                        String.join(",", backend.capabilities().stream().map(BackendCapability::wireName)
                                .sorted().toList()));
            }
            var telemetry = client.telemetry();
            var consent = telemetry.consent();
            var policy = telemetry.policy();
            var snapshot = telemetry.consentStatus();
            require(consent == snapshot.effectiveState() && policy == snapshot.policy(),
                    "Telemetry reads did not match the effective state and administrative policy");
            var presentations = new AtomicInteger();
            var action = telemetry.requestConsent(prompt -> {
                require(prompt.locale().equals("en-US") && !prompt.title().text().isBlank(), "Native presenter prompt");
                presentations.incrementAndGet();
                return ConsentDecision.DISMISSED;
            }, Optional.of("en-US"));
            require(snapshot.equals(action.status()), "Dismissed telemetry consent changed its state");
            System.out.printf("telemetry %s %s %b %s %d%n", consent.wireName(), policy.wireName(),
                    telemetry.needsConsentPrompt(), action.result().wireName(), presentations.get());
            var foreign = request(fixtures, "separate").toBuilder().containment(Containment.bubblewrap()).build();
            var dev = MxcDev.attach(client);
            refusal("foreign-backend", ErrorCode.UNSUPPORTED_CONTAINMENT, () -> client.run(foreign));
            var explicit = ExactRequest.of(Files.readString(fixtures.resolve("separate.json")));
            for (String name : selectedCases) {
                switch (name) {
                    case "backend-unavailable" -> refusal(name, ErrorCode.BACKEND_UNAVAILABLE,
                            () -> dev.run(explicit, JsonOptions.defaults(), CaptureOptions.defaults()));
                    case "pty-unsupported" -> {
                        var spec = request(fixtures, "separate");
                        refusal(name, ErrorCode.UNSUPPORTED_CONTAINMENT, () -> {
                            try (var process = client.spawnPty(spec, new PtySize(80, 24))) {
                                throw new AssertionError("Unexpected ProcessContainer PTY: " + process);
                            }
                        });
                    }
                    case "separate" -> observe(name,
                            dev.run(explicit, JsonOptions.defaults(), CaptureOptions.defaults()));
                    case "binary" -> {
                        byte[] input = new byte[131072];
                        for (int i = 0; i < input.length; i++) input[i] = (byte) i;
                        observe(name, client.run(request(fixtures, name), CaptureOptions.defaults().withInput(input)));
                    }
                    case "timeout", "timeout-exact" -> {
                        var result = name.equals("timeout")
                                ? client.run(request(fixtures, name))
                                : dev.run(ExactRequest.of(Files.readString(fixtures.resolve(name + ".json"))),
                                        JsonOptions.defaults(), CaptureOptions.defaults());
                        require(result.outcome().reason() == TerminationReason.EXECUTION_TIMEOUT,
                                "Expected execution timeout for " + name + ", received " + result.outcome().reason()
                                        + ", exit " + result.outcome().exitCode());
                        observe(name, result);
                    }
                    case "read-allowed", "read-denied" -> observe(name, client.run(request(fixtures, name)));
                    default -> throw new IllegalArgumentException("Unexpected ProcessContainer case: " + name);
                }
            }
            if (selectedCases.contains("separate")) {
                WindowsDeadline.verify(client, fixtures.resolve(WORKLOAD));
            }
        }
    }
}
