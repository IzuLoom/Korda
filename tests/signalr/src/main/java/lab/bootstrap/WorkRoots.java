package lab.bootstrap;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Validates private laboratory work roots and atomically acquires exclusive run directories per SR-LAB and SR-B02.
 */
public final class WorkRoots {
    /** Single portable directory name for a reader selector. */
    private static final Pattern SAFE_SELECTOR = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$");

    /** Prevents instantiation of this utility class. */
    private WorkRoots() {}

    /**
     * Validates that a {@code -PsrRun} manifest path is absolute, free of control characters and symlinks,
     * and strictly outside the Korda repository checkout.
     *
     * @param rawManifestPath raw string passed via {@code -PsrRun}
     * @param kordaCheckoutRoot root directory of the Korda checkout
     * @return normalized absolute path to the manifest file
     * @throws IOException if filesystem path inspection fails
     */
    public static Path validateRunManifestPath(String rawManifestPath, Path kordaCheckoutRoot) throws IOException {
        if (rawManifestPath == null || rawManifestPath.isBlank()) {
            throw new IllegalArgumentException("Missing required -PsrRun=<absolute-path-to-run.json>");
        }
        for (int i = 0; i < rawManifestPath.length(); i++) {
            char c = rawManifestPath.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Control character forbidden in -PsrRun path");
            }
        }
        Path rawPath = Path.of(rawManifestPath);
        if (!rawPath.isAbsolute()) {
            throw new IllegalArgumentException("-PsrRun must be an absolute path: " + rawManifestPath);
        }
        for (Path part : rawPath) {
            String segment = part.toString();
            if (".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("Unnormalized path segment forbidden in -PsrRun: " + rawManifestPath);
            }
        }
        Path fileName = rawPath.getFileName();
        if (fileName == null || !fileName.toString().equals("run.json")) {
            throw new IllegalArgumentException("-PsrRun must name a 'run.json' manifest file: " + rawManifestPath);
        }
        Path runDir = rawPath.getParent();
        if (runDir == null || runDir.getParent() == null) {
            throw new IllegalArgumentException("-PsrRun must reside inside a dedicated run directory: " + rawManifestPath);
        }

        rejectSymlinkComponents(rawPath);

