package io.github.izuloom.korda.execution;

/**
 * Coordinator observation confidence, tracked independently from the durable target {@link Phase}.
 *
 * <p>Disconnection or unknown observation alone never proves process exit or cancellation.
 */
public enum Observation {
    /** Coordinator holds verified live or settled observation of the target execution. */
    OBSERVED,
    /** Observation channel was lost while the target execution state may still progress. */
    DISCONNECTED,
    /** Recovery or explicit reconciliation is actively verifying target-side evidence. */
    RECONCILING,
    /** Post-intent state cannot be proven and remains sealed pending verified evidence. */
    UNKNOWN
}
