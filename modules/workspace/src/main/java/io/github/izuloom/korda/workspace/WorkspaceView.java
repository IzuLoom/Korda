package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;
import java.time.Instant;
import java.util.List;

/**
 * Authorized projection of a live workspace's effective grants, expiration timestamp, and current
 * mapping digest.
 *
 * <p>A view never discloses the lease token or host filesystem paths.
 *
 * @param ref workspace identity and generation
 * @param grants ordered immutable list of effective grants for {@code ref}
 * @param expiresAt effective UTC expiration timestamp at whole millisecond precision
 * @param mappingDigest 64 lowercase hex characters hashing the current area root mapping
 */
public record WorkspaceView(
        WorkspaceRef ref,
        List<Grant> grants,
        Instant expiresAt,
        String mappingDigest) {
    /**
     * Validates workspace reference, grants, expiration timestamp, and mapping digest.
     *
     * @throws NullPointerException if any component or grant entry is null
     * @throws IllegalArgumentException if grants, expiry, or mapping digest violate contract rules
     */
    public WorkspaceView {
        grants = SegmentRules.validateAndCopyGrants(ref, grants);
        SegmentRules.requireWholeMillis(expiresAt, "expiresAt");
        SegmentRules.requireHex64(mappingDigest, "mappingDigest");
    }

    /**
     * Renders this workspace view in redacted form without exposing grants or target identity.
     *
     * @return {@code "WorkspaceView[redacted]"}
     */
    @Override
    public final String toString() {
        return "WorkspaceView[redacted]";
    }
}
