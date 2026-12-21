package lab.stage;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JvmIdentity;
import lab.bootstrap.PublicationVersion;
import lab.bootstrap.RunManifest;
import lab.bootstrap.WorkRoots;

/**
 * Immutable SR-LAB stage manifest writer, parser, and candidate provenance verifier.
 * Enforces local-only staging destinations, clean Git worktrees, exclusive run roots,
 * atomic manifest sealing, producer JDK 27 agreement, and runtime class-origin checks.
 */
public final class StageManifest {
    /** Exact 40-character lowercase hexadecimal Git SHA pattern. */
    private static final Pattern HEX_40 = Pattern.compile("^[0-9a-f]{40}$");
    /** Exact 64-character lowercase hexadecimal SHA-256 digest pattern. */
    private static final Pattern HEX_64 = Pattern.compile("^[0-9a-f]{64}$");

    /** Prevents instantiation of this stateless staging utility class. */
    private StageManifest() {}

    /**
     * Validates that a publication repository URI targets strictly the owned local {@code repo} directory
     * with the {@code file} scheme and no remote host, query, fragment, or symlink traversal.
     *
     * @param repositoryUri candidate publication repository URI
     * @param expectedRepoDir owned staging repository directory under the exclusive run root
     * @return real normalized local path matching {@code expectedRepoDir}
     * @throws IOException if filesystem path inspection fails
     * @throws IllegalArgumentException if the URI is nonlocal, malformed, or outside {@code expectedRepoDir}
     */
    public static Path validateLocalStagingUri(URI repositoryUri, Path expectedRepoDir) throws IOException {
        if (repositoryUri == null) {
            throw new IllegalArgumentException("Publication repository URI must not be null");
        }
        if (expectedRepoDir == null) {
            throw new IllegalArgumentException("Expected staging repository directory must not be null");
        }
        if (repositoryUri.isOpaque() || !"file".equals(repositoryUri.getScheme())) {
            throw new IllegalArgumentException(
                "Publication repository URI must use the local file scheme: " + repositoryUri);
        }
        if (hasText(repositoryUri.getHost())
                || hasText(repositoryUri.getRawAuthority())
                || hasText(repositoryUri.getRawUserInfo())
                || repositoryUri.getPort() != -1
                || repositoryUri.getRawQuery() != null
                || repositoryUri.getRawFragment() != null) {
            throw new IllegalArgumentException(
                "Publication repository URI must not include host, authority, userInfo, port, query, or fragment: "
                    + repositoryUri);
        }
        String rawPath = repositoryUri.getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            throw new IllegalArgumentException("Publication repository URI must carry an absolute path: " + repositoryUri);
        }
        for (int i = 0; i < rawPath.length(); i++) {
            char c = rawPath.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Control character forbidden in repository URI path");
            }
        }
        Path uriPath;
        try {
            uriPath = Path.of(repositoryUri);
        } catch (IllegalArgumentException | FileSystemNotFoundException ex) {
            throw new IllegalArgumentException("Invalid local file repository URI: " + repositoryUri, ex);
        }
        if (!uriPath.isAbsolute()) {
            throw new IllegalArgumentException("Repository URI must resolve to an absolute path: " + repositoryUri);
        }
        for (Path part : uriPath) {
            String segment = part.toString();
            if (".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException(
                    "Unnormalized path segment forbidden in repository URI: " + repositoryUri);
            }
        }
        Path normalizedExpected = expectedRepoDir.toAbsolutePath().normalize();
        WorkRoots.rejectSymlinkComponents(uriPath);
        WorkRoots.rejectSymlinkComponents(normalizedExpected);

        if (Files.exists(normalizedExpected, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.exists(uriPath, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException(
                    "Repository URI target does not exist at expected directory: " + uriPath);
            }
            Path realUri = uriPath.toRealPath();
            Path realExpected = normalizedExpected.toRealPath();
            if (!realUri.equals(realExpected)) {
                throw new IllegalArgumentException(
                    "Publication repository URI (" + realUri + ") does not match expected directory ("
                        + realExpected + ")");
            }
            return realUri;
        }

        Path normalizedUri = uriPath.toAbsolutePath().normalize();
        if (!normalizedUri.equals(normalizedExpected)) {
            throw new IllegalArgumentException(
                "Publication repository URI (" + normalizedUri + ") does not match expected directory ("
                    + normalizedExpected + ")");
        }
        return normalizedUri;
    }

    /**
     * Acquires a brand-new exclusive run root outside the Korda checkout, rejecting reused output trees,
     * symlinks, and leftover unsealed temporary manifests.
     *
     * @param manifestPath target absolute path ending in {@code run.json}
     * @param kordaRoot root directory of the Korda Git checkout
     * @return newly created exclusive run root directory containing {@code repo/} and {@code results/}
     * @throws IOException if directory acquisition fails
     */
    public static Path acquireExclusiveRunRoot(Path manifestPath, Path kordaRoot) throws IOException {
        if (manifestPath == null) {
            throw new IllegalArgumentException("Manifest path must not be null");
        }
        if (kordaRoot == null) {
            throw new IllegalArgumentException("Korda checkout root must not be null");
        }
        Path validated = WorkRoots.validateRunManifestPath(manifestPath.toString(), kordaRoot);
        Path runDir = validated.getParent();
        if (Files.isSymbolicLink(runDir)) {
            throw new IllegalStateException("Run root must not be a symbolic link: " + runDir);
        }
        if (Files.exists(runDir, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isDirectory(runDir, LinkOption.NOFOLLOW_LINKS) && hasUnsealedTempManifest(runDir)) {
                throw new IllegalStateException(
                    "Refusing to reuse run directory containing unsealed run.json.tmp* files: " + runDir);
            }
            throw new IllegalStateException(
                "Exclusive run directory already exists (reused output tree rejected): " + runDir);
        }
        return WorkRoots.acquireExclusiveRunDirectory(validated, kordaRoot);
    }

    /**
     * Validates clean Korda HEAD, pinned upstream checkout, staged two-family publications,
     * and atomically writes and re-verifies {@code run.json}.
     *
     * @param manifestPath target absolute path to {@code run.json} inside an acquired run directory
     * @param kordaRoot clean Korda repository root
     * @param upstreamRoot verified ASP.NET Core 11.0.1 sparse checkout root
     * @param gradleVersion Gradle wrapper version string (must be {@code 9.8.1})
     * @return sealed and re-verified immutable manifest
     * @throws IOException if validation, hashing, or atomic sealing fails
     */
    public static RunManifest sealAndVerify(
            Path manifestPath,
            Path kordaRoot,
            Path upstreamRoot,
            String gradleVersion) throws IOException {
        if (manifestPath == null || kordaRoot == null || upstreamRoot == null || gradleVersion == null) {
            throw new IllegalArgumentException("Manifest path, kordaRoot, upstreamRoot, and gradleVersion are required");
        }
        Path normalizedKorda = kordaRoot.toAbsolutePath().normalize();
        Path validatedManifest = WorkRoots.validateRunManifestPath(manifestPath.toString(), normalizedKorda);
        Path runDir = validatedManifest.getParent();
        if (!Files.isDirectory(runDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Run directory does not exist for sealing: " + runDir);
        }
        if (Files.exists(validatedManifest, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Manifest is already sealed and immutable: " + validatedManifest);
        }
        if (hasUnsealedTempManifest(runDir)) {
            throw new IllegalStateException("Found leftover unsealed run.json.tmp* file in " + runDir);
        }

        String kordaHead = requireCleanGitHead(normalizedKorda);
        Path verifiedUpstream = verifyUpstreamCheckout(upstreamRoot);
        JvmIdentity jdk = JvmIdentity.validateCurrent(null);

        String version = PublicationVersion.current().forCommit(kordaHead);
        PublicationStageVerifier.verify(runDir, version, normalizedKorda);
        List<RunManifest.StagedFile> files = RunManifest.inventoryRepository(runDir);
        String fixtures = DigestSets.computeFixturesDigest(normalizedKorda);
        String locks = DigestSets.computeLocksDigest(normalizedKorda);

        RunManifest manifest = new RunManifest(
            1,
            UUID.randomUUID().toString(),
            kordaHead,
            RunManifest.EXPECTED_UPSTREAM_SHA,
            verifiedUpstream.toString(),
            version,
            "repo",
            files,
            new RunManifest.Tools(gradleVersion, jdk.formatToolsJava(), "11.0.101", "11.0.1", "24.23.0"),
            new RunManifest.Producer(
                System.getProperty("os.name", "unknown"),
                System.getProperty("os.arch", "unknown")),
            114514L,
            fixtures,
            locks
        );
        RunManifest.writeAtomically(validatedManifest, manifest);
        return verifySealedCandidate(validatedManifest, normalizedKorda);
    }

    /**
     * Parses strict SR-LAB manifest JSON, rejecting missing, unknown, duplicate, or malformed fields.
     *
     * @param json UTF-8 manifest JSON text
     * @return validated immutable manifest
     */
    public static RunManifest parseStrict(String json) {
        return RunManifest.parse(json);
    }

    /**
     * Formats an immutable manifest into canonical deterministic UTF-8 JSON ending with LF.
     *
     * @param manifest validated manifest instance
     * @return canonical UTF-8 JSON representation
     */
    public static String formatCanonical(RunManifest manifest) {
        if (manifest == null) {
            throw new IllegalArgumentException("Manifest must not be null");
        }
        return manifest.toJson();
    }

    /**
     * Verifies an existing sealed {@code run.json}, its staged repository integrity, publication descriptors,
     * clean Korda checkout, pinned upstream tree, and executing GA JDK 27 agreement.
     *
     * @param manifestPath absolute path to sealed {@code run.json}
     * @param kordaRoot Korda repository root
     * @return verified immutable manifest
     * @throws IOException if reading or verification fails
     */
    public static RunManifest verifySealedCandidate(Path manifestPath, Path kordaRoot) throws IOException {
        if (manifestPath == null || kordaRoot == null) {
            throw new IllegalArgumentException("Manifest path and kordaRoot must not be null");
        }
        Path normalizedKorda = kordaRoot.toAbsolutePath().normalize();
        RunManifest manifest = RunManifest.readAndVerify(manifestPath, normalizedKorda);
        JvmIdentity.validateCurrent(manifest.tools().java());

        String currentHead = requireCleanGitHead(normalizedKorda);
        if (!manifest.korda().equals(currentHead)) {
            throw new IllegalStateException(
                "Korda HEAD mismatch with sealed manifest: expected " + manifest.korda() + ", got " + currentHead);
        }
        String currentFixtures = DigestSets.computeFixturesDigest(normalizedKorda);
        if (!manifest.fixtures().equals(currentFixtures)) {
            throw new IllegalStateException(
                "Fixtures digest mismatch: expected " + manifest.fixtures() + ", got " + currentFixtures);
        }
        String currentLocks = DigestSets.computeLocksDigest(normalizedKorda);
        if (!manifest.locks().equals(currentLocks)) {
            throw new IllegalStateException(
                "Locks digest mismatch: expected " + manifest.locks() + ", got " + currentLocks);
        }
        verifyUpstreamCheckout(Path.of(manifest.upstreamRoot()));
        Path runDir = manifestPath.toAbsolutePath().normalize().getParent();
        if (hasUnsealedTempManifest(runDir)) {
            throw new IllegalStateException("Unexpected leftover unsealed run.json.tmp* file in " + runDir);
        }
        PublicationStageVerifier.verify(runDir, manifest.version(), normalizedKorda);
        return manifest;
    }

    /**
     * Looks up a required staged artifact or descriptor entry in the manifest inventory.
     *
     * @param manifest verified immutable manifest
     * @param artifactId publication artifact ID ({@code signalr} or {@code signalr-spring})
     * @param suffix exact filename suffix (e.g., {@code .jar}, {@code -sources.jar}, {@code .pom}, {@code .module})
     * @return matching staged file entry
     */
    public static RunManifest.StagedFile lookupArtifact(RunManifest manifest, String artifactId, String suffix) {
        if (manifest == null) {
            throw new IllegalArgumentException("Manifest must not be null");
        }
        if (artifactId == null || artifactId.isBlank()) {
            throw new IllegalArgumentException("Artifact ID must not be blank");
        }
        if (suffix == null || suffix.isEmpty()) {
            throw new IllegalArgumentException("Artifact suffix must not be empty");
        }
        String expectedPath = "repo/io/github/izuloom/korda/" + artifactId + "/" + manifest.version()
            + "/" + artifactId + "-" + manifest.version() + suffix;
        for (RunManifest.StagedFile entry : manifest.files()) {
            if (expectedPath.equals(entry.path())) {
                return entry;
            }
        }
        throw new IllegalStateException("Missing staged artifact entry in manifest: " + expectedPath);
    }

    /**
     * Verifies that the runtime {@link java.security.CodeSource} of {@code loadedType} resolves to a regular JAR
     * matching {@code expectedJarPath} (if supplied) and exact SHA-256 {@code expectedSha256}.
     *
     * @param loadedType runtime class whose code-source JAR is audited
     * @param expectedJarPath optional exact expected JAR file path, or {@code null} to verify digest only
     * @param expectedSha256 expected 64-character lowercase SHA-256 hex digest
     * @return verified code-source JAR path
     * @throws IOException if reading or hashing the loaded JAR fails
     */
    public static Path verifyLoadedClassOrigin(Class<?> loadedType, Path expectedJarPath, String expectedSha256)
            throws IOException {
        if (loadedType == null) {
            throw new IllegalArgumentException("loadedType must not be null");
        }
        if (expectedSha256 == null || !HEX_64.matcher(expectedSha256).matches()) {
            throw new IllegalArgumentException("expectedSha256 must be 64-character lowercase hex: " + expectedSha256);
        }
        ProtectionDomain domain = loadedType.getProtectionDomain();
        CodeSource source = domain == null ? null : domain.getCodeSource();
        URL location = source == null ? null : source.getLocation();
        if (location == null) {
            throw new IllegalStateException("Class has no resolvable CodeSource location: " + loadedType.getName());
        }
        Path actualPath;
        try {
            actualPath = Path.of(location.toURI()).toAbsolutePath().normalize();
        } catch (URISyntaxException | IllegalArgumentException | FileSystemNotFoundException ex) {
            throw new IllegalStateException(
                "CodeSource location is not a local filesystem path for " + loadedType.getName() + ": " + location, ex);
        }
        WorkRoots.rejectSymlinkComponents(actualPath);
        if (!Files.isRegularFile(actualPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException(
                "Loaded class origin must be a regular JAR file, not a directory or missing path: " + actualPath);
        }
        Path realActual = actualPath.toRealPath();
        if (expectedJarPath != null) {
            Path normalizedExpected = expectedJarPath.toAbsolutePath().normalize();
            WorkRoots.rejectSymlinkComponents(normalizedExpected);
            if (!Files.isRegularFile(normalizedExpected, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Expected JAR path is not a regular file: " + normalizedExpected);
            }
            Path realExpected = normalizedExpected.toRealPath();
            if (!realActual.equals(realExpected)) {
                throw new IllegalStateException(
                    "Loaded class origin mismatch for " + loadedType.getName()
                        + ": expected " + realExpected + ", got " + realActual);
            }
        }
        String actualSha = DigestSets.sha256Hex(realActual);
        if (!expectedSha256.equals(actualSha)) {
            throw new IllegalStateException(
                "Loaded class origin SHA-256 mismatch for " + loadedType.getName()
                    + ": expected " + expectedSha256 + ", got " + actualSha);
        }
        return realActual;
    }

    /**
     * Checks whether a string is non-null and non-empty.
     *
     * @param value candidate string
     * @return {@code true} if non-null and non-empty
     */
    private static boolean hasText(String value) {
        return value != null && !value.isEmpty();
    }

    /**
     * Checks whether any leftover {@code run.json.tmp*} file exists directly inside {@code runDir}.
     *
     * @param runDir run directory to inspect
     * @return {@code true} if an unsealed temporary manifest file is present
     * @throws IOException if directory listing fails
     */
    private static boolean hasUnsealedTempManifest(Path runDir) throws IOException {
        try (var entries = Files.list(runDir)) {
            return entries.anyMatch(p -> p.getFileName().toString().startsWith("run.json.tmp"));
        }
    }

    /**
     * Verifies that the Korda checkout has a clean Git working tree and returns its 40-char lowercase HEAD SHA.
     *
     * @param kordaRoot Korda repository root
     * @return 40-character lowercase Git HEAD commit SHA
     * @throws IOException if Git inspection fails
     */
    private static String requireCleanGitHead(Path kordaRoot) throws IOException {
        String porcelain = runGitText(kordaRoot, "status", "--porcelain", "--untracked-files=all");
        if (!porcelain.isEmpty()) {
            throw new IllegalStateException(
                "Korda checkout worktree must be clean (no tracked or untracked changes): " + kordaRoot);
        }
        String head = runGitText(kordaRoot, "rev-parse", "HEAD");
        if (!HEX_40.matcher(head).matches()) {
            throw new IllegalStateException("Malformed Korda HEAD SHA: " + head);
        }
        return head;
    }

    /**
     * Verifies that {@code upstreamRoot} points to the pinned ASP.NET Core 11.0.1 commit with a clean {@code src/SignalR}.
     *
     * @param upstreamRoot candidate upstream checkout root
     * @return canonical real path to the verified upstream checkout
     * @throws IOException if path checks or Git commands fail
     */
    private static Path verifyUpstreamCheckout(Path upstreamRoot) throws IOException {
        if (!upstreamRoot.isAbsolute()) {
            throw new IllegalStateException("Upstream checkout path must be absolute: " + upstreamRoot);
        }
        WorkRoots.rejectSymlinkComponents(upstreamRoot.resolve("src/SignalR"));
        if (!Files.isDirectory(upstreamRoot, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(upstreamRoot.resolve("src/SignalR"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Upstream checkout is missing src/SignalR: " + upstreamRoot);
        }
        String head = runGitText(upstreamRoot, "rev-parse", "HEAD");
        if (!RunManifest.EXPECTED_UPSTREAM_SHA.equals(head)) {
            throw new IllegalStateException(
                "Upstream HEAD mismatch: expected " + RunManifest.EXPECTED_UPSTREAM_SHA + ", got " + head);
        }
        String status = runGitText(upstreamRoot, "status", "--porcelain", "--untracked-files=all", "--", "src/SignalR");
        if (!status.isEmpty()) {
            throw new IllegalStateException("Upstream src/SignalR has uncommitted modifications: " + upstreamRoot);
        }
        return upstreamRoot.toRealPath();
    }

    /**
     * Executes a Git command in {@code repoDir} and returns trimmed UTF-8 standard output.
     *
     * @param repoDir repository root directory
     * @param gitArgs Git subcommand and flags
     * @return trimmed UTF-8 output
     * @throws IOException if Git fails or is interrupted
     */
    private static String runGitText(Path repoDir, String... gitArgs) throws IOException {
        String[] command = new String[gitArgs.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = repoDir.toAbsolutePath().toString();
        System.arraycopy(gitArgs, 0, command, 3, gitArgs.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        try {
            int rc = process.waitFor();
            if (rc != 0) {
                throw new IOException("git " + String.join(" ", gitArgs) + " failed (" + rc + "): " + output);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for git " + String.join(" ", gitArgs), ex);
        }
        return output;
    }
}
