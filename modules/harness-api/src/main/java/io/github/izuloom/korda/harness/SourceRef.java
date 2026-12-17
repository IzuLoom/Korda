package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Immutable version-pinned reference to a retrieval knowledge source.
 *
 * <p>Retrieval checks source version, transfer permission, and authorization both before search and
 * before disclosure. Tie-breaking in reciprocal rank fusion uses origin/source, version, and chunk ID.
 *
 * @param origin non-blank source system or repository origin
 * @param sourceId non-blank source identifier within {@code origin}
 * @param version non-blank immutable source version identifier
 * @param digest lowercase 64-character SHA-256 hex digest of the referenced source version
 */
public record SourceRef(String origin, String sourceId, String version, String digest) {
    /**
     * Validates non-blank {@code origin}, {@code sourceId}, and {@code version}, and lowercase SHA-256 {@code digest}.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code origin}, {@code sourceId}, or {@code version} is blank,
     *         or {@code digest} is not valid SHA-256 hex
     */
    public SourceRef {
        Validation.requireNonBlank(origin, "origin");
        Validation.requireNonBlank(sourceId, "sourceId");
        Validation.requireNonBlank(version, "version");
        Validation.requireSha256(digest, "digest");
    }
}
