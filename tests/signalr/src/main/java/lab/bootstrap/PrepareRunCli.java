package lab.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Command-line entry point invoked by {@code :signalr-lab} Gradle tasks to execute preflight validation,
 * atomic manifest sealing, reader manifest verification, and final {@code verifyRun} receipt reduction.
 */
public final class PrepareRunCli {
    /** Prevents instantiation of this CLI utility class. */
    private PrepareRunCli() {}

    /**
     * Dispatches subcommands ({@code preflight}, {@code seal}, {@code verify-manifest}, {@code verify-run})
     * for {@code :signalr-lab} lifecycle tasks.
     *
     * @param args subcommand followed by positional arguments
     * @throws Exception if validation or I/O fails
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            throw new IllegalArgumentException("Expected subcommand: preflight | seal | verify-manifest | verify-run");
        }
        switch (args[0]) {
            case "preflight" -> runPreflight(args);
            case "seal" -> runSeal(args);
            case "verify-manifest" -> runVerifyManifest(args);
            case "verify-run" -> runVerifyRun(args);
            default -> throw new IllegalArgumentException("Unknown subcommand: " + args[0]);
        }
    }

    /**
     * Validates clean Git HEAD, UPSTREAM commit, GA JDK 27 identity, tracked digests, and non-empty 71.0 JARs,
     * then atomically acquires the exclusive run directory before publication writes begin.
     *
     * @param args {@code [preflight, srRun, kordaRoot, upstreamRoot, coreJar, springJar]}
     * @throws IOException if validation or exclusive directory creation fails
     */
    private static void runPreflight(String[] args) throws IOException {
        if (args.length != 6) {
            throw new IllegalArgumentException(
                "Usage: preflight <srRun> <kordaRoot> <upstreamRoot> <coreJar> <springJar>");
        }
        String rawSrRun = args[1];
        Path kordaRoot = Path.of(args[2]).toAbsolutePath().normalize();
        String upstreamRaw = args[3];
        Path coreJar = Path.of(args[4]);
        Path springJar = Path.of(args[5]);

        JvmIdentity.validateCurrent(null);
        String kordaHead = requireCleanGitHead(kordaRoot);
        verifyUpstreamCheckout(upstreamRaw);
        DigestSets.computeFixturesDigest(kordaRoot);
        DigestSets.computeLocksDigest(kordaRoot);

        int coreClasses = JvmIdentity.verifyJarBytecode(coreJar, true);
        int springClasses = JvmIdentity.verifyJarBytecode(springJar, true);
        Path manifestPath = WorkRoots.validateRunManifestPath(rawSrRun, kordaRoot);
        Path runDir = WorkRoots.acquireExclusiveRunDirectory(manifestPath, kordaRoot);
        System.out.printf(Locale.ROOT,
            "Preflight OK: head=%s coreClasses=%d springClasses=%d runDir=%s%n",
            kordaHead, coreClasses, springClasses, runDir);
    }

    /**
     * Validates staged publications under {@code <runDir>/repo}, hashes every staged file,
     * and atomically seals {@code run.json}.
     *
     * @param args {@code [seal, srRun, kordaRoot, upstreamRoot, gradleVersion]}
     * @throws IOException if staging validation or atomic manifest write fails
     */
    private static void runSeal(String[] args) throws IOException {
        if (args.length != 5) {
            throw new IllegalArgumentException("Usage: seal <srRun> <kordaRoot> <upstreamRoot> <gradleVersion>");
        }
        String rawSrRun = args[1];
        Path kordaRoot = Path.of(args[2]).toAbsolutePath().normalize();
        Path upstreamRoot = verifyUpstreamCheckout(args[3]);
        String gradleVersion = args[4];

        JvmIdentity jdk = JvmIdentity.validateCurrent(null);
        String kordaHead = requireCleanGitHead(kordaRoot);
        String version = "0.1.0-sr." + kordaHead;
        Path manifestPath = WorkRoots.validateRunManifestPath(rawSrRun, kordaRoot);
        Path runDir = manifestPath.getParent();

        StagingVerifier.verifyStagedPublications(runDir, version);
        List<RunManifest.StagedFile> files = RunManifest.inventoryRepository(runDir);
        String fixtures = DigestSets.computeFixturesDigest(kordaRoot);
        String locks = DigestSets.computeLocksDigest(kordaRoot);

        RunManifest manifest = new RunManifest(
            1,
            UUID.randomUUID().toString(),
            kordaHead,
            RunManifest.EXPECTED_UPSTREAM_SHA,
            upstreamRoot.toString(),
            version,
            "repo",
            files,
            new RunManifest.Tools(gradleVersion, jdk.formatToolsJava(), "11.0.101", "11.0.1", "24.23.0"),
            new RunManifest.Producer(System.getProperty("os.name", "unknown"), System.getProperty("os.arch", "unknown")),
            114514L,
            fixtures,
            locks
        );
        RunManifest.writeAtomically(manifestPath, manifest);
        RunManifest.readAndVerify(manifestPath, kordaRoot);
        System.out.printf(Locale.ROOT,
            "Sealed manifest %s (runId=%s, files=%d, version=%s)%n",
            manifestPath, manifest.runId(), files.size(), version);
    }

