package io.github.izuloom.korda.release.internal.integrity;

import io.github.izuloom.korda.release.CandidateSet;
import io.github.izuloom.korda.release.FileEntry;
import io.github.izuloom.korda.release.internal.Validation;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Blocking read-only candidate inventory verifier and sealer backing
 * {@link CandidateSet#manifest(String, String, Path, List)}.
 */
public final class Snapshot {

    /** Prevents instantiation of this stateless candidate snapshot utility. */
    private Snapshot() {}

    /**
     * Walks {@code root} without following links, verifies exact file inventory correspondence,
     * detects symlinks, hard-link aliases, case collisions, missing or extra files, and file swaps,
     * verifies every file's byte length and SHA-256, and seals the canonical {@link CandidateSet}.
     *
     * @param releaseId stable release identifier
     * @param commit lowercase 40- or 64-hex Git commit identifier
     * @param root existing non-symlink payload directory
     * @param expected nonempty list of expected file entries
     * @return sealed immutable {@link CandidateSet}
     */
    public static CandidateSet manifest(
            String releaseId, String commit, Path root, List<FileEntry> expected) {
        Validation.requireIdentifier(releaseId, "releaseId");
        Validation.requireCommit(commit, "commit");
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(expected, "expected");
        if (expected.isEmpty()) {
            throw new IllegalArgumentException("expected entries must not be empty");
        }
        if (expected.size() > SecureFiles.MAX_CANDIDATE_FILES) {
            throw new IllegalArgumentException(
                    "Candidate exceeds maximum file count " + SecureFiles.MAX_CANDIDATE_FILES);
        }

        List<FileEntry> sortedExpected = new ArrayList<>(expected.size());
        Set<String> exactPaths = new HashSet<>(expected.size());
        Set<String> foldedPaths = new HashSet<>(expected.size());
        long expectedTotalBytes = 0L;
        for (FileEntry entry : expected) {
            Objects.requireNonNull(entry, "expected entry");
            if (!exactPaths.add(entry.path())) {
                throw new IllegalArgumentException("Duplicate expected path: " + entry.path());
            }
            String folded = entry.path().toLowerCase(Locale.ROOT);
            if (!foldedPaths.add(folded)) {
                throw new IllegalArgumentException("Case-folded path collision in expected entries: " + entry.path());
            }
            try {
                expectedTotalBytes = Math.addExact(expectedTotalBytes, entry.size());
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException("Candidate total byte count overflow", ex);
            }
            if (expectedTotalBytes > SecureFiles.MAX_CANDIDATE_TOTAL_BYTES) {
                throw new IllegalArgumentException("Candidate total size exceeds 4 GiB limit");
            }
            sortedExpected.add(entry);
        }
        sortedExpected.sort((a, b) -> Validation.compareUtf8(a.path(), b.path()));

        Path realRoot;
        try {
            realRoot = SecureFiles.requireExistingDirectory(root, "root");
        } catch (IOException ex) {
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("Candidate root does not exist: " + root, ex);
            }
            if (Files.isSymbolicLink(root)) {
                throw new IllegalArgumentException("Candidate root must not be a symbolic link: " + root, ex);
            }
            throw new UncheckedIOException("Unable to inspect candidate root: " + root, ex);
        }

        Map<String, Path> discovered = new LinkedHashMap<>();
        Set<String> discoveredFolded = new HashSet<>();
        Set<Object> seenFileKeys = new HashSet<>();
        walkStrict(realRoot, realRoot, "", 0, discovered, discoveredFolded, seenFileKeys);

        if (discovered.size() != sortedExpected.size() || !discovered.keySet().equals(exactPaths)) {
            Set<String> missing = new HashSet<>(exactPaths);
            missing.removeAll(discovered.keySet());
            Set<String> extra = new HashSet<>(discovered.keySet());
            extra.removeAll(exactPaths);
            throw new IllegalArgumentException(
                    "Candidate inventory mismatch: missing=" + missing + ", unexpected=" + extra);
        }

        long observedTotalBytes = 0L;
        Map<Object, String> hashedKeys = new HashMap<>();
        for (FileEntry entry : sortedExpected) {
            Path filePath = discovered.get(entry.path());
            SecureFiles.FileHash hash;
            try {
                hash = SecureFiles.streamHashRegularFile(
                        filePath, SecureFiles.MAX_CANDIDATE_TOTAL_BYTES - observedTotalBytes);
            } catch (IOException ex) {
                String msg = ex.getMessage() == null ? "" : ex.getMessage();
                if (msg.contains("Symbolic link") || msg.contains("Hard-link") || msg.contains("Not a plain regular file")) {
                    throw new IllegalArgumentException(msg, ex);
                }
                throw new UncheckedIOException("Failed to verify candidate file " + entry.path(), ex);
            }
            if (hash.fileKey() != null) {
                String prior = hashedKeys.put(hash.fileKey(), entry.path());
                if (prior != null) {
                    throw new IllegalArgumentException(
                            "Hard-link alias detected between " + prior + " and " + entry.path());
                }
            }
            observedTotalBytes += hash.size();
            if (hash.size() != entry.size()) {
                throw new IllegalArgumentException(
                        "File size mismatch for " + entry.path() + ": expected " + entry.size() + " got " + hash.size());
            }
            if (!hash.sha256().equals(entry.sha256())) {
                throw new IllegalArgumentException(
                        "SHA-256 mismatch for " + entry.path() + ": expected " + entry.sha256() + " got " + hash.sha256());
            }
        }

        String digest = CanonicalDigest.candidateDigest(releaseId, commit, sortedExpected);
        return new CandidateSet(releaseId, commit, sortedExpected, digest);
    }

    /**
     * Recursively enumerates all regular files under {@code current} without following symbolic
     * links, enforcing depth, file count, case-collision, and alias constraints.
     *
     * @param realRoot canonical root directory
     * @param current current directory being enumerated
     * @param prefix relative POSIX prefix for {@code current}
     * @param depth current directory nesting depth
     * @param discovered output map of relative POSIX path to regular file path
     * @param discoveredFolded set of case-folded paths for collision detection
     * @param seenFileKeys set of observed platform file keys for alias detection
     */
    private static void walkStrict(
            Path realRoot,
            Path current,
            String prefix,
            int depth,
            Map<String, Path> discovered,
            Set<String> discoveredFolded,
            Set<Object> seenFileKeys) {
        if (depth > Validation.MAX_PATH_DEPTH) {
            throw new IllegalArgumentException("Candidate directory depth exceeds " + Validation.MAX_PATH_DEPTH);
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(current)) {
            for (Path child : stream) {
                String name = child.getFileName().toString();
                if (name.indexOf('\\') >= 0 || name.indexOf('/') >= 0 || ".".equals(name) || "..".equals(name)) {
                    throw new IllegalArgumentException("Invalid filename in candidate tree: " + name);
                }
                String rel = prefix.isEmpty() ? name : prefix + "/" + name;
                BasicFileAttributes attrs =
                        Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    throw new IllegalArgumentException("Symbolic link or special file forbidden in candidate: " + rel);
                }
                if (attrs.isDirectory()) {
                    walkStrict(realRoot, child, rel, depth + 1, discovered, discoveredFolded, seenFileKeys);
                } else if (attrs.isRegularFile()) {
                    if (depth + 1 > Validation.MAX_PATH_DEPTH) {
                        throw new IllegalArgumentException("Candidate file depth exceeds " + Validation.MAX_PATH_DEPTH);
                    }
                    if (discovered.size() >= SecureFiles.MAX_CANDIDATE_FILES) {
                        throw new IllegalArgumentException(
                                "Candidate exceeds maximum file count " + SecureFiles.MAX_CANDIDATE_FILES);
                    }
                    try {
                        SecureFiles.requireNoHardLinkAlias(child);
                    } catch (IOException ex) {
                        throw new IllegalArgumentException("Hard-link alias forbidden in candidate: " + rel, ex);
                    }
                    if (attrs.fileKey() != null && !seenFileKeys.add(attrs.fileKey())) {
                        throw new IllegalArgumentException("Duplicate filesystem object alias in candidate: " + rel);
                    }
                    String folded = rel.toLowerCase(Locale.ROOT);
                    if (!discoveredFolded.add(folded)) {
                        throw new IllegalArgumentException("Case-folded path collision in candidate: " + rel);
                    }
                    if (!child.normalize().startsWith(realRoot)) {
                        throw new IllegalArgumentException("Candidate file escapes root: " + rel);
                    }
                    discovered.put(rel, child);
                } else {
                    throw new IllegalArgumentException("Unsupported filesystem entry in candidate: " + rel);
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed enumerating candidate directory " + current, ex);
        }
    }
}
