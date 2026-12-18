package io.github.izuloom.korda.execution;

/**
 * Process-level terminal classification determined by actual exit evidence, required artifacts,
 * deadline expiry, and effective stop intervention.
 *
 * <p>Cleanup status is recorded orthogonally via {@link Cleanup}.
 */
public enum Outcome {
    /** Process exited zero with complete streams and all required artifacts published. */
    SUCCEEDED,
    /** Process failed to start, exited nonzero, hit an output fault/limit, or missed a required artifact. */
    FAILED,
    /** Proven stop caused by an effective cancellation request. */
    CANCELLED,
    /** Proven expiry of the queue wait budget or active run deadline. */
    TIMED_OUT
}
