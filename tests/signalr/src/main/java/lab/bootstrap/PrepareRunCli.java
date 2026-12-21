package lab.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lab.runner.AcceptanceRunVerifier;

/**
 * Command-line entry point invoked by {@code :signalr-lab} Gradle tasks to execute preflight validation,
 * atomic manifest sealing, reader manifest verification, and final {@code verifyRun} receipt reduction.
 */
public final class PrepareRunCli {
    /** Prevents instantiation of this CLI utility class. */
    private PrepareRunCli() {}

    /**
     * Dispatches producer, manifest, reader lifecycle and receipt verification commands for {@code :signalr-lab}.
     *
     * @param args subcommand followed by positional arguments
     * @throws Exception if validation or I/O fails
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            throw new IllegalArgumentException(
                "Expected subcommand: preflight | seal | verify-manifest | start-reader | finish-reader | verify-run");
        }
        switch (args[0]) {
            case "preflight" -> runPreflight(args);
            case "seal" -> runSeal(args);
            case "verify-manifest" -> runVerifyManifest(args);
            case "start-reader", "finish-reader" -> runReader(args);
            case "verify-run" -> runVerifyRun(args);
            default -> throw new IllegalArgumentException("Unknown subcommand: " + args[0]);
        }
    }

    /**
     * Validates clean Git HEAD, UPSTREAM commit, GA JDK 27 identity, tracked digests, and non-empty 71.0 JARs,
     * then atomically acquires the exclusive run directory before publication writes begin.
     *
     * @param args {@code [preflight, srRun, kordaRoot, upstreamRoot, coreJar, springJar, expectedHead]}
     * @throws IOException if validation or exclusive directory creation fails
     */
    private static void runPreflight(String[] args) throws IOException {
        if (args.length != 7) {
            throw new IllegalArgumentException(
                "Usage: preflight <srRun> <kordaRoot> <upstreamRoot> <coreJar> <springJar> <expectedHead>");
        }
        String rawSrRun = args[1];
        Path kordaRoot = Path.of(args[2]).toAbsolutePath().normalize();
        String upstreamRaw = args[3];
        Path coreJar = Path.of(args[4]);
        Path springJar = Path.of(args[5]);

        JvmIdentity.validateCurrent(null);
        String kordaHead = requirePreparationHead(kordaRoot, args[6]);
        verifyUpstreamCheckout(upstreamRaw);
        DigestSets.computeFixturesDigest(kordaRoot);
        DigestSets.computeLocksDigest(kordaRoot);

        int coreClasses = JvmIdentity.verifyJarBytecode(coreJar, true);
        int springClasses = JvmIdentity.verifyJarBytecode(springJar, true);
        Path manifestPath = WorkRoots.validateRunManifestPath(rawSrRun, kordaRoot);
        QualificationTools.verify();
        Path runDir = WorkRoots.acquireExclusiveRunDirectory(manifestPath, kordaRoot);
        System.out.printf(Locale.ROOT,
            "Preflight OK: head=%s coreClasses=%d springClasses=%d runDir=%s%n",
            kordaHead, coreClasses, springClasses, runDir);
    }

    /**
     * Validates staged publications under {@code <runDir>/repo}, hashes every staged file,
     * and atomically seals {@code run.json}.
     *
     * @param args {@code [seal, srRun, kordaRoot, upstreamRoot, gradleVersion, expectedHead]}
     * @throws IOException if staging validation or atomic manifest write fails
     */
    private static void runSeal(String[] args) throws IOException {
        if (args.length != 6) {
            throw new IllegalArgumentException("Usage: seal <srRun> <kordaRoot> <upstreamRoot> <gradleVersion> <expectedHead>");
        }
        String rawSrRun = args[1];
        Path kordaRoot = Path.of(args[2]).toAbsolutePath().normalize();
        String kordaHead = requirePreparationHead(kordaRoot, args[5]);
        Path upstreamRoot = verifyUpstreamCheckout(args[3]);
        String gradleVersion = args[4];

        JvmIdentity jdk = JvmIdentity.validateCurrent(null);
        String version = PublicationVersion.current().forCommit(kordaHead);
        Path manifestPath = WorkRoots.validateRunManifestPath(rawSrRun, kordaRoot);
        Path runDir = manifestPath.getParent();

        StagingVerifier.verifyStagedPublications(runDir, version);
        List<RunManifest.StagedFile> files = RunManifest.inventoryRepository(runDir);
        String fixtures = DigestSets.computeFixturesDigest(kordaRoot);
        String locks = DigestSets.computeLocksDigest(kordaRoot);
        QualificationTools.verify();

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
        verifyCandidate(Path.of(args[1]), kordaRoot);
    }

    /**
     * Checks the complete input set against the current checkout before and after each independent consumer.
     *
     * @param manifestPath absolute sealed run file
     * @param kordaRoot checkout used to execute the reader
     * @return verified manifest binding the checkout, reference tree, staged artifacts and executing JVM
     * @throws IOException if a required file or Git object cannot be read
     * @throws IllegalStateException if a checkout, digest or publication no longer matches the producer
     */
    private static RunManifest verifyCandidate(Path manifestPath, Path kordaRoot) throws IOException {
        RunManifest manifest = RunManifest.readAndVerify(manifestPath, kordaRoot);
        JvmIdentity.validateCurrent(manifest.tools().java());
        if (!manifest.korda().equals(requireCleanGitHead(kordaRoot))) {
            throw new IllegalStateException("Korda HEAD mismatch with sealed manifest");
        }
        if (!manifest.fixtures().equals(DigestSets.computeFixturesDigest(kordaRoot))) {
            throw new IllegalStateException("Fixture digest mismatch with sealed manifest");
        }
        if (!manifest.locks().equals(DigestSets.computeLocksDigest(kordaRoot))) {
            throw new IllegalStateException("Lock digest mismatch with sealed manifest");
        }
        verifyUpstreamCheckout(manifest.upstreamRoot());
        StagingVerifier.verifyStagedPublications(manifestPath.getParent(), manifest.version());
        return manifest;
    }

