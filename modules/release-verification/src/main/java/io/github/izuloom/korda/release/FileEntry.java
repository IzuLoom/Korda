package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;

/**
 * One immutable payload entry in a {@link CandidateSet} inventory.
 *
 * <p>Rejects absolute paths, empty, dot, parent, and backslash segments, property substitutions,
 * dynamic versions, and snapshots. Instances are immutable and thread-safe, with standard
 * component-based {@code equals}, {@code hashCode}, and {@code toString}.
 *
 * @param path normalized nonempty relative POSIX path within the candidate root
 * @param gav exact immutable three-part Maven coordinate {@code group:artifact:version}
 * @param classifier artifact classifier identifier, or empty string when absent
 * @param size nonnegative raw byte length
 * @param sha256 lowercase 64-hex SHA-256 digest of the raw file bytes
 */
public record FileEntry(String path, String gav, String classifier, long size, String sha256) {

    /**
     * Validates path, immutable GAV, classifier, nonnegative size, and SHA-256 digest.
     *
     * @param path normalized nonempty relative POSIX path
     * @param gav exact immutable {@code group:artifact:version}
     * @param classifier classifier identifier or empty string
     * @param size nonnegative byte length
     * @param sha256 lowercase 64-hex SHA-256 digest
     * @throws NullPointerException if any string component is null
     * @throws IllegalArgumentException if any component fails shape, coordinate, or range checks
     */
    public FileEntry {
        Validation.requireRelativePosixPath(path, "path");
        Validation.requireImmutableGav(gav);
        Validation.requireClassifier(classifier);
        if (size < 0L) {
            throw new IllegalArgumentException("size must be nonnegative: " + size);
        }
        Validation.requireSha256(sha256, "sha256");
    }
}
