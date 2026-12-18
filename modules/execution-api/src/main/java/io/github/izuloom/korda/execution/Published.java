package io.github.izuloom.korda.execution;

import java.util.Objects;

/**
 * Event detail announcing an immutable artifact manifest after atomic publication and authorization.
 *
 * @param artifact published artifact manifest
 */
public record Published(ArtifactManifest artifact) implements Detail {
    /**
     * Validates that {@code artifact} is non-null.
     *
     * @throws NullPointerException if {@code artifact} is null
     */
    public Published {
        Objects.requireNonNull(artifact, "artifact");
    }

    /**
     * Renders this published artifact detail in redacted form.
     *
     * @return {@code "Published[redacted]"}
     */
    @Override
    public final String toString() {
        return "Published[redacted]";
    }
}
