package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;

/**
 * Committed receipt proving an approval decision or revocation.
 *
 * @param id the approval identifier
 * @param revision the nonnegative revision after committing the decision
 * @param state the resulting lifecycle state of the approval
 * @param decisionDigest lowercase SHA-256 hex digest binding the committed decision
 * @param decidedAt UTC instant when the decision was committed
 */
public record DecisionReceipt(
        ApprovalId id,
        long revision,
        ApprovalState state,
        String decisionDigest,
        Instant decidedAt) {

    /** Validates all receipt fields and SHA-256 digest synchronously. */
    public DecisionReceipt {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNegative(revision, "revision");
        Validation.requireNonNull(state, "state");
        Validation.requireSha256(decisionDigest, "decisionDigest");
        Validation.requireNonNull(decidedAt, "decidedAt");
    }
}
