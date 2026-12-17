package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Immutable receipt recording an activated skill selection, its committed revision, and grant revision.
 *
 * <p>Activating a skill exposes its instructions only and never grants any tool execution right.
 *
 * @param selection exact immutable skill origin, name, version, digest, and expected revision
 * @param revision nonnegative committed skill binding revision
 * @param grantRevision nonnegative caller grant revision evaluated during activation
 */
public record SkillBinding(SkillSelection selection, long revision, long grantRevision) {
    /**
     * Validates non-null {@code selection} and nonnegative {@code revision} and {@code grantRevision}.
     *
     * @throws NullPointerException if {@code selection} is null
     * @throws IllegalArgumentException if {@code revision} or {@code grantRevision} is negative
     */
    public SkillBinding {
        Validation.requireNonNull(selection, "selection");
        Validation.requireNonNegative(revision, "revision");
        Validation.requireNonNegative(grantRevision, "grantRevision");
    }
}
