package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.SkillValidation;

/**
 * Immutable identity of a skill package pinned by opaque host origin, HNS-01 skill name, and exact
 * immutable version.
 *
 * <p>This value is immutable and safe to share across threads.
 *
 * @param origin nonblank opaque host-assigned origin without control characters
 * @param name 1 to 64 lowercase ASCII alphanumerics with single interior hyphens
 * @param version nonblank immutable version string without control characters
 */
public record SkillId(String origin, String name, String version) {
    /**
     * Validates identity fields synchronously on construction.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code origin} or {@code version} is blank or contains
     *     control characters, or if {@code name} violates the HNS-01 skill name grammar
     */
    public SkillId {
        origin = SkillValidation.requireIdentityField(origin, "origin");
        name = SkillValidation.requireSkillName(name);
        version = SkillValidation.requireIdentityField(version, "version");
    }
}
