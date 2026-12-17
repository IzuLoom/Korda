package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;
import java.util.Objects;

/**
 * Addresses immutable raw content bytes by algorithm {@code sha256}, lowercase digest, and
 * nonnegative byte length.
 *
 * <p>Digests are computed over raw bytes prior to any decoding; empty blobs carry the empty SHA-256
 * digest with length zero.
 *
 * @param algorithm digest algorithm name, which must be {@code "sha256"}
 * @param digest 64 lowercase hexadecimal characters representing the SHA-256 digest
 * @param length nonnegative raw byte length
 */
public record BlobRef(String algorithm, String digest, long length) {
    /**
     * Validates algorithm {@code sha256}, 64-character lowercase hex digest, and nonnegative length.
     *
     * @throws NullPointerException if {@code algorithm} or {@code digest} is null
     * @throws IllegalArgumentException if {@code algorithm} is not {@code "sha256"}, {@code digest} is malformed, or {@code length < 0}
     */
    public BlobRef {
        Objects.requireNonNull(algorithm, "algorithm");
        if (!"sha256".equals(algorithm)) {
            throw new IllegalArgumentException("algorithm must be sha256");
        }
        SegmentRules.requireHex64(digest, "digest");
        if (length < 0L) {
            throw new IllegalArgumentException("length must be nonnegative");
        }
    }

    /**
     * Renders this blob reference in redacted form.
     *
     * @return {@code "BlobRef[redacted]"}
     */
    @Override
    public final String toString() {
        return "BlobRef[redacted]";
    }
}
