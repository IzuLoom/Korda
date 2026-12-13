package io.github.izuloom.korda.mxc.internal.policy;

import io.github.izuloom.korda.mxc.config.EnvironmentEntry;
import io.github.izuloom.korda.mxc.config.FilesystemPolicyFragment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Source-pinned Linux proposals. No method applies a policy or grants a path. */
public final class PolicyHelpers {
    /** Environment variables inspected for tool installation and search paths. */
    private static final List<String> KNOWN = List.of("PYTHONPATH", "PYTHONHOME", "VCINSTALLDIR", "VSINSTALLDIR",
            "PSModulePath", "VCPKG_ROOT", "GOPATH", "GOROOT", "CARGO_HOME", "RUSTUP_HOME", "JAVA_HOME",
            "NVM_HOME", "NVM_SYMLINK", "NODE_PATH", "DOTNET_ROOT", "CONDA_PREFIX", "LD_LIBRARY_PATH",
            "VIRTUAL_ENV", "PYENV_ROOT");
    /** Tool path environment variables interpreted as colon separated lists. */
    private static final Set<String> LISTS = Set.of("PYTHONPATH", "PSModulePath", "NODE_PATH", "LD_LIBRARY_PATH");
    /** System directories excluded from synthesized tool grants. */
    private static final List<Path> CRITICAL = List.of(Path.of("/bin"), Path.of("/sbin"), Path.of("/usr/bin"),
            Path.of("/usr/sbin"), Path.of("/boot"), Path.of("/proc"), Path.of("/sys"), Path.of("/dev"));
    /** Prevents construction of the filesystem policy utility. */
    private PolicyHelpers() {}

    /**
     * Derives a read only filesystem fragment for existing tool directories in the supplied environment.
     */
    public static FilesystemPolicyFragment availableTools(List<EnvironmentEntry> environment) {
        List<EnvironmentEntry> entries = List.copyOf(environment);
        List<String> candidates = new ArrayList<>();
        addList(candidates, value(entries, "PATH").or(() -> value(entries, "Path")).orElse(""));
        for (String name : KNOWN) value(entries, name).ifPresent(text -> {
            if (LISTS.contains(name)) addList(candidates, text);
            else if (!text.strip().isEmpty()) candidates.add(text.strip());
        });
        Set<Path> paths = new LinkedHashSet<>();
        for (String candidate : candidates) {
            Path resolved = Path.of(candidate).toAbsolutePath().normalize();
            if (Files.isDirectory(resolved) && CRITICAL.stream().noneMatch(resolved::startsWith)) paths.add(resolved);
        }
        return new FilesystemPolicyFragment(List.copyOf(paths), List.of());
    }

    /** Derives read only access to selected existing directories under the supplied home path. */
    public static FilesystemPolicyFragment userProfile(List<EnvironmentEntry> environment) {
        List<EnvironmentEntry> entries = List.copyOf(environment);
        List<Path> readonly = new ArrayList<>();
        value(entries, "HOME").ifPresent(home -> {
            for (String suffix : List.of(".local/bin", ".local/lib")) {
                Path path = Path.of(home).resolve(suffix);
                if (Files.isDirectory(path)) readonly.add(path);
            }
        });
        return new FilesystemPolicyFragment(readonly, List.of());
    }

    /**
     * Proposes writable access to the existing temporary directory selected by the supplied environment.
     */
    public static FilesystemPolicyFragment temporaryFiles(List<EnvironmentEntry> environment) {
        String root = value(List.copyOf(environment), "TMPDIR").orElse("/tmp");
        List<Path> paths = root.isEmpty() ? List.of() : List.of(Path.of(root)).stream().filter(Files::isDirectory).toList();
        return new FilesystemPolicyFragment(List.of(), paths);
    }

    /** Returns the first supplied value for an environment variable with the exact requested name. */
    private static Optional<String> value(List<EnvironmentEntry> entries, String name) {
        for (EnvironmentEntry entry : entries) if (entry.name().equals(name)) return Optional.of(entry.value());
        return Optional.empty();
    }
    /** Appends the nonempty components of a colon separated path list. */
    private static void addList(List<String> result, String value) {
        for (String path : value.split(":", -1)) if (!path.isEmpty()) result.add(path);
    }
}
