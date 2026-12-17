package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.SkillValidation;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable snapshot pairing a verified {@link SkillHeader}, lexically ordered required
 * permissions, and full package {@link Verification}.
 *
 * <p>Constructing a {@code ResolvedSkill} directly grants no activation authority; a live
 * {@link SkillCatalog} re-verifies the bound manifest and live source before activating.
 *
 * @param header progressive-disclosure header for the resolved skill
 * @param requiredPermissions required permission tokens defensively copied in lexical order
 * @param verification full-package verification receipt for the same skill identity and digest
 */
public record ResolvedSkill(SkillHeader header, Set<String> requiredPermissions, Verification verification) {
    /**
     * Validates components, checks header/verification identity and digest agreement, and copies
     * {@code requiredPermissions} immutably in lexical order.
     *
     * @throws NullPointerException if any component or permission element is null
     * @throws IllegalArgumentException if {@code header} and {@code verification} disagree on skill
     *     identity or digest, or if any permission token is invalid
     */
    public ResolvedSkill {
        header = Objects.requireNonNull(header, "header");
        requiredPermissions = SkillValidation.canonicalSortedSet(requiredPermissions, "requiredPermissions");
        verification = Objects.requireNonNull(verification, "verification");
        if (!header.id().equals(verification.id()) || !header.digest().equals(verification.digest())) {
            throw new IllegalArgumentException("header and verification must share identical skill id and digest");
        }
    }
}
