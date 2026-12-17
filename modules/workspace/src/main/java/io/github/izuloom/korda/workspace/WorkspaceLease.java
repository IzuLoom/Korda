package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable snapshot of an issued workspace lease, capturing the lookup token, workspace identity,
 * approved mapping digest, and effective UTC expiry.
 *
 * <p>Renewing a lease produces a new {@code WorkspaceLease} snapshot without mutating earlier
 * instances.
 *
 * @param id opaque lease lookup token
 * @param ref workspace identity and generation
 * @param mappingDigest 64 lowercase hex characters hashing the approved area root mapping
 * @param expiresAt effective UTC expiration timestamp at whole millisecond precision
 */
public record WorkspaceLease(
        LeaseId id,
        WorkspaceRef ref,
        String mappingDigest,
        Instant expiresAt) {
    /**
     * Validates lease identity, mapping digest, and whole-millisecond expiration timestamp.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code mappingDigest} or {@code expiresAt} is malformed
     */
    public WorkspaceLease {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(ref, "ref");
        SegmentRules.requireHex64(mappingDigest, "mappingDigest");
        SegmentRules.requireWholeMillis(expiresAt, "expiresAt");
    }

    /**
     * Renders this lease snapshot in redacted form without exposing the lease token or identity.
     *
     * @return {@code "WorkspaceLease[redacted]"}
     */
    @Override
    public final String toString() {
        return "WorkspaceLease[redacted]";
    }
}
