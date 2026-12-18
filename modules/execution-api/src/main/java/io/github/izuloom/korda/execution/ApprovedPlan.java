package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Instant;
import java.util.Objects;

/**
 * Host-issued execution approval binding exact plan identity, spec digest, workspace, policy and
 * evidence digests, opaque authorization reference, and expiry.
 *
 * <p>Constructing this record conveys no authority on its own; every submission resolves against
 * the authoritative target policy and decision store.
 *
 * @param planId approved plan identifier
 * @param specDigest canonical SHA-256 digest of the approved {@link ExecutionSpec}
 * @param workspace exact workspace reference and generation approved for execution
 * @param policyDigest SHA-256 digest of the policy under which approval was granted
 * @param evidenceDigest SHA-256 digest of the bound approval evidence
 * @param authorizationRef opaque host-issued grant reference
 * @param expiresAt earliest trusted UTC approval expiry in whole milliseconds
 */
public record ApprovedPlan(
        String planId,
        String specDigest,
        WorkspaceRef workspace,
        String policyDigest,
        String evidenceDigest,
        String authorizationRef,
        Instant expiresAt) {
    /**
     * Validates identifiers, SHA-256 digests, workspace, authorization reference, and expiry.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any field violates ID, digest, token, or timestamp rules
     */
    public ApprovedPlan {
        Validation.requireId(planId, "planId");
        Validation.requireHex64(specDigest, "specDigest");
        Objects.requireNonNull(workspace, "workspace");
        Validation.requireHex64(policyDigest, "policyDigest");
        Validation.requireHex64(evidenceDigest, "evidenceDigest");
        Validation.requireOpaqueToken(authorizationRef, "authorizationRef");
        Validation.requireWholeMillis(expiresAt, "expiresAt");
    }

    /**
     * Renders this approved plan in redacted form.
     *
     * @return {@code "ApprovedPlan[redacted]"}
     */
    @Override
    public final String toString() {
        return "ApprovedPlan[redacted]";
    }
}
