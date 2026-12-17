package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.SkillValidation;

/**
 * Immutable manifest entry pinning one resource inside a skill package by canonical relative path,
 * exact byte length, and lowercase SHA-256 digest.
 *
 * <p>This value is immutable and safe to share across threads.
 *
 * @param path canonical NFC portable relative path using slash separators
 * @param length nonnegative exact file length in bytes
 * @param sha256 64-character lowercase hexadecimal SHA-256 content digest
 */
public record SkillFile(String path, long length, String sha256) {
    /**
     * Validates canonical path syntax, nonnegative length, and lowercase SHA-256 hex digest.
     *
     * @throws NullPointerException if {@code path} or {@code sha256} is null
     * @throws IllegalArgumentException if {@code path} is noncanonical, {@code length} is negative,
     *     or {@code sha256} is not 64 lowercase hexadecimal characters
     */
    public SkillFile {
        path = SkillValidation.requireCanonicalPath(path);
        length = SkillValidation.requireNonNegative(length, "length");
        sha256 = SkillValidation.requireSha256Hex(sha256, "sha256");
    }
}
