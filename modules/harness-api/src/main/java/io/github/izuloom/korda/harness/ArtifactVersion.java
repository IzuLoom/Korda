package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;

/**
 * Immutable metadata record representing a committed artifact version.
 *
 * @param id the unique version-specific artifact identifier
 * @param version the nonnegative monotonically increasing version number
 * @param source the validated artifact draft bound to this version
 * @param createdAt the UTC instant when this version was committed
 */
public record ArtifactVersion(
        ArtifactId id,
        long version,
        ArtifactDraft source,
        Instant createdAt) {

    /** Validates non-null components and nonnegative version synchronously. */
    public ArtifactVersion {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNegative(version, "version");
        Validation.requireNonNull(source, "source");
        Validation.requireNonNull(createdAt, "createdAt");
    }
}
