package lab.bootstrap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Checks the SDK, shared frameworks and client executable selected by the producer's environment. */
final class QualificationTools {
    /** No state is shared across producer invocations. */
    private QualificationTools() {}

    /**
     * Probes the commands on PATH before staging and again before sealing their identities.
     * Ordinary build tasks and source-only vector checks do not require these executables.
     *
     * @throws IOException if an executable or its temporary output is unavailable
     * @throws IllegalStateException if a probe times out, fails or reports a different version
     */
    static void verify() throws IOException {
        validate(probe("dotnet", "--version"), probe("node", "--version"), probe("dotnet", "--list-runtimes"));
    }

    /**
     * Requires exact version lines and both shared runtime records, allowing unrelated installations.
     *
     * @param sdk trimmed dotnet SDK version
     * @param node trimmed Node version including its leading v
     * @param runtimes shared runtime listing from the same dotnet executable
     * @throws IllegalStateException if a required version is absent or different
     */
    static void validate(String sdk, String node, String runtimes) {
        if (!"11.0.101".equals(sdk)) {
            throw new IllegalStateException("dotnet --version expected 11.0.101, got " + sdk);
        }
        if (!"v24.23.0".equals(node)) {
            throw new IllegalStateException("node --version expected v24.23.0, got " + node);
        }
        for (String framework : List.of("Microsoft.AspNetCore.App", "Microsoft.NETCore.App")) {
            if (runtimes.lines().noneMatch(line -> line.startsWith(framework + " 11.0.1 ["))) {
                throw new IllegalStateException("Missing required .NET runtime " + framework + " 11.0.1");
            }
        }
    }

    /**
     * Runs one bounded probe in the lab working directory so the SDK honors its global.json.
     *
     * @param command executable name
     * @param argument version or runtime-list option
     * @return trimmed standard output
     * @throws IOException if the process or its output cannot be accessed
     * @throws IllegalStateException if the command times out or returns a nonzero exit code
     */
    private static String probe(String command, String argument) throws IOException {
        Path output = Files.createTempDirectory("sr-tool-");
        Path stdout = output.resolve("stdout");
        Path stderr = output.resolve("stderr");
        var spec = new ProcessLauncher.LaunchSpec(List.of(command, argument), Path.of("."),
            Map.of("DOTNET_CLI_TELEMETRY_OPTOUT", "1", "DOTNET_NOLOGO", "1"), true, stdout, stderr);
        try (var process = ProcessLauncher.launch(spec)) {
            int status = process.awaitExitOrKill(ProcessLauncher.EFFECT_DEADLINE);
            if (status != 0) {
                throw new IllegalStateException(command + " " + argument + " exited with status " + status);
            }
            return process.readStdout().strip();
        } finally {
            Files.deleteIfExists(stdout);
            Files.deleteIfExists(stderr);
            Files.deleteIfExists(output);
        }
    }
}