    /**
     * Creates a fresh reader directory before execution or verifies its receipt after execution.
     * The runner passes the same selector, canonical UUID and original file digest to both commands
     * and to the test JVM as {@code sr.selector}, {@code sr.attemptId} and {@code sr.manifestSha256}.
     *
     * @param args command followed by manifest path, checkout, selector, attempt UUID and manifest SHA-256
     * @throws IOException if a candidate or receipt cannot be read or an attempt directory cannot be created
     * @throws IllegalArgumentException on an unknown selector, malformed UUID or invalid command shape
     * @throws IllegalStateException on candidate drift or missing or invalid reader evidence
     */
    private static void runReader(String[] args) throws IOException {
        if (args.length != 6) {
            throw new IllegalArgumentException(
                "Usage: start-reader|finish-reader <srRun> <kordaRoot> <selector> <attemptId> <manifestSha256>");
        }
        Path manifestPath = Path.of(args[1]);
        String selector = args[3];
        if (!StagingVerifier.REQUIRED_READERS.contains(selector) && !"nativeTest".equals(selector)) {
            throw new IllegalArgumentException("Unknown reader selector: " + selector);
        }
        UUID attempt = WorkRoots.parseId(args[4]);
        String digest = args[5];
        RunManifest manifest = verifyCandidate(manifestPath, Path.of(args[2]));
        if (!digest.equals(DigestSets.sha256Hex(manifestPath))) {
            throw new IllegalStateException("Manifest SHA-256 changed for " + selector);
        }
        Path runDir = manifestPath.getParent();
        if ("start-reader".equals(args[0])) {
            WorkRoots.allocateAttemptDirectory(runDir, selector, attempt);
        } else {
            StagingVerifier.finishReader(runDir, manifest, selector, attempt, digest);
        }
    }

    /**
     * Reconciles the sealed candidate, the reviewed inventory, all seven mandatory reader receipts
     * and their evidence. Reports success only after the same reduction used by the standalone CLI.
     *
     * @param args {@code [verify-run, srRun, kordaRoot]}
     * @throws IOException if the candidate cannot be read
     * @throws IllegalStateException if a required check failed
     */
    private static void runVerifyRun(String[] args) throws IOException {
        if (args.length != 3) {
            throw new IllegalArgumentException("Usage: verify-run <srRun> <kordaRoot>");
        }
        Path kordaRoot = Path.of(args[2]).toAbsolutePath().normalize();
        Path manifestPath = Path.of(args[1]);
        var verdict = AcceptanceRunVerifier.verify(manifestPath, kordaRoot);
        if (!verdict.passed()) {
            throw new IllegalStateException("SignalR qualification failed: " + String.join(" | ", verdict.errors()));
        }
        System.out.printf(Locale.ROOT, "Verified run %s across all %d mandatory readers.%n",
            verdict.runId(), StagingVerifier.REQUIRED_READERS.size());
    }

    /**
     * Rejects a checkout change between Gradle configuration, publication preflight and manifest sealing,
     * including when both revisions would produce identical stable artifact names.
     *
     * @param kordaRoot Korda repository root
     * @param expectedHead commit selected before the producer tasks started
     * @return clean checkout SHA matching the configured source
     * @throws IOException if Git inspection fails
     */
    private static String requirePreparationHead(Path kordaRoot, String expectedHead) throws IOException {
        String head = requireCleanGitHead(kordaRoot);
        if (!head.equals(expectedHead)) {
            throw new IllegalStateException("Korda HEAD changed during preparation: expected " + expectedHead + ", got " + head);
        }
        return head;
    }

    /**
     * Verifies the Korda checkout has a clean working tree and returns its 40-char lowercase HEAD SHA.
     *
     * @param kordaRoot Korda repository root
     * @return 40-char lowercase Git HEAD SHA
     * @throws IOException if Git inspection fails or the working tree is dirty
     */
    private static String requireCleanGitHead(Path kordaRoot) throws IOException {
        String porcelain = runGitText(kordaRoot, "status", "--porcelain", "--untracked-files=all");
        if (!porcelain.isEmpty()) {
            throw new IllegalStateException("Korda checkout must be clean when preparing or reading a run");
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
        WorkRoots.rejectSymlinkComponents(upstream.resolve("src/SignalR"));
        if (!Files.isDirectory(upstream, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(upstream.resolve("src/SignalR"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("UPSTREAM is missing src/SignalR directory: " + upstream);
        }
        String head = runGitText(upstream, "rev-parse", "HEAD");
        if (!RunManifest.EXPECTED_UPSTREAM_SHA.equals(head)) {
            throw new IllegalStateException(
                "UPSTREAM HEAD mismatch: expected " + RunManifest.EXPECTED_UPSTREAM_SHA + ", got " + head);
        }
        if (!runGitText(upstream, "status", "--porcelain", "--untracked-files=all", "--", "src/SignalR").isEmpty()) {
            throw new IllegalStateException("UPSTREAM src/SignalR differs from the pinned reference");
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
