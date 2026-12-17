package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable approval request binding a prepared tool invocation, digests, targets, scopes, and limits.
 *
 * <p>Sensitive display and scope fields are redacted by {@link #toString()} so raw user or diff
 * content is not leaked in diagnostics.</p>
 *
 * @param id the unique approval identifier
 * @param runId the originating run identifier
 * @param toolCallId the originating tool call identifier
 * @param tool the tool key being gated
 * @param effect the declared side-effect class of the tool
 * @param argumentsDigest the lowercase SHA-256 hex digest of canonical tool arguments and target
 * @param inputDigests immutable set of at most 256 lowercase SHA-256 hex input digests
 * @param planDigest the lowercase SHA-256 hex digest of the prepared plan
 * @param policyDigest the lowercase SHA-256 hex digest of the governing policy
 * @param target the optional host-bound execution target
 * @param workspace the optional workspace binding for the invocation
 * @param scopes immutable set of non-blank required authorization scopes
 * @param ceilings immutable map of at most 32 named nonnegative resource ceilings
 * @param expiresAt the UTC instant when this approval request expires
 * @param safeDiff sanitized UTF-8 display summary of at most 1024 UTF-8 bytes
 */
public record ApprovalRequest(
        ApprovalId id,
        RunId runId,
        ToolCallId toolCallId,
        ToolKey tool,
        Effect effect,
        String argumentsDigest,
        Set<String> inputDigests,
        String planDigest,
        String policyDigest,
        Optional<ToolTarget> target,
        Optional<WorkspaceBinding> workspace,
        Set<String> scopes,
        Map<String, Long> ceilings,
        Instant expiresAt,
        String safeDiff) {

    /** Validates digests, bounds, optionals, and defensively copies all collections. */
    public ApprovalRequest {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(runId, "runId");
        Validation.requireNonNull(toolCallId, "toolCallId");
        Validation.requireNonNull(tool, "tool");
        Validation.requireNonNull(effect, "effect");
        Validation.requireSha256(argumentsDigest, "argumentsDigest");
        inputDigests = Validation.copySet(inputDigests, "inputDigests");
        if (inputDigests.size() > 256) {
            throw new IllegalArgumentException("inputDigests exceeds maximum size 256");
        }
        for (String digest : inputDigests) {
            Validation.requireSha256(digest, "inputDigests element");
        }
        Validation.requireSha256(planDigest, "planDigest");
        Validation.requireSha256(policyDigest, "policyDigest");
        Validation.requireOptional(target, "target");
        Validation.requireOptional(workspace, "workspace");
        scopes = Validation.copySet(scopes, "scopes");
        for (String scope : scopes) {
            Validation.requireNonBlank(scope, "scopes element");
        }
        ceilings = Validation.copyNonNegativeLongMap(ceilings, "ceilings");
        if (ceilings.size() > 32) {
            throw new IllegalArgumentException("ceilings exceeds maximum size 32");
        }
        Validation.requireNonNull(expiresAt, "expiresAt");
        Validation.requireUtf8MaxBytes(safeDiff, 1024, "safeDiff");
    }

    /**
     * Returns a redacted diagnostic representation that omits scopes and {@code safeDiff} content.
     *
     * @return a redacted string summary of this approval request
     */
    @Override
    public final String toString() {
        return "ApprovalRequest[id=" + id
                + ", runId=" + runId
                + ", toolCallId=" + toolCallId
                + ", tool=" + tool
                + ", effect=" + effect
                + ", argumentsDigest=" + argumentsDigest
                + ", inputDigestCount=" + inputDigests.size()
                + ", planDigest=" + planDigest
                + ", policyDigest=" + policyDigest
                + ", target=" + target
                + ", workspace=" + workspace
                + ", scopes=<redacted:" + scopes.size() + ">"
                + ", ceilings=" + ceilings
                + ", expiresAt=" + expiresAt
                + ", safeDiff=<redacted>]";
    }
}
