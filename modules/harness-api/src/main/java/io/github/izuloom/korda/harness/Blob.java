package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Content-addressed binary reference identified by SHA-256 digest and byte length.
 *
 * <p>Never exposes raw storage URIs.</p>
 *
 * @param algorithm the hash algorithm name, which must be {@code "SHA-256"}
 * @param digest the 64-character lowercase hexadecimal SHA-256 digest
 * @param length the nonnegative byte length of the referenced content
 */
public record Blob(String algorithm, String digest, long length) {

    /** Validates algorithm, SHA-256 digest syntax, and nonnegative length synchronously. */
    public Blob {
        Validation.requireNonBlank(algorithm, "algorithm");
        if (!"SHA-256".equals(algorithm)) {
            throw new IllegalArgumentException("algorithm must be SHA-256");
        }
        Validation.requireSha256(digest, "digest");
        Validation.requireNonNegative(length, "length");
    }
}
