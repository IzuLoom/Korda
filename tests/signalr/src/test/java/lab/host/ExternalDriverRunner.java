package lab.host;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.ProcessLauncher;
import lab.bootstrap.RunManifest;

/**
 * Compiles and executes the independent RawPeerCli, LoopbackRelayCli, .NET 11.0.1 Driver, and TypeScript 11.0.0
 * Driver strictly inside disposable attempt subdirectories so the Korda checkout remains 100% clean.
 */
public final class ExternalDriverRunner {
    /** Compiled raw-peer class output directory under the attempt directory. */
    private final Path rawClassesDir;
    /** Disposable .NET workspace directory under the attempt directory. */
    private final Path dotnetDir;
    /** Disposable TypeScript workspace directory under the attempt directory. */
    private final Path tsDir;
    /** Attempt output root directory. */
    private final Path attemptDir;
    /** Shared environment preserving tool PATHs while isolating caches to the attempt directory. */
    private final Map<String, String> toolEnv;

    /**
     * Initializes an external driver runner pointing at already-prepared isolated tool directories.
     *
     * @param rawClassesDir compiled {@code lab.raw} classes directory
     * @param dotnetDir isolated .NET driver directory
     * @param tsDir isolated TypeScript driver directory
     * @param attemptDir attempt directory
     * @param toolEnv isolated tool environment
     */
    private ExternalDriverRunner(
            Path rawClassesDir,
            Path dotnetDir,
            Path tsDir,
            Path attemptDir,
            Map<String, String> toolEnv) {
        this.rawClassesDir = rawClassesDir;
        this.dotnetDir = dotnetDir;
        this.tsDir = tsDir;
        this.attemptDir = attemptDir;
        this.toolEnv = toolEnv;
    }

    /**
     * Prepares isolated copies of {@code raw}, {@code dotnet/Driver}, and {@code ts} inside {@code attemptDir}
     * and builds each once without writing a single byte into {@code kordaRoot}.
     *
     * @param kordaRoot clean Korda checkout root
     * @param attemptDir private attempt directory
     * @return ready external driver runner
     * @throws IOException if copying or building drivers fails
     */
    public static ExternalDriverRunner prepare(Path kordaRoot, Path attemptDir) throws IOException {
        Map<String, String> env = new HashMap<>(System.getenv());
        env.remove("JAVA_TOOL_OPTIONS");
        env.remove("_JAVA_OPTIONS");
        env.remove("JDK_JAVA_OPTIONS");
        env.put("DOTNET_MULTILEVEL_LOOKUP", "0");
        env.put("DOTNET_CLI_TELEMETRY_OPTOUT", "1");
        env.put("DOTNET_NOLOGO", "1");
        env.put("DOTNET_GENERATE_ASPNET_CERTIFICATE", "false");

        // 1. Compile tests/signalr/raw into attemptDir/raw-classes with --release 27.
        Path rawSrc = kordaRoot.resolve("tests/signalr/raw/src/main/java");
        Path rawClasses = attemptDir.resolve("raw-classes");
        Files.createDirectories(rawClasses);
        List<String> rawJavaFiles;
        try (var walk = Files.walk(rawSrc)) {
            rawJavaFiles = walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java"))
                .map(Path::toString).toList();
        }
        String javacBin = Path.of(System.getProperty("java.home"), "bin", "javac").toString();
        List<String> javacCmd = new ArrayList<>();
        javacCmd.add(javacBin);
        javacCmd.add("--release");
        javacCmd.add("27");
        javacCmd.add("-proc:none");
        javacCmd.add("-d");
        javacCmd.add(rawClasses.toString());
        javacCmd.addAll(rawJavaFiles);
        runChecked(javacCmd, attemptDir, env, attemptDir.resolve("logs/raw-compile"), Duration.ofMinutes(2));

        // 2. Copy dotnet/{global.json,Codec,Driver} into attemptDir/dotnet and build Driver in locked mode.
        Path dotnetCopy = attemptDir.resolve("dotnet");
        Files.createDirectories(dotnetCopy);
        Files.copy(kordaRoot.resolve("tests/signalr/dotnet/global.json"), dotnetCopy.resolve("global.json"));
        copyFiltered(kordaRoot.resolve("tests/signalr/dotnet/Codec"), dotnetCopy.resolve("Codec"));
        copyFiltered(kordaRoot.resolve("tests/signalr/dotnet/Driver"), dotnetCopy.resolve("Driver"));
        runChecked(List.of("dotnet", "restore", "Driver/Driver.csproj", "--locked-mode"),
            dotnetCopy, env, attemptDir.resolve("logs/dotnet-restore"), Duration.ofMinutes(3));
        runChecked(List.of("dotnet", "build", "Driver/Driver.csproj", "--no-restore"),
            dotnetCopy, env, attemptDir.resolve("logs/dotnet-build"), Duration.ofMinutes(3));

        // 3. Copy tests/signalr/ts into attemptDir/ts and install + build TypeScript driver cleanly.
        Path tsCopy = attemptDir.resolve("ts");
        copyFiltered(kordaRoot.resolve("tests/signalr/ts"), tsCopy);
        runChecked(List.of("npm", "ci", "--no-audit", "--no-fund"),
            tsCopy, env, attemptDir.resolve("logs/ts-npm-ci"), Duration.ofMinutes(3));
        runChecked(List.of("npm", "run", "build"),
            tsCopy, env, attemptDir.resolve("logs/ts-build"), Duration.ofMinutes(2));

        return new ExternalDriverRunner(rawClasses, dotnetCopy, tsCopy, attemptDir, env);
    }

