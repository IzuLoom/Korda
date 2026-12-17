package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.SkillValidation;
import java.util.Objects;

/**
 * Immutable verification receipt issued after streaming and fingerprinting every pinned file in a
 * skill manifest.
 *
 * <p>This value is immutable and safe to share across threads.
 *
 * @param id verified skill package identity
 * @param digest 64-character lowercase hexadecimal SHA-256 manifest digest
 * @param verifiedBytes nonnegative total number of verified content bytes
 * @param verifiedFiles nonnegative total number of verified files
 */
public record Verification(SkillId id, String digest, long verifiedBytes, int verifiedFiles) {
    /**
     * Validates identity, digest format, and nonnegative byte and file counts.
     *
     * @throws NullPointerException if {@code id} or {@code digest} is null
     * @throws IllegalArgumentException if {@code digest} is not lowercase SHA-256 hex or either
     *     verified count is negative
     */
    public Verification {
        id = Objects.requireNonNull(id, "id");
        digest = SkillValidation.requireSha256Hex(digest, "digest");
        verifiedBytes = SkillValidation.requireNonNegative(verifiedBytes, "verifiedBytes");
        verifiedFiles = SkillValidation.requireNonNegativeInt(verifiedFiles, "verifiedFiles");
    }
}
