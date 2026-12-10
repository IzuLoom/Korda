package acceptance.parity;

import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.Containment;
import io.github.izuloom.korda.mxc.config.Environment;
import io.github.izuloom.korda.mxc.config.EnvironmentEntry;
import io.github.izuloom.korda.mxc.config.FilesystemPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Explicit common request policy; no failure-dependent policy changes are permitted. */
public final class PolicyCorpus {
    public final Path root;
    public final Path workload;
    public final String backend;
    private final List<Path> runtimePaths;

    public PolicyCorpus(Path root, Path workload, String backend) throws Exception {
        this.root = root.toAbsolutePath().normalize();
        this.workload = workload.toAbsolutePath().normalize();
        this.backend = backend;
        Files.createDirectories(this.root);
        var paths = new ArrayList<>(List.of("/usr", "/bin", "/sbin", "/lib", "/lib64", "/etc")
                .stream().map(Path::of).filter(Files::exists)
                .filter(path -> !backend.startsWith("lxc-") || !Files.isSymbolicLink(path)).toList());
        paths.add(this.workload.getParent());
        runtimePaths = List.copyOf(paths);
    }

    public ContainerRequest request(String command) {
        Containment containment = switch (backend) {
            case "bubblewrap" -> Containment.bubblewrap();
            case "lxc-unprivileged", "lxc-privileged" -> Containment.lxc(
                    System.getenv().getOrDefault("MXC_TEST_LXC_DISTRIBUTION", "debian"),
                    System.getenv().getOrDefault("MXC_TEST_LXC_RELEASE", "bookworm"));
            default -> throw new IllegalArgumentException("Unknown backend profile: " + backend);
        };
        return ContainerRequest.builder(command).containment(containment)
                .environment(Environment.replace(List.of(new EnvironmentEntry("PATH", "/usr/bin:/bin"),
                        new EnvironmentEntry("LANG", "C.UTF-8"))))
                .filesystem(FilesystemPolicy.builder().readonlyPaths(runtimePaths)
                        .readwritePaths(List.of(root)).build())
                .workingDirectory(root).timeoutMillis(30000).build();
    }

    public ContainerRequest workload(String arguments) { return request(quote(workload.toString()) + " " + arguments); }
    public static String quote(String value) { return "'" + value.replace("'", "'\"'\"'") + "'"; }
}
