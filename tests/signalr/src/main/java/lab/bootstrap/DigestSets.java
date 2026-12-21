package lab.bootstrap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Computes deterministic SR-LAB SHA-256 digests over tracked fixture and lock sets.
 * Sorts repository-relative POSIX paths by UTF-8 byte order and compares working bytes against Git HEAD objects.
 */
public final class DigestSets {
    /** Canonical lower-case encoding for hashes in the input set. */
    private static final HexFormat LOWER_HEX = HexFormat.of();

    /** Prevents instantiation of this utility class. */
    private DigestSets() {}

    /**
     * Computes lowercase SHA-256 hex digest of an in-memory byte array.
     *
     * @param bytes input bytes
     * @return 64-character lowercase hexadecimal digest
     */
    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return LOWER_HEX.formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    /**
     * Computes lowercase SHA-256 hex digest of a regular file without following symbolic links.
     *
     * @param file path to regular file
     * @return 64-character lowercase hexadecimal digest
     * @throws IOException if the file cannot be read or is a symlink
     */
    public static String sha256Hex(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new IllegalArgumentException("Symbolic link forbidden when hashing file: " + file);
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Expected regular file for hashing: " + file);
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            try (InputStream in = Files.newInputStream(file)) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) {
                        md.update(buf, 0, n);
                    }
                }
            }
            return LOWER_HEX.formatHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    /**
     * Computes the SR-LAB set digest for the given repository-relative POSIX paths.
     * Rejects duplicates, symlinks, control characters, unsafe paths, and working-tree drift from Git HEAD.
     *
     * @param repoRoot repository root directory
     * @param relativePosixPaths repository-relative POSIX file paths
     * @param compareAgainstGitHead when true, asserts working file bytes match {@code git cat-file blob HEAD:<path>}
     * @return 64-character lowercase SHA-256 hex digest
     * @throws IOException if reading files or querying Git fails
     */
    public static String computeSetDigest(Path repoRoot, List<String> relativePosixPaths, boolean compareAgainstGitHead)
            throws IOException {
        Set<String> seen = new HashSet<>();
        List<String> validated = new ArrayList<>(relativePosixPaths.size());
        for (String path : relativePosixPaths) {
            validateRelativePosixPath(path);
            if (!seen.add(path)) {
                throw new IllegalArgumentException("Duplicate path in digest set: " + path);
            }
            validated.add(path);
        }
        validated.sort((a, b) -> Arrays.compareUnsigned(
            a.getBytes(StandardCharsets.UTF_8),
            b.getBytes(StandardCharsets.UTF_8)));

        ByteArrayOutputStream manifestStream = new ByteArrayOutputStream();
        Path normalizedRoot = repoRoot.toAbsolutePath().normalize();
        for (String rel : validated) {
            Path resolved = resolveNoSymlink(normalizedRoot, rel);
            byte[] workingBytes = Files.readAllBytes(resolved);
            if (compareAgainstGitHead) {
                byte[] gitBytes = readGitHeadBlob(normalizedRoot, rel);
                if (!Arrays.equals(workingBytes, gitBytes)) {
                    throw new IllegalStateException(
                        "Working bytes differ from committed Git HEAD object for " + rel);
                }
            }
            String fileHash = sha256Hex(workingBytes);
            String line = fileHash + " " + rel + "\n";
            manifestStream.writeBytes(line.getBytes(StandardCharsets.UTF_8));
        }
        return sha256Hex(manifestStream.toByteArray());
    }

    /**
     * Computes the SR-LAB {@code fixtures} digest over all Git-tracked files under {@code tests/signalr/vectors/}.
     *
     * @param kordaRoot Korda repository root
     * @return 64-character lowercase SHA-256 hex digest
     * @throws IOException if Git listing or file reading fails
     */
    public static String computeFixturesDigest(Path kordaRoot) throws IOException {
        List<String> tracked = listTrackedFiles(kordaRoot, List.of("tests/signalr/vectors"));
        if (tracked.isEmpty()) {
            throw new IllegalStateException("Missing tracked SignalR fixtures in tests/signalr/vectors/");
        }
        return computeSetDigest(kordaRoot, tracked, true);
    }

    /**
     * Computes the SR-LAB {@code locks} digest over all SignalR dependency locks, verification metadata,
     * and tracked NuGet/Node lock files under the SignalR modules and lab.
     *
     * @param kordaRoot Korda repository root
     * @return 64-character lowercase SHA-256 hex digest
     * @throws IOException if Git listing or file reading fails
     */
    public static String computeLocksDigest(Path kordaRoot) throws IOException {
        List<String> candidates = listTrackedFiles(kordaRoot, List.of(
            "gradle/verification-metadata.xml",
            "modules/signalr",
            "modules/signalr-spring",
            "tests/signalr"
        ));
        List<String> lockPaths = new ArrayList<>();
        for (String path : candidates) {
            if (path.endsWith("/verification-metadata.xml")
                    || path.endsWith(".lockfile")
                    || path.endsWith("/packages.lock.json")
                    || path.endsWith("/global.json")
                    || path.endsWith("/package-lock.json")) {
                lockPaths.add(path);
            }
        }
        for (String required : List.of("gradle/verification-metadata.xml", "modules/signalr/gradle.lockfile",
                "modules/signalr-spring/gradle.lockfile", "tests/signalr/gradle.lockfile")) {
            if (!lockPaths.contains(required)) {
                throw new IllegalStateException("Missing tracked SignalR lock input: " + required);
            }
        }
        return computeSetDigest(kordaRoot, lockPaths, true);
    }

    /**
     * Lists Git-tracked files under the given pathspecs using NUL-delimited {@code git ls-files -z}.
     *
     * @param repoRoot repository root
     * @param pathspecs path prefixes to query
     * @return list of repository-relative POSIX paths
     * @throws IOException if Git execution fails
     */
    public static List<String> listTrackedFiles(Path repoRoot, List<String> pathspecs) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repoRoot.toAbsolutePath().toString());
        cmd.add("ls-files");
        cmd.add("-z");
        cmd.add("--");
        cmd.addAll(pathspecs);
        byte[] raw = runGitBytes(cmd);
        if (raw.length == 0) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == 0) {
                if (i > start) {
                    result.add(new String(raw, start, i - start, StandardCharsets.UTF_8));
                }
                start = i + 1;
            }
        }
        return result;
    }

    /**
     * Validates a single repository-relative POSIX path for control chars, backslashes, and escapes.
     *
     * @param path candidate relative path
     */
    public static void validateRelativePosixPath(String path) {
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException("Empty path forbidden in digest set");
        }
        if (path.startsWith("/") || path.endsWith("/") || path.contains("\\")) {
            throw new IllegalArgumentException("Non-POSIX or absolute path forbidden in digest set: " + path);
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Control character forbidden in digest set path");
            }
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("Unsafe path segment in digest set: " + path);
            }
        }
    }

    /**
     * Resolves a relative POSIX path below {@code root}, rejecting symbolic links at every segment.
     *
     * @param root base directory
     * @param relativePosix validated relative POSIX path
     * @return regular file path
     */
    private static Path resolveNoSymlink(Path root, String relativePosix) {
        Path cursor = root;
        for (String segment : relativePosix.split("/")) {
            cursor = cursor.resolve(segment);
            if (Files.isSymbolicLink(cursor)) {
                throw new IllegalArgumentException("Symbolic link forbidden in digest set: " + relativePosix);
            }
        }
        if (!Files.isRegularFile(cursor, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Expected regular file in digest set: " + relativePosix);
        }
        return cursor;
    }

    /**
     * Reads the exact blob bytes for {@code HEAD:<relativePath>} using {@code git --no-replace-objects cat-file}.
     *
     * @param repoRoot repository root
     * @param relativePath repository-relative path
     * @return immutable Git blob bytes
     * @throws IOException if Git command fails
     */
    private static byte[] readGitHeadBlob(Path repoRoot, String relativePath) throws IOException {
        return runGitBytes(List.of(
            "git", "--no-replace-objects", "-C", repoRoot.toAbsolutePath().toString(),
            "cat-file", "blob", "HEAD:" + relativePath
        ));
    }

    /**
     * Executes a Git command and returns its raw standard output bytes.
     *
     * @param command full argv list
     * @return stdout bytes
     * @throws IOException if execution fails or exits non-zero
     */
    private static byte[] runGitBytes(List<String> command) throws IOException {
        Process process = new ProcessBuilder(command).start();
        byte[] stdout = process.getInputStream().readAllBytes();
        byte[] stderr = process.getErrorStream().readAllBytes();
        try {
            int rc = process.waitFor();
            if (rc != 0) {
                throw new IOException("Git command failed (" + rc + "): "
                    + new String(stderr, StandardCharsets.UTF_8).trim());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for Git command", ex);
        }
        return stdout;
    }
}
