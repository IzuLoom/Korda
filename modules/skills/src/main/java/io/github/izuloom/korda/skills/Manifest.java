package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.SkillValidation;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable externally supplied manifest pinning every file, required permission, optional
 * compatibility constraint, and trust reference for a skill package.
 *
 * <p>Files are defensively copied and ordered lexically by relative path; required permissions are
 * defensively copied and ordered lexically. This value is immutable and thread-safe.
 *
 * @param id skill package identity
 * @param digest 64-character lowercase hexadecimal SHA-256 over RFC 8785 canonical manifest JSON
 *     excluding {@code digest} and {@code trustRef}
 * @param files pinned package files ordered lexically by path with duplicate paths rejected
 * @param requiredPermissions required permission tokens ordered lexically
 * @param compatibility optional compatibility constraint, absent when unspecified
 * @param trustRef nonblank external provenance or signature reference verified by {@link TrustPolicy}
 */
public record Manifest(
        SkillId id,
        String digest,
        List<SkillFile> files,
        Set<String> requiredPermissions,
        Optional<String> compatibility,
        String trustRef) {
    /**
     * Validates all fields, rejects null elements and duplicate file paths, and canonically sorts
     * defensive copies of {@code files} and {@code requiredPermissions}.
     *
     * @throws NullPointerException if any component or collection element is null
     * @throws IllegalArgumentException if {@code digest} is not lowercase SHA-256 hex, duplicate
     *     file paths exist, {@code compatibility} is blank or exceeds 500 Unicode scalar values, or
     *     {@code trustRef} or a permission token is invalid
     */
    public Manifest {
        id = java.util.Objects.requireNonNull(id, "id");
        digest = SkillValidation.requireSha256Hex(digest, "digest");
        files = SkillValidation.canonicalSortedFiles(files);
        requiredPermissions = SkillValidation.canonicalSortedSet(requiredPermissions, "requiredPermissions");
        compatibility = SkillValidation.requireCompatibility(compatibility);
        trustRef = SkillValidation.requireIdentityField(trustRef, "trustRef");
    }
}
