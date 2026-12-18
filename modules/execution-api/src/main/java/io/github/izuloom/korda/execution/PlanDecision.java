package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable plan evaluation binding plan identity, canonical spec digest, selected workspace,
 * policy and evidence digests, earliest trusted expiry, and optional denial problem.
 *
 * <p>A populated denial carries no usable grant.
 *
 * @param planId host-issued plan identifier
 * @param specDigest canonical SHA-256 digest of the evaluated {@link ExecutionSpec}
 * @param workspace exact workspace reference and generation selected by planning
 * @param policyDigest SHA-256 digest of the active admission policy
 * @param evidenceDigest SHA-256 digest of the planning evidence binding
 * @param expiresAt earliest trusted UTC expiry instant in whole milliseconds
 * @param denial optional problem explaining why execution was denied
 */
public record PlanDecision(
        String planId,
        String specDigest,
        WorkspaceRef workspace,
        String policyDigest,
        String evidenceDigest,
        Instant expiresAt,
        Optional<Problem> denial) {
    /**
     * Validates identifiers, SHA-256 digests, workspace, whole-millisecond expiry, and denial container.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any ID, digest, or timestamp is malformed
     */
    public PlanDecision {
        Validation.requireId(planId, "planId");
        Validation.requireHex64(specDigest, "specDigest");
        Objects.requireNonNull(workspace, "workspace");
        Validation.requireHex64(policyDigest, "policyDigest");
        Validation.requireHex64(evidenceDigest, "evidenceDigest");
        Validation.requireWholeMillis(expiresAt, "expiresAt");
        Objects.requireNonNull(denial, "denial");
    }

    /**
     * Renders this plan decision in redacted form.
     *
     * @return {@code "PlanDecision[redacted]"}
     */
    @Override
    public final String toString() {
        return "PlanDecision[redacted]";
    }
}
