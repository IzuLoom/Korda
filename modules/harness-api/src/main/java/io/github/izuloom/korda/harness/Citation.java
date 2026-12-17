package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Verifiable source citation referencing a specific chunk, location, and quoted content digest.
 *
 * @param source the versioned source reference
 * @param chunkId non-blank chunk identifier within the source
 * @param location the scalar-offset locator within the source
 * @param quoteDigest lowercase SHA-256 hex digest of the cited content
 */
public record Citation(
        SourceRef source,
        String chunkId,
        Locator location,
        String quoteDigest) {

    /** Validates non-null components, chunk identifier, and quote digest synchronously. */
    public Citation {
        Validation.requireNonNull(source, "source");
        Validation.requireNonBlank(chunkId, "chunkId");
        Validation.requireNonNull(location, "location");
        Validation.requireSha256(quoteDigest, "quoteDigest");
    }
}
