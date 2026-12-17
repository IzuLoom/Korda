package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.SkillValidation;
import java.util.Set;

/**
 * Authenticated caller scope carrying subject, namespace, lexically ordered permissions, and
 * nonnegative grant revision.
 *
 * <p>All components are defensively copied into an immutable snapshot and safe to share across
 * threads.
 *
 * @param subject nonblank authenticated subject identifier
 * @param namespace nonblank authority namespace
 * @param permissions non-null set of granted permission tokens, stored immutably in lexical order
 * @param grantRevision nonnegative grant revision from the host authorization layer
 */
public record Scope(String subject, String namespace, Set<String> permissions, long grantRevision) {
    /**
     * Validates scope identity fields, defensively copies permissions in lexical order, and checks
     * that the grant revision is nonnegative.
     *
     * @throws NullPointerException if {@code subject}, {@code namespace}, {@code permissions}, or
     *     any permission element is null
     * @throws IllegalArgumentException if any identity or permission token is blank or contains
     *     control characters, or if {@code grantRevision} is negative
     */
    public Scope {
        subject = SkillValidation.requireIdentityField(subject, "subject");
        namespace = SkillValidation.requireIdentityField(namespace, "namespace");
        permissions = SkillValidation.canonicalSortedSet(permissions, "permissions");
        grantRevision = SkillValidation.requireNonNegative(grantRevision, "grantRevision");
    }
}
