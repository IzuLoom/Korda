package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;
import java.time.Duration;
import java.util.List;

/**
 * Immutable request to acquire a new workspace lease generation with explicit grants, TTL, quota,
 * and policy digest.
 *
 * <p>Requires 1 to 256 distinct grants sharing {@code ref}, a whole-millisecond TTL in
 * {@code [1000, 86400000]} ms, a strictly positive byte quota, and a 64-character lowercase
 * hexadecimal SHA-256 policy digest.
 *
 * @param ref target workspace reference and generation
 * @param grants non-empty ordered immutable list of 1 to 256 distinct subtree grants sharing {@code ref}
 * @param ttl requested lease duration in whole milliseconds within {@code [1000, 86400000]}
 * @param quotaBytes strictly positive cumulative logical byte quota
 * @param policyDigest 64 lowercase hexadecimal characters identifying the governing policy
 */
public record WorkspaceRequest(
        WorkspaceRef ref,
        List<Grant> grants,
        Duration ttl,
        long quotaBytes,
        String policyDigest) {
    /**
     * Validates request fields and defensively copies {@code grants} preserving iteration order.
     *
     * @throws NullPointerException if any component or grant entry is null
     * @throws IllegalArgumentException if grants, TTL, quota, or policy digest violate contract bounds
     */
    public WorkspaceRequest {
        grants = SegmentRules.validateAndCopyGrants(ref, grants);
        SegmentRules.requireTtl(ttl);
        if (quotaBytes <= 0L) {
            throw new IllegalArgumentException("quotaBytes must be positive");
        }
        SegmentRules.requireHex64(policyDigest, "policyDigest");
    }

    /**
     * Renders this workspace request in redacted form without exposing grants or target metadata.
     *
     * @return {@code "WorkspaceRequest[redacted]"}
     */
    @Override
    public final String toString() {
        return "WorkspaceRequest[redacted]";
    }
}