        Path checkoutReal = kordaCheckoutRoot.toAbsolutePath().normalize().toRealPath();
        Path normalizedRunDir = runDir.normalize();
        if (normalizedRunDir.startsWith(checkoutReal) || checkoutReal.startsWith(normalizedRunDir)) {
            throw new IllegalArgumentException(
                "-PsrRun must be outside the Korda checkout (" + checkoutReal + "): " + rawManifestPath);
        }
        Path existingAncestor = findDeepestExistingAncestor(runDir);
        if (existingAncestor != null) {
            Path realAncestor = existingAncestor.toRealPath();
            Path remainder = existingAncestor.relativize(runDir);
            Path resolvedRunDir = realAncestor.resolve(remainder).normalize();
            if (resolvedRunDir.startsWith(checkoutReal) || checkoutReal.startsWith(resolvedRunDir)) {
                throw new IllegalArgumentException(
                    "-PsrRun resolves inside the Korda checkout (" + checkoutReal + "): " + rawManifestPath);
            }
        }
        return rawPath;
    }

    /**
     * Atomically acquires an exclusive new run directory for {@code prepareRun}.
     * Fails closed if the directory already exists, is partially populated, or races with another producer.
     *
     * @param manifestPath validated absolute path to {@code run.json}
     * @param kordaCheckoutRoot root directory of the Korda checkout
     * @return newly created exclusive run directory
     * @throws IOException if the directory already exists, parent is missing, or creation fails
     */
    public static Path acquireExclusiveRunDirectory(Path manifestPath, Path kordaCheckoutRoot) throws IOException {
        Path validated = validateRunManifestPath(manifestPath.toString(), kordaCheckoutRoot);
        Path runDir = validated.getParent();
        Path parentRoot = runDir.getParent();
        if (!Files.exists(parentRoot, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(parentRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException(
                "Caller-owned parent temporary root must already exist as a regular directory: " + parentRoot);
        }
        rejectSymlinkComponents(runDir);
        try {
            Files.createDirectory(runDir);
        } catch (FileAlreadyExistsException ex) {
            throw new IllegalStateException(
                "Exclusive run directory already exists (competing producer or partial retry rejected): " + runDir, ex);
        }
        Files.createDirectory(runDir.resolve("repo"));
        Files.createDirectory(runDir.resolve("results"));
        return runDir;
    }

    /**
     * Verifies that a reader's {@code -PsrRun} points to an existing sealed regular {@code run.json} file.
     * Rejects missing manifests, symbolic links, and unsealed temporary manifests.
     *
     * @param rawManifestPath raw {@code -PsrRun} path
     * @param kordaCheckoutRoot root directory of the Korda checkout
     * @return verified path to the existing regular {@code run.json} file
     * @throws IOException if path validation fails
     */
    public static Path requireExistingSealedManifest(String rawManifestPath, Path kordaCheckoutRoot) throws IOException {
        Path validated = validateRunManifestPath(rawManifestPath, kordaCheckoutRoot);
        if (Files.isSymbolicLink(validated)) {
            throw new IllegalStateException("Manifest must not be a symbolic link: " + validated);
        }
        if (!Files.exists(validated, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(validated, LinkOption.NOFOLLOW_LINKS)) {
            Path runDir = validated.getParent();
            boolean hasTemp = false;
            if (runDir != null && Files.isDirectory(runDir, LinkOption.NOFOLLOW_LINKS)) {
                try (var stream = Files.list(runDir)) {
                    hasTemp = stream.anyMatch(p -> p.getFileName().toString().startsWith("run.json.tmp"));
                }
            }
            if (hasTemp) {
                throw new IllegalStateException(
                    "Found unsealed temporary manifest without final run.json (interrupted prepareRun): " + validated);
            }
            throw new IllegalStateException("Missing sealed run manifest: " + validated);
        }
        return validated;
    }

    /**
     * Allocates an isolated attempt directory under {@code <runDir>/results/<selector>/<attemptId>}.
     *
     * @param runDir verified run root directory
     * @param selector lab selector task name
     * @param attemptId unique attempt UUID
     * @return newly created private attempt directory
     * @throws IOException if creation fails or directory already exists
     */
    public static Path allocateAttemptDirectory(Path runDir, String selector, UUID attemptId) throws IOException {
        if (selector == null || !SAFE_SELECTOR.matcher(selector).matches()) {
            throw new IllegalArgumentException("Invalid selector name: " + selector);
        }
        if (attemptId == null) {
            throw new IllegalArgumentException("Attempt UUID must not be null");
        }
        Path resultsDir = runDir.resolve("results");
        Path selectorDir = resultsDir.resolve(selector);
        rejectSymlinkComponents(selectorDir);
        if (!Files.isDirectory(resultsDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing results directory in sealed run: " + resultsDir);
        }
        Files.createDirectories(selectorDir);
        rejectSymlinkComponents(selectorDir);
        Path attemptDir = selectorDir.resolve(attemptId.toString());
        Files.createDirectory(attemptDir);
        return attemptDir;
    }

    /**
     * Requires the full UUID representation used by on-disk run and attempt identities.
     *
     * @param value raw identity from a manifest, command line or directory entry
     * @return parsed UUID with no omitted digits
     * @throws IllegalArgumentException if the UUID is missing, abbreviated or noncanonical
     */
    static UUID parseId(String value) {
        UUID id = value == null ? null : UUID.fromString(value);
        if (id == null || !id.toString().equals(value)) {
            throw new IllegalArgumentException("Expected a canonical UUID: " + value);
        }
        return id;
    }

    /**
     * Walks every prefix component of the path and fails if any existing component is a symbolic link.
     *
     * @param path absolute path to inspect
     */
    public static void rejectSymlinkComponents(Path path) {
        Path current = path.getRoot();
        if (current == null) {
            throw new IllegalArgumentException("Path must be absolute: " + path);
        }
        for (Path part : path) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("Symbolic link component forbidden in path: " + current);
            }
        }
    }

    /**
     * Finds the deepest ancestor directory of {@code path} that currently exists on disk.
     *
     * @param path target path
     * @return deepest existing ancestor, or null if none exists
     */
    private static Path findDeepestExistingAncestor(Path path) {
        Path cursor = path;
        while (cursor != null) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                return cursor;
            }
            cursor = cursor.getParent();
        }
        return null;
    }
}
