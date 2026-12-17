package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Request to cancel an active run with compare-and-set revision checking.
 *
 * @param reason non-blank diagnostic reason for cancellation
 * @param expectedRevision the expected nonnegative run revision
 */
public record CancelRequest(String reason, long expectedRevision) {

    /** Validates non-blank reason and nonnegative expected revision synchronously. */
    public CancelRequest {
        Validation.requireNonBlank(reason, "reason");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
    }
}
