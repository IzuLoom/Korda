package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;

/**
 * Caller decision submitted against a pending {@link ApprovalRequest}.
 *
 * <p>Read the current request through {@link Approvals#get}. Hash the canonical UTF-8
 * representation of the whole request except the display-only {@code safeDiff}. Use
 * component names as sorted JSON keys, omit absent optionals, encode IDs as strings,
 * sort sets by unsigned UTF-8 bytes, quote decimal long values and use UTC timestamps
 * with nine fractional digits. The plan and argument digests alone cannot bind a
 * decision to the displayed target, policy and resource limits.</p>
 *
 * <p>Validates revision, digest format, and use-count invariants synchronously: {@link DecisionKind#DENY}
 * requires {@code 0} uses, {@link DecisionKind#ALLOW_ONCE} requires {@code 1} use, and
 * {@link DecisionKind#ALLOW_BOUNDED} requires a positive use count.</p>
 *
 * @param id the approval identifier being decided
 * @param expectedRevision the expected nonnegative approval revision for compare-and-set
 * @param decision the decision outcome kind
 * @param requestDigest the lowercase SHA-256 hex digest of the approval request being decided
 * @param uses the authorized number of uses matching {@code decision}
 * @param expiresAt the UTC instant when the decision expires
 */
public record ApprovalDecision(
        ApprovalId id,
        long expectedRevision,
        DecisionKind decision,
        String requestDigest,
        int uses,
        Instant expiresAt) {

    /** Validates all approval decision invariants synchronously. */
    public ApprovalDecision {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
        Validation.requireNonNull(decision, "decision");
        Validation.requireSha256(requestDigest, "requestDigest");
        if (decision == DecisionKind.DENY) {
            if (uses != 0) {
                throw new IllegalArgumentException("uses must be 0 for DENY");
            }
        } else if (decision == DecisionKind.ALLOW_ONCE) {
            if (uses != 1) {
                throw new IllegalArgumentException("uses must be 1 for ALLOW_ONCE");
            }
        } else {
            Validation.requirePositive(uses, "uses");
        }
        Validation.requireNonNull(expiresAt, "expiresAt");
    }
}
