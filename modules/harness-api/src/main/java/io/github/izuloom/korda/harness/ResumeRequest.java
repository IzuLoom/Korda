package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Optimistic concurrency request to resume a suspended run from a verified durable checkpoint.
 *
 * <p>Resumption never occurs implicitly; callers supply the target run identifier, durable
 * checkpoint identifier, and expected run revision.
 *
 * @param runId identifier of the suspended run to resume
 * @param checkpointId identifier of the durable checkpoint boundary to resume from
 * @param expectedRevision nonnegative run revision expected by the caller for CAS validation
 */
public record ResumeRequest(RunId runId, CheckpointId checkpointId, long expectedRevision) {
    /**
     * Validates non-null identifiers and nonnegative {@code expectedRevision}.
     *
     * @throws NullPointerException if {@code runId} or {@code checkpointId} is null
     * @throws IllegalArgumentException if {@code expectedRevision} is negative
     */
    public ResumeRequest {
        Validation.requireNonNull(runId, "runId");
        Validation.requireNonNull(checkpointId, "checkpointId");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
    }
}
