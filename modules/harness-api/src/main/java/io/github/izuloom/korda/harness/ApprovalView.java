package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Snapshot view of an approval request together with its current state, revision, and remaining uses.
 *
 * @param request the immutable approval request
 * @param state the current lifecycle state of the approval
 * @param revision the nonnegative optimistic-concurrency revision
 * @param remainingUses the nonnegative number of remaining authorized uses
 */
public record ApprovalView(
        ApprovalRequest request,
        ApprovalState state,
        long revision,
        int remainingUses) {

    /** Validates non-null components and nonnegative counters synchronously. */
    public ApprovalView {
        Validation.requireNonNull(request, "request");
        Validation.requireNonNull(state, "state");
        Validation.requireNonNegative(revision, "revision");
        Validation.requireNonNegative(remainingUses, "remainingUses");
    }
}
