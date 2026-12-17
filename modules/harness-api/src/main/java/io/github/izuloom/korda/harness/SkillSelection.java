package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Exact pinned coordinates identifying a skill version and its expected activation revision.
 *
 * <p>Origin, name, version, and lowercase SHA-256 digest are pinned immutably across the skill
 * reader boundary so instructions cannot drift between activation and execution.
 *
 * @param origin non-blank immutable skill origin identifier
 * @param name non-blank skill name
 * @param version non-blank exact immutable skill version
 * @param digest lowercase 64-character SHA-256 hex digest of the verified skill bundle
 * @param expectedRevision nonnegative optimistic concurrency revision ({@code 0} for initial activation)
 */
public record SkillSelection(
        String origin,
        String name,
        String version,
        String digest,
        long expectedRevision) {
    /**
     * Validates non-blank coordinates, lowercase SHA-256 {@code digest}, and nonnegative {@code expectedRevision}.
     *
     * @throws NullPointerException if any string component is null
     * @throws IllegalArgumentException if {@code origin}, {@code name}, or {@code version} is blank,
     *         {@code digest} is not valid SHA-256 hex, or {@code expectedRevision} is negative
     */
    public SkillSelection {
        Validation.requireNonBlank(origin, "origin");
        Validation.requireNonBlank(name, "name");
        Validation.requireNonBlank(version, "version");
        Validation.requireSha256(digest, "digest");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
    }
}