    /**
     * Executes {@code lab.raw.RawPeerCli --mode live} against a running Java host.
     *
     * @param manifest sealed run manifest
     * @param host live verified Java host
     * @param profile host profile label
     * @param label log label
     * @return parsed JSON summary emitted on stdout
     * @throws IOException if execution fails
     */
    public Map<String, Object> runRawPeerLive(
            RunManifest manifest,
            HostProcess host,
            String profile,
            String label) throws IOException {
        Path logDir = attemptDir.resolve("logs/raw-" + label);
        Path obsPath = logDir.resolve("observations.jsonl");
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = List.of(
            javaBin,
            "-cp", rawClassesDir.toString(),
            "lab.raw.RawPeerCli",
            "--mode", "live",
            "--base-url", host.baseUrl(),
            "--control-token-file", host.controlTokenFile().toString(),
            "--output", obsPath.toString(),
            "--run-id", manifest.runId(),
            "--attempt", UUID.randomUUID().toString(),
            "--profile", profile
        );
        String stdout = runChecked(cmd, attemptDir, toolEnv, logDir, Duration.ofMinutes(2));
        return JsonStrict.parseObject(stdout.trim());
    }

    /**
     * Starts a {@code LoopbackRelayCli} in front of {@code host} so official .NET and TS drivers can execute
     * transport fallback, reconnect, and stateful WebSocket recovery suites.
     *
     * @param host live upstream Java host
     * @param label log directory label
     * @return managed relay handle
     * @throws IOException if launching fails
     * @throws InterruptedException if interrupted awaiting readiness
     */
    public ManagedRelay startRelay(HostProcess host, String label) throws IOException, InterruptedException {
        Path relayDir = attemptDir.resolve("relays/" + label + "-" + UUID.randomUUID().toString().substring(0, 8));
        Files.createDirectories(relayDir);
        String relayToken = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        Path relayTokenFile = relayDir.resolve("relay.secret");
        Files.writeString(relayTokenFile, relayToken, StandardCharsets.UTF_8);

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = List.of(
            javaBin,
            "-Xmx256m",
            "-cp", rawClassesDir.toString(),
            "lab.raw.LoopbackRelayCli",
            "--upstream", host.baseUrl(),
            "--control-token-file", relayTokenFile.toString()
        );
        Path stdoutLog = relayDir.resolve("stdout.log");
        Path stderrLog = relayDir.resolve("stderr.log");
        ProcessLauncher.ManagedProcess proc = ProcessLauncher.launch(
            new ProcessLauncher.LaunchSpec(cmd, relayDir, toolEnv, false, stdoutLog, stderrLog));
        try {
            long deadline = System.nanoTime() + ProcessLauncher.READINESS_DEADLINE.toNanos();
            while (System.nanoTime() < deadline) {
                if (Files.exists(stdoutLog)) {
                    String content = Files.readString(stdoutLog, StandardCharsets.UTF_8);
                    int nl = content.indexOf('\n');
                    if (nl >= 0) {
                        Map<String, Object> obj = JsonStrict.parseObject(content.substring(0, nl).trim());
                        return new ManagedRelay(
                            proc,
                            (String) obj.get("uri"),
                            (String) obj.get("controlUri"),
                            relayTokenFile);
                    }
                }
                if (!proc.handle().isAlive()) {
                    throw new IllegalStateException("LoopbackRelayCli exited early:\n" + proc.readStderr());
                }
                TimeUnit.MILLISECONDS.sleep(50);
            }
            throw new IllegalStateException("Timed out waiting for LoopbackRelayCli readiness");
        } catch (Exception ex) {
            proc.close();
            throw ex;
        }
    }

