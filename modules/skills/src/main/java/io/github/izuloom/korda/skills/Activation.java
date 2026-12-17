package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.SkillValidation;
import java.util.Objects;

/**
 * Issuer-bound activation reference returned by {@link SkillCatalog#activate(ResolvedSkill, long, Scope)}.
 *
 * <p>Reconstructing an equal {@code Activation} record grants no authority. The issuing
 * {@link SkillCatalog} validates object identity, active revision, and scope binding on every read.
 *
 * @param id activated skill package identity
 * @param digest 64-character lowercase hexadecimal SHA-256 manifest digest
 * @param revision nonnegative activation revision issued by the catalog
 * @param scopeDigest 64-character lowercase hexadecimal SHA-256 issuer-bound scope digest
 */
public record Activation(SkillId id, String digest, long revision, String scopeDigest) {
    /**
     * Validates identity, digest formats, and nonnegative revision synchronously on construction.
     *
     * @throws NullPointerException if {@code id}, {@code digest}, or {@code scopeDigest} is null
     * @throws IllegalArgumentException if {@code digest} or {@code scopeDigest} is not lowercase
     *     SHA-256 hex or if {@code revision} is negative
     */
    public Activation {
        id = Objects.requireNonNull(id, "id");
        digest = SkillValidation.requireSha256Hex(digest, "digest");
        revision = SkillValidation.requireNonNegative(revision, "revision");
        scopeDigest = SkillValidation.requireSha256Hex(scopeDigest, "scopeDigest");
    }
}
