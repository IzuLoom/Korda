package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Scoped catalog summary describing a discoverable skill and whether it is currently active.
 *
 * @param selection exact pinned skill coordinates and revision
 * @param description valid UTF-8 human-readable summary of the skill
 * @param active whether the skill is currently activated for the caller's scope
 */
public record SkillSummary(SkillSelection selection, String description, boolean active) {
    /**
     * Validates non-null {@code selection} and valid UTF-8 {@code description}.
     *
     * @throws NullPointerException if {@code selection} or {@code description} is null
     * @throws IllegalArgumentException if {@code description} contains unpaired surrogates
     */
    public SkillSummary {
        Validation.requireNonNull(selection, "selection");
        Validation.requireUtf8(description, "description");
    }
}
