package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.BlobRef;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable published artifact metadata binding opaque artifact identity, positive version, owning
 * execution, logical name, media type, frozen content digest, opaque origin, authorization
 * reference, expiry, and availability flag.
 *
 * @param artifactId opaque artifact identifier
 * @param version strictly positive immutable artifact version
 * @param executionId execution that produced this artifact
 * @param name logical artifact name matching {@link ArtifactSpec#name()}
 * @param mediaType lowercase ASCII {@code type/subtype} media type without parameters
 * @param blob immutable content digest and byte length
 * @param origin opaque provenance tag (never a raw host filesystem path)
 * @param authorizationRef opaque host authorization reference
 * @param expiresAt UTC expiry instant in whole milliseconds
 * @param available {@code true} if the immutable artifact bytes are currently readable
 */
public record ArtifactManifest(
        String artifactId,
        long version,
        ExecutionId executionId,
        String name,
        String mediaType,
        BlobRef blob,
        String origin,
        String authorizationRef,
        Instant expiresAt,
        boolean available) {
    /**
     * Validates identifiers, positive version, media type, blob length cap, opaque tokens, and
     * whole-millisecond expiry.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any field violates contract bounds or syntax
     */
    public ArtifactManifest {
        Validation.requireId(artifactId, "artifactId");
        if (version <= 0L) {
            throw new IllegalArgumentException("version must be positive");
        }
        Objects.requireNonNull(executionId, "executionId");
        Validation.requireId(name, "name");
        Validation.requireMediaType(mediaType);
        Objects.requireNonNull(blob, "blob");
        if (blob.length() > Validation.MAX_OBJECT_BYTES) {
            throw new IllegalArgumentException("blob length exceeds 1 TiB");
        }
        Validation.requireOpaqueToken(origin, "origin");
        Validation.requireOpaqueToken(authorizationRef, "authorizationRef");
        Validation.requireWholeMillis(expiresAt, "expiresAt");
    }

    /**
     * Renders this artifact manifest in redacted form.
     *
     * @return {@code "ArtifactManifest[redacted]"}
     */
    @Override
    public final String toString() {
        return "ArtifactManifest[redacted]";
    }
}