    /**
     * Handle for a running {@code LoopbackRelayCli} child process.
     *
     * @param process managed process
     * @param relayUri data-plane loopback relay URI
     * @param controlUri control-plane loopback URI
     * @param controlTokenFile path to relay secret file
     */
    public record ManagedRelay(
        ProcessLauncher.ManagedProcess process,
        String relayUri,
        String controlUri,
        Path controlTokenFile
    ) implements AutoCloseable {
        /** Terminates the relay process tree on close. */
        @Override
        public void close() {
            process.close();
        }
    }

    /**
     * Runs the official .NET 11.0.1 SignalR Driver against a live Java host (optionally through a relay).
     *
     * @param manifest sealed run manifest
     * @param host live Java host
     * @param relay optional loopback relay (required for complete suites)
     * @param transport transport selector (e.g., {@code WebSockets} or {@code All})
     * @param protocol protocol selector (e.g., {@code all}, {@code json}, {@code messagepack})
     * @param caseFilter optional case filter (e.g., {@code SR-I02}, {@code SR-I05}, {@code all})
     * @param suite suite selector ({@code interop} or {@code all})
     * @param overrideExpectedRole optional role override for negative substitution tests
     * @param overrideExpectedPid optional PID override for negative substitution tests
     * @param overrideExpectedChallenge optional challenge override for negative substitution tests
     * @param label log directory label
     * @return process exit code and captured stderr summary
     * @throws IOException if execution fails
     */
    public DriverOutcome runDotnetDriver(
            RunManifest manifest,
            HostProcess host,
            ManagedRelay relay,
            String transport,
            String protocol,
            String caseFilter,
            String suite,
            String overrideExpectedRole,
            Long overrideExpectedPid,
            String overrideExpectedChallenge,
            String label) throws IOException {
        Path logDir = attemptDir.resolve("logs/dotnet-" + label);
        Files.createDirectories(logDir);
        Path obsPath = logDir.resolve("observations.jsonl");

        List<String> cmd = new ArrayList<>();
        cmd.add("dotnet");
        cmd.add("run");
        cmd.add("--project");
        cmd.add("Driver/Driver.csproj");
        cmd.add("--no-build");
        cmd.add("--");
        cmd.add("--base-url");
        cmd.add(relay != null ? relay.relayUri() : host.baseUrl());
        cmd.add("--control-url");
        cmd.add(host.baseUrl());
        cmd.add("--control-token-file");
        cmd.add(host.controlTokenFile().toString());
        if (relay != null) {
            cmd.add("--relay-control-url");
            cmd.add(relay.controlUri());
            cmd.add("--relay-control-token-file");
            cmd.add(relay.controlTokenFile().toString());
        }
        cmd.add("--transport");
        cmd.add(transport);
        cmd.add("--protocol");
        cmd.add(protocol);
        cmd.add("--suite");
        cmd.add(suite);
        if (caseFilter != null) {
            cmd.add("--case");
            cmd.add(caseFilter);
        }
        cmd.add("--expected-role");
        cmd.add(overrideExpectedRole != null ? overrideExpectedRole : host.readiness().role());
        cmd.add("--expected-profile");
        cmd.add(host.readiness().profile());
        cmd.add("--expected-pid");
        cmd.add(Long.toString(overrideExpectedPid != null ? overrideExpectedPid : host.readiness().pid()));
        cmd.add("--expected-challenge");
        cmd.add(overrideExpectedChallenge != null ? overrideExpectedChallenge : host.readiness().challenge());
        cmd.add("--expected-run-nonce");
        cmd.add(host.readiness().runNonce());
        cmd.add("--run-id");
        cmd.add(manifest.runId());
        cmd.add("--attempt");
        cmd.add(UUID.randomUUID().toString());
        cmd.add("--profile");
        cmd.add(host.readiness().profile());
        cmd.add("--output");
        cmd.add(obsPath.toString());

        return runRaw(cmd, dotnetDir, toolEnv, logDir, Duration.ofMinutes(4));
    }

