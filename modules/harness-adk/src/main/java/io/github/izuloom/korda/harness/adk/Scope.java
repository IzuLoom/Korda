package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import java.time.Instant;
import java.util.Set;

/**
 * Immutable authenticated authorization scope bound to one namespace, one subject, a permission
 * set, a monotonic grant revision, and an absolute UTC deadline.
 *
 * <p>Instances are safe to share across threads and carry no secret credential material.</p>
 *
 * @param namespace non-blank tenant/authority namespace
 * @param subject non-blank opaque authenticated subject identifier
 * @param permissions immutable set of non-blank granted permission tokens
 * @param grantRevision nonnegative monotonic authorization grant revision
 * @param deadline absolute UTC deadline by which the scoped operation must complete
 */
public record Scope(
        String namespace,
        String subject,
        Set<String> permissions,
        long grantRevision,
        Instant deadline) {

    /**
     * Validates non-blank identity fields, nonnegative grant revision, and defensively copies
     * {@code permissions}.
     *
     * @throws NullPointerException if any component or permission element is null
     * @throws IllegalArgumentException if {@code namespace}, {@code subject}, or any permission
     *     is blank, or if {@code grantRevision} is negative
     */
    public Scope {
        AdkChecks.requireNonBlank(namespace, "namespace");
        AdkChecks.requireNonBlank(subject, "subject");
        permissions = AdkChecks.copyNonBlankSet(permissions, "permissions");
        AdkChecks.requireNonNegative(grantRevision, "grantRevision");
        AdkChecks.requireNonNull(deadline, "deadline");
    }
}
