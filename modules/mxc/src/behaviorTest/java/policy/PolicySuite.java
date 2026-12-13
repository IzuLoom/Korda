package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;
import static io.github.izuloom.korda.mxc.tests.BackendSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.config.*;
import io.github.izuloom.korda.mxc.internal.policy.ExecutionPreflight;
import io.github.izuloom.korda.mxc.internal.policy.PolicyHelpers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** Pure preflight/helper cases and same-policy actual backend allow/deny controls. */
public final class PolicySuite {
    /** Prevents construction of the standalone execution policy suite. */
    private PolicySuite() {}
    /** Verifies typed policy values and local preflight rules without running a constrained workload. */
    public static void mechanisms() throws Exception {
        // Public Stable requests use exact top-level ui, including an explicitly empty object.
        List<UiPolicy> uiPolicies = new ArrayList<>();
        uiPolicies.add(UiPolicy.defaults());
        for (boolean value : List.of(false, true)) {
            uiPolicies.add(new UiPolicy(Optional.of(value), Optional.empty(), Optional.empty()));
            uiPolicies.add(new UiPolicy(Optional.empty(), Optional.empty(), Optional.of(value)));
        }
        for (ClipboardPolicy clipboard : ClipboardPolicy.values())
            uiPolicies.add(new UiPolicy(Optional.empty(), Optional.of(clipboard), Optional.empty()));
        try (Mxc client = Mxc.create()) {
            for (UiPolicy ui : uiPolicies) {
                var request = ContainerRequest.builder("/usr/bin/printf must-not-execute").ui(ui).build();
                MxcException refusal = expect(MxcException.class, () -> client.run(request));
                check(refusal.code() == ErrorCode.POLICY_VALIDATION && refusal.nativeDetail().isEmpty(),
                        "Actual Stable typed UI presence is rejected locally before backend capability checks");
            }
        }
        for (String prefix : List.of("iso", "microvm", "wsb", "wslc", "w365")) {
            ExecutionPreflight.check((JsonValue.ObjectValue) JsonValue.parse("{\"sandboxId\":\"" + prefix + "\"}"), StdioMode.PIPE);
            assertRefusal("{\"sandboxId\":\"" + prefix + ":opaque:unparsed\"}", ErrorCode.UNSUPPORTED_CONTAINMENT);
        }
        for (String block : List.of("appContainer", "macos_sandbox", "processContainer", "seatbelt", "wslc", "hyperlight", "microvm",
                "windowsSandbox", "isolationSession", "w365Agents")) {
            assertRefusal("{\"containment\":\"bubblewrap\",\"" + block + "\":{}}", ErrorCode.UNSUPPORTED_CONTAINMENT);
        }
        assertRefusal("{\"containment\":\"hyperlight\"}", ErrorCode.UNSUPPORTED_CONTAINMENT);
        assertRefusal("{\"containment\":\"bubblewrap\",\"ui\":{}}", ErrorCode.POLICY_VALIDATION);
        assertRefusal("{\"containment\":\"lxc\",\"ui\":{}}", ErrorCode.POLICY_VALIDATION);
        ExecutionPreflight.check((JsonValue.ObjectValue) JsonValue.parse("{\"sandboxId\":\"unknown:opaque\"}"), StdioMode.PIPE);
        check(true, "Unknown opaque ID is left for the pinned native parser");
        check(expect(MxcException.class, () -> ExecutionPreflight.check((JsonValue.ObjectValue) JsonValue.parse("{\"containment\":\"lxc\"}"), StdioMode.INHERIT))
                .code() == ErrorCode.UNSUPPORTED_CONTAINMENT, "LXC inherited stdio is refused locally");
        Path root = Files.createTempDirectory("mxc-policy-helpers-");
        try {
            Path tool = Files.createDirectory(root.resolve("tool"));
            Path other = Files.createDirectory(root.resolve("other"));
            Path home = Files.createDirectory(root.resolve("home"));
            Files.createDirectories(home.resolve(".local/bin"));
            Files.createDirectories(home.resolve(".local/lib"));
            List<EnvironmentEntry> environment = List.of(new EnvironmentEntry("PATH", "/usr/bin:" + tool + ":" + tool.resolve(".") + "::" + root.resolve("missing")),
                    new EnvironmentEntry("PATH", other.toString()), new EnvironmentEntry("JAVA_HOME", other.toString()), new EnvironmentEntry("HOME", home.toString()));
            var tools = PolicyHelpers.availableTools(environment);
            check(tools.readonlyPaths().equals(List.of(tool, other)) && tools.readwritePaths().isEmpty(),
                    "Tool helper preserves first-entry/order, deduplicates lexical paths and excludes critical/missing directories");
            check(PolicyHelpers.userProfile(environment).readonlyPaths().equals(List.of(home.resolve(".local/bin"),home.resolve(".local/lib"))),
                    "Explicit user profile helper does not consult ambient HOME");
            check(PolicyHelpers.temporaryFiles(List.of(new EnvironmentEntry("TMPDIR", ""))).readwritePaths().isEmpty(),
                    "Empty TMPDIR is distinct from absent TMPDIR");
            check(PolicyHelpers.temporaryFiles(List.of()).readwritePaths().equals(List.of(Path.of("/tmp"))), "Absent TMPDIR uses the exact native proposal");
        } finally {
            try (var paths = Files.walk(root)) { for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path); }
        }
        passed("Linux scope, UI preflight and explicit policy helper mechanisms");
    }
    /**
     * Exercises allowed and denied reads of a controlled fixture marker on the selected native backend.
     */
    public static void main(String[] arguments) throws Exception {
        mechanisms();
        Path fixture = Files.createTempDirectory(Path.of("/var/tmp"), "mxc-policy-");
        Path secret = fixture.resolve("marker.txt");
        Files.writeString(secret, "controlled-policy-marker");
        // The fixture contains a public test marker. A mapped LXC uid may
        // traverse its directory and read the marker in the positive control.
        Files.setPosixFilePermissions(fixture, java.nio.file.attribute.PosixFilePermissions.fromString("rwx--x--x"));
        Files.setPosixFilePermissions(secret, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        try (Mxc client = Mxc.create()) {
            baseline(client);
            var allowed = request("/bin/grep -Fx controlled-policy-marker " + secret).toBuilder().workingDirectory(fixture).filesystem(FilesystemPolicy.builder()
                    .readonlyPaths(runtimePaths()).readwritePaths(List.of(fixture)).build()).build();
            ExecutionResult positive = client.run(allowed);
            check(positive.outcome().exitCode() == 0 && stdout(positive).equals("controlled-policy-marker\n"), "Same-environment file allow control succeeds");
            var denied = allowed.toBuilder().filesystem(FilesystemPolicy.builder().readonlyPaths(runtimePaths())
                    .readwritePaths(List.of(fixture)).deniedPaths(List.of(secret)).build()).build();
            ExecutionResult negative = client.run(denied);
            check(negative.outcome().exitCode() != 0 && !stdout(negative).contains("controlled-policy-marker"),
                    "Actual deny policy prevents reading the controlled file on the same backend");
            check(stdout(client.run(allowed)).equals("controlled-policy-marker\n"), "Allow-after-deny control confirms denial was policy, not a broken host");
            MxcException ui = expect(MxcException.class, () -> client.run(allowed.toBuilder().ui(UiPolicy.defaults()).build()));
            check(ui.code() == ErrorCode.POLICY_VALIDATION && ui.nativeDetail().isEmpty(), "Structurally valid ignored-native UI policy is refused before execution");
        } finally { Files.deleteIfExists(secret); Files.deleteIfExists(fixture); }
        passed("Actual SDK filesystem policy allow/deny controls");
    }
    /**
     * Requires local preflight to reject the supplied request without manufacturing native diagnostic
     * details.
     */
    private static void assertRefusal(String json, ErrorCode expected) {
        MxcException failure = expect(MxcException.class, () -> ExecutionPreflight.check((JsonValue.ObjectValue) JsonValue.parse(json), StdioMode.PIPE));
        check(failure.code() == expected && failure.nativeDetail().isEmpty(), "Local scope refusal preserves expected code with no fabricated native detail");
    }
}