    /**
     * Runs the official TypeScript 11.0.0 SignalR Driver against a live Java host (optionally through a relay).
     *
     * @param manifest sealed run manifest
     * @param host live Java host
     * @param relay optional loopback relay
     * @param transport transport selector
     * @param protocol protocol selector
     * @param caseFilter optional case filter
     * @param suite suite selector ({@code interop} or {@code all})
     * @param label log directory label
     * @return process exit code and captured stderr summary
     * @throws IOException if execution fails
     */
    public DriverOutcome runTsDriver(
            RunManifest manifest,
            HostProcess host,
            ManagedRelay relay,
            String transport,
            String protocol,
            String caseFilter,
            String suite,
            String label) throws IOException {
        Path logDir = attemptDir.resolve("logs/ts-" + label);
        Files.createDirectories(logDir);
        Path obsPath = logDir.resolve("observations.jsonl");

        List<String> cmd = new ArrayList<>();
        cmd.add("node");
        cmd.add("dist/index.js");
        cmd.add("--base-url");
        cmd.add(relay != null ? relay.relayUri() : host.baseUrl());
        cmd.add("--control-url");
        cmd.add(host.baseUrl());
        cmd.add("--control-token-file");
        cmd.add(host.controlTokenFile().toString());
        if (relay != null) {
            cmd.add("--relay-control-url");
            cmd.add(relay.controlUri());
            cmd.add("--relay-control-token-file");
            cmd.add(relay.controlTokenFile().toString());
        }
        cmd.add("--transport");
        cmd.add(transport);
        cmd.add("--protocol");
        cmd.add(protocol);
        cmd.add("--suite");
        cmd.add(suite);
        if (caseFilter != null) {
            cmd.add("--case");
            cmd.add(caseFilter);
        }
        cmd.add("--expected-role");
        cmd.add(host.readiness().role());
        cmd.add("--expected-profile");
        cmd.add(host.readiness().profile());
        cmd.add("--expected-pid");
        cmd.add(Long.toString(host.readiness().pid()));
        cmd.add("--expected-challenge");
        cmd.add(host.readiness().challenge());
        cmd.add("--expected-run-nonce");
        cmd.add(host.readiness().runNonce());
        cmd.add("--run-id");
        cmd.add(manifest.runId());
        cmd.add("--attempt");
        cmd.add(UUID.randomUUID().toString());
        cmd.add("--profile");
        cmd.add(host.readiness().profile());
        cmd.add("--output");
        cmd.add(obsPath.toString());

        return runRaw(cmd, tsDir, toolEnv, logDir, Duration.ofMinutes(4));
    }