    /**
     * Verifies an existing sealed {@code run.json} and its full {@code repo/} hash inventory plus GA JDK 27 identity.
     *
     * @param args {@code [verify-manifest, srRun, kordaRoot]}
     * @throws IOException if verification fails
     */
    private static void runVerifyManifest(String[] args) throws IOException {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: verify-manifest <srRun> <kordaRoot>");
        }
        Path kordaRoot = Path.of(args[2]).toAbsolutePath().normalize();
        RunManifest manifest = RunManifest.readAndVerify(Path.of(args[1]), kordaRoot);
        JvmIdentity.validateCurrent(manifest.tools().java());
    }

    /**
     * Verifies the sealed {@code run.json}, all staged repository hashes, current JVM identity,
     * and all seven mandatory reader receipts under {@code <runDir>/results/}.
     *
     * @param args {@code [verify-run, srRun, kordaRoot]}
     * @throws IOException if verification fails
     */
    private static void runVerifyRun(String[] args) throws IOException {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: verify-run <srRun> <kordaRoot>");
        }
        Path kordaRoot = Path.of(args[2]).toAbsolutePath().normalize();
        Path manifestPath = Path.of(args[1]);
        RunManifest manifest = RunManifest.readAndVerify(manifestPath, kordaRoot);
        JvmIdentity.validateCurrent(manifest.tools().java());
        StagingVerifier.verifyAllReaderReceipts(manifestPath.getParent(), manifest);
        System.out.printf(Locale.ROOT, "Verified run %s across all %d mandatory readers.%n",
            manifest.runId(), StagingVerifier.REQUIRED_READERS.size());
    }

    /**
     * Verifies the Korda checkout has a clean working tree and returns its 40-char lowercase HEAD SHA.
     *
     * @param kordaRoot Korda repository root
     * @return 40-char lowercase Git HEAD SHA
     * @throws IOException if Git inspection fails or the working tree is dirty
     */
    private static String requireCleanGitHead(Path kordaRoot) throws IOException {
        String porcelain = runGitText(kordaRoot, "status", "--porcelain");
        if (!porcelain.isEmpty()) {
            throw new IllegalStateException("Korda checkout must be clean before prepareRun; found dirty paths");
        }
        String head = runGitText(kordaRoot, "rev-parse", "HEAD");
        if (!head.matches("^[0-9a-f]{40}$")) {
            throw new IllegalStateException("Malformed Korda HEAD SHA: " + head);
        }
        return head;
    }

    /**
     * Verifies that {@code UPSTREAM} points to an existing checkout at exact commit
     * {@link RunManifest#EXPECTED_UPSTREAM_SHA} containing {@code src/SignalR}.
     *
     * @param upstreamRaw raw {@code UPSTREAM} path
     * @return real normalized path to upstream checkout
     * @throws IOException if upstream path is missing, symlinked, or on the wrong commit
     */
    private static Path verifyUpstreamCheckout(String upstreamRaw) throws IOException {
        if (upstreamRaw == null || upstreamRaw.isBlank()) {
            throw new IllegalStateException("UPSTREAM environment variable must point to verified aspnetcore checkout");
        }
        Path upstream = Path.of(upstreamRaw);
        if (!upstream.isAbsolute()) {
            throw new IllegalStateException("UPSTREAM must be an absolute path: " + upstreamRaw);
        }
        WorkRoots.rejectSymlinkComponents(upstream);
        if (!Files.isDirectory(upstream, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(upstream.resolve("src/SignalR"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("UPSTREAM is missing src/SignalR directory: " + upstream);
        }
        String head = runGitText(upstream, "rev-parse", "HEAD");
        if (!RunManifest.EXPECTED_UPSTREAM_SHA.equals(head)) {
            throw new IllegalStateException(
                "UPSTREAM HEAD mismatch: expected " + RunManifest.EXPECTED_UPSTREAM_SHA + ", got " + head);
        }
        return upstream.toRealPath();
    }

    /**
     * Runs a Git command in the target directory and returns trimmed UTF-8 stdout.
     *
     * @param repoDir target repository directory
     * @param gitArgs Git subcommand and arguments
     * @return trimmed UTF-8 standard output
     * @throws IOException if Git fails
     */
    private static String runGitText(Path repoDir, String... gitArgs) throws IOException {
        String[] cmd = new String[gitArgs.length + 3];
        cmd[0] = "git";
        cmd[1] = "-C";
        cmd[2] = repoDir.toAbsolutePath().toString();
        System.arraycopy(gitArgs, 0, cmd, 3, gitArgs.length);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        try {
            int rc = p.waitFor();
            if (rc != 0) {
                throw new IOException("git " + String.join(" ", gitArgs) + " failed (" + rc + "): " + output);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for git", ex);
        }
        return output;
    }
}
