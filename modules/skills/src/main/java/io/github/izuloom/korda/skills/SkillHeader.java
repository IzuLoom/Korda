package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.SkillValidation;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable progressive-disclosure header summarizing a skill package without revealing its
 * instruction body or executable resources.
 *
 * <p>All components including {@code metadata} are defensively copied into an immutable snapshot
 * and safe to share across threads.
 *
 * @param id skill package identity
 * @param digest 64-character lowercase hexadecimal SHA-256 manifest digest
 * @param description nonblank skill description bounded to 1,024 Unicode scalar values
 * @param compatibility optional compatibility constraint bounded to 500 Unicode scalar values
 * @param metadata immutable sorted map of descriptive frontmatter metadata entries
 * @param revision nonnegative per-scope activation revision observed for this skill
 * @param active whether this skill revision is currently active for the caller scope
 */
public record SkillHeader(
        SkillId id,
        String digest,
        String description,
        Optional<String> compatibility,
        Map<String, String> metadata,
        long revision,
        boolean active) {
    /**
     * Validates header fields, enforces HNS-01 bounds, and defensively copies {@code metadata}.
     *
     * @throws NullPointerException if {@code id}, {@code digest}, {@code description},
     *     {@code compatibility}, {@code metadata}, or any metadata key or value is null
     * @throws IllegalArgumentException if {@code digest} is invalid, {@code description} or
     *     {@code compatibility} is blank or exceeds scalar bounds, {@code metadata} violates key,
     *     value, or entry bounds, or {@code revision} is negative
     */
    public SkillHeader {
        id = Objects.requireNonNull(id, "id");
        digest = SkillValidation.requireSha256Hex(digest, "digest");
        description = SkillValidation.requireDescription(description);
        compatibility = SkillValidation.requireCompatibility(compatibility);
        metadata = SkillValidation.canonicalMetadataMap(metadata);
        revision = SkillValidation.requireNonNegative(revision, "revision");
    }
}
