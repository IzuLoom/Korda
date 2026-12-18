package io.github.izuloom.korda.sandbox;

import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable sandbox admission specification binding a workspace reference, narrowed grants,
 * immutable tool identity, allowed environment keys, requested requirements, reuse mode, lease TTL,
 * and policy/launch digests.
 *
 * <p>Preserves the caller's unexpanded {@code requirements} list for deterministic digest
 * computation via {@link SandboxDigests#spec(SandboxSpec)} prior to baseline normalization.
 *
 * @param workspace target workspace identity and generation
 * @param grants non-empty immutable list of distinct workspace grants
 * @param toolId opaque identifier of the registered tool
 * @param toolDigest 64-character lowercase hex SHA-256 digest of the immutable tool installation
 * @param environmentKeys immutable set of allowed non-host-managed environment variable names
 * @param requirements immutable list of requested policy requirements (at most one per feature)
 * @param mode execution reuse mode ({@link Mode#ONE_SHOT} or {@link Mode#REUSABLE})
 * @param ttl requested lease lifetime in whole milliseconds (1 ms to 24 h)
 * @param policyDigest 64-character lowercase hex SHA-256 digest of the authorizing policy
 * @param launchDigest 64-character lowercase hex SHA-256 digest of the bound {@link Launch}
 */
public record SandboxSpec(
        WorkspaceRef workspace,
        List<Grant> grants,
        String toolId,
        String toolDigest,
        Set<String> environmentKeys,
        List<Requirement> requirements,
        Mode mode,
        Duration ttl,
        String policyDigest,
        String launchDigest) {

    /**
     * Validates all components, rejects duplicate features or case-colliding environment keys, and
     * creates immutable defensive copies of all collections.
     *
     * @throws NullPointerException if any component or collection element is null
     * @throws IllegalArgumentException if any identifier, digest, grant, key, requirement, or TTL is invalid
     */
    public SandboxSpec {
        Objects.requireNonNull(workspace, "workspace");
        grants = SandboxValidation.validateAndCopyGrants(workspace, grants);
        SandboxValidation.requireId(toolId, "toolId");
        SandboxValidation.requireHex64(toolDigest, "toolDigest");
        environmentKeys = SandboxValidation.validateAndCopyEnvKeys(environmentKeys);
        requirements = SandboxValidation.validateAndCopyUniqueRequirements(requirements);
        Objects.requireNonNull(mode, "mode");
        SandboxValidation.requirePositiveDuration(ttl, "ttl");
        SandboxValidation.requireHex64(policyDigest, "policyDigest");
        SandboxValidation.requireHex64(launchDigest, "launchDigest");
    }

    /**
     * Renders this sandbox specification in redacted form.
     *
     * @return {@code "SandboxSpec[redacted]"}
     */
    @Override
    public final String toString() {
        return "SandboxSpec[redacted]";
    }
}
