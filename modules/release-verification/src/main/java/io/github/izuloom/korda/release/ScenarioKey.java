package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;

/**
 * Pairs a stable scenario identifier with one exact required target.
 *
 * <p>Both components use the REL-1.1 identifier syntax {@code [a-zA-Z0-9][a-zA-Z0-9._-]{0,127}}.
 * Case differences are significant. Neither blank values nor wildcards are valid. Instances are
 * immutable and thread-safe, with standard component-based {@code equals}, {@code hashCode}, and
 * {@code toString}.
 *
 * @param id stable scenario identifier matching REL-1.1 identifier syntax
 * @param target exact required target identifier matching REL-1.1 identifier syntax
 */
public record ScenarioKey(String id, String target) {

    /**
     * Validates both identifier components on construction.
     *
     * @param id stable scenario identifier matching REL-1.1 identifier syntax
     * @param target exact required target identifier matching REL-1.1 identifier syntax
     * @throws NullPointerException if {@code id} or {@code target} is null
     * @throws IllegalArgumentException if {@code id} or {@code target} violates REL-1.1 syntax
     */
    public ScenarioKey {
        Validation.requireIdentifier(id, "id");
        Validation.requireIdentifier(target, "target");
    }
}
