package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.config.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Explicit policy and backend selection for actual SDK workload tests. */
public final class BackendSupport {
    /** Prevents construction of the backend fixture utility. */
    private BackendSupport() {}
    /** Resolves the requested Linux containment profile from the test environment. */
    public static Containment containment() {
        String selected = System.getenv().getOrDefault("MXC_TEST_BACKEND", "bubblewrap");
        return switch (selected) {
            case "bubblewrap" -> Containment.bubblewrap();
            case "lxc-unprivileged", "lxc-privileged" -> Containment.lxc(
                    System.getenv().getOrDefault("MXC_TEST_LXC_DISTRIBUTION", "debian"),
                    System.getenv().getOrDefault("MXC_TEST_LXC_RELEASE", "bookworm"));
            default -> throw new IllegalArgumentException("Unknown required backend profile: " + selected);
        };
    }
    /** Lists existing runtime paths, excluding symlinks where LXC requires concrete mounts. */
    public static List<Path> runtimePaths() {
        boolean lxc = System.getenv().getOrDefault("MXC_TEST_BACKEND", "bubblewrap").startsWith("lxc-");
        // An LXC rootfs already has its merged-/usr links. Binding onto a link
        // fails during rootfs setup. Its target is covered by the /usr grant.
        return List.of("/usr", "/bin", "/sbin", "/lib", "/lib64", "/etc").stream()
                .map(Path::of).filter(Files::exists)
                .filter(path -> !lxc || !Files.isSymbolicLink(path)).toList();
    }
    /** Builds a request with the runtime paths and an isolated writable working directory. */
    public static ContainerRequest request(String command) {
        return request(command, runtimePaths());
    }
    /** Restricts each workload to the read-only tools and the sandbox created for this suite. */
    private static ContainerRequest request(String command, List<Path> tools) {
        Path sandbox = Path.of(System.getenv("MXC_TEST_BEHAVIOR_SANDBOX"));
        return ContainerRequest.builder(command).containment(containment())
                .environment(Environment.replace(List.of(new EnvironmentEntry("PATH", "/usr/bin:/bin"),
                        new EnvironmentEntry("LANG", "C.UTF-8"))))
                .filesystem(FilesystemPolicy.builder().readonlyPaths(tools).readwritePaths(List.of(sandbox)).build())
                .workingDirectory(sandbox).build();
    }
    /** Builds a request for the compiled local fixture with an explicit read-only grant. */
    public static ContainerRequest workload(String mode) {
        Path file = Path.of(System.getenv("MXC_TEST_BEHAVIOR_WORKLOAD")).toAbsolutePath();
        var paths = new ArrayList<>(runtimePaths());
        paths.add(file.getParent());
        return request("'" + file.toString().replace("'", "'\"'\"'") + "' " + mode, paths);
    }
    /** Decodes the captured stdout bytes of the fixture as UTF-8. */
    public static String stdout(ExecutionResult result) { return new String(result.stdout(), StandardCharsets.UTF_8); }
    /** Decodes the captured stderr bytes of the fixture as UTF-8. */
    public static String stderr(ExecutionResult result) { return new String(result.stderr(), StandardCharsets.UTF_8); }
    /**
     * Runs a baseline workload and recognizes known environment limitations before testing the backend.
     */
    public static void baseline(Mxc client) throws Exception {
        ExecutionResult baseline = client.run(request("/usr/bin/printf mxc-isolated-baseline"));
        if (baseline.outcome().exitCode() != 0 && stderr(baseline).contains("NETLINK_ROUTE socket: Operation not permitted"))
            throw new BackendUnavailable("Host denies NETLINK_ROUTE required by the requested default network namespace; no fallback was attempted");
        check(baseline.outcome().exitCode() == 0 && stdout(baseline).equals("mxc-isolated-baseline"),
                "Actual SDK backend baseline must run successfully before workload or policy assertions; stderr=" + stderr(baseline));
        System.out.println("Actual SDK backend baseline succeeded: " + System.getenv().getOrDefault("MXC_TEST_BACKEND", "bubblewrap"));
        System.out.println("Tested network policy: native default; no fallback or policy rewrite");
    }
    /** Reports a host capability that prevents running the requested backend baseline. */
    public static final class BackendUnavailable extends RuntimeException {
        private static final long serialVersionUID = 1L;
        /** Retains the native or system diagnostic explaining why the test backend is unavailable. */
        BackendUnavailable(String message) { super(message); }
    }
}