    /**
     * Exit status and captured output from an external driver execution.
     *
     * @param exitCode process exit code
     * @param stdout captured standard output
     * @param stderr captured standard error
     */
    public record DriverOutcome(int exitCode, String stdout, String stderr) {
        /**
         * Checks the result of a deliberate host identity mismatch before client traffic.
         *
         * @param field identity field deliberately changed by the test
         * @throws IllegalStateException if the expected identity check did not reject the host
         */
        void requireSubstitution(String field) {
            String rejection = "FATAL: System.InvalidOperationException: Substituted host detected: " + field + " mismatch";
            if (exitCode != 1 || !stderr.startsWith(rejection)) {
                throw new IllegalStateException("Expected a " + field + " mismatch from the driver, got exit "
                    + exitCode + " with " + stderr);
            }
        }
    }

    /**
     * Executes a command and asserts exit code zero, returning stdout.
     *
     * @param cmd argv list
     * @param workDir working directory
     * @param env process environment
     * @param logDir log directory
     * @param timeout monotonic timeout
     * @return captured stdout
     * @throws IOException if execution fails
     */
    private static String runChecked(
            List<String> cmd,
            Path workDir,
            Map<String, String> env,
            Path logDir,
            Duration timeout) throws IOException {
        DriverOutcome res = runRaw(cmd, workDir, env, logDir, timeout);
        if (res.exitCode() != 0) {
            throw new IllegalStateException("Command failed (rc=" + res.exitCode() + "): " + String.join(" ", cmd)
                + "\nSTDOUT:\n" + res.stdout() + "\nSTDERR:\n" + res.stderr());
        }
        return res.stdout();
    }

    /**
     * Executes a command via {@link ProcessLauncher} and captures exit code, stdout, and stderr.
     *
     * @param cmd argv list
     * @param workDir working directory
     * @param env process environment
     * @param logDir log directory
     * @param timeout monotonic timeout
     * @return execution outcome
     * @throws IOException if launching fails
     */
    private static DriverOutcome runRaw(
            List<String> cmd,
            Path workDir,
            Map<String, String> env,
            Path logDir,
            Duration timeout) throws IOException {
        Files.createDirectories(logDir);
        ProcessLauncher.LaunchSpec spec = new ProcessLauncher.LaunchSpec(
            cmd, workDir, env, false, logDir.resolve("stdout.log"), logDir.resolve("stderr.log"));
        try (ProcessLauncher.ManagedProcess proc = ProcessLauncher.launch(spec)) {
            int rc = proc.awaitExitOrKill(timeout);
            return new DriverOutcome(rc, proc.readStdout(), proc.readStderr());
        }
    }

    /**
     * Copies a driver directory while skipping build outputs ({@code bin}, {@code obj}, {@code node_modules}, {@code dist}).
     *
     * @param src source directory
     * @param dst destination directory
     * @throws IOException if copying fails
     */
    private static void copyFiltered(Path src, Path dst) throws IOException {
        try (var stream = Files.walk(src)) {
            for (Path p : stream.toList()) {
                Path rel = src.relativize(p);
                String relStr = rel.toString().replace('\\', '/');
                if (relStr.startsWith("bin/") || "bin".equals(relStr)
                        || relStr.startsWith("obj/") || "obj".equals(relStr)
                        || relStr.startsWith("node_modules/") || "node_modules".equals(relStr)
                        || relStr.startsWith("dist/") || "dist".equals(relStr)) {
                    continue;
                }
                Path target = dst.resolve(rel);
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target);
                }
            }
        }
    }
}
