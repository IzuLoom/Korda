package io.github.izuloom.korda.harness;

/**
 * Outcome status returned by {@link Runs#resume(ResumeRequest, CallContext)}.
 *
 * <p>Distinguishes successful resumption from unsupported durability/adapter configurations,
 * unresolved external effects requiring reconciliation, and optimistic revision conflicts.
 */
public enum ResumeStatus {
    /** The run claimed an exclusive lease and resumed execution from the specified checkpoint. */
    RESUMED,
    /** Resumption is unavailable due to non-durable storage, unsupported schema, or adapter capability. */
    RESUME_UNSUPPORTED,
    /** One or more dispatched tool effects remain ambiguous and must be reconciled before resuming. */
    RECONCILIATION_REQUIRED,
    /** The caller's expected revision did not match the current persisted run revision or lease state. */
    CONFLICT
}
