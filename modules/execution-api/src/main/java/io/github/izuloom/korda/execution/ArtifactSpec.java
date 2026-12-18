package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.FileRef;

/**
 * Declares one artifact file to collect from the workspace {@code ARTIFACTS} area after verified
 * quiescence.
 *
 * @param name unique logical artifact name matching the ASCII identifier grammar
 * @param source file reference strictly inside the {@code ARTIFACTS} area
 * @param mediaType lowercase ASCII {@code type/subtype} media type without parameters
 * @param maxBytes maximum permitted artifact byte length (1 to 1 TiB; zero-byte files are valid)
 * @param required {@code true} if missing or failed collection must mark the execution {@link Outcome#FAILED}
 */
public record ArtifactSpec(
        String name,
        FileRef source,
        String mediaType,
        long maxBytes,
        boolean required) {
    /**
     * Validates logical name, {@code ARTIFACTS} file reference, lowercase media type, and byte cap.
     *
     * @throws NullPointerException if {@code name}, {@code source}, or {@code mediaType} is null
     * @throws IllegalArgumentException if any field violates artifact contract bounds or syntax
     */
    public ArtifactSpec {
        Validation.requireId(name, "name");
        Validation.requireArtifactFileRef(source);
        Validation.requireMediaType(mediaType);
        if (maxBytes < 1L || maxBytes > Validation.MAX_OBJECT_BYTES) {
            throw new IllegalArgumentException("maxBytes must be 1..1099511627776");
        }
    }

    /**
     * Renders this artifact specification in redacted form.
     *
     * @return {@code "ArtifactSpec[redacted]"}
     */
    @Override
    public final String toString() {
        return "ArtifactSpec[redacted]";
    }
}
