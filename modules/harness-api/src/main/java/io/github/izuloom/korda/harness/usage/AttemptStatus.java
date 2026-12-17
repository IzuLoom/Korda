package io.github.izuloom.korda.harness.usage;

/**
 * Execution lifecycle status of a single physical provider attempt.
 *
 * <p>Execution status is orthogonal to token count availability and validity.</p>
 */
public enum AttemptStatus {
    /** Physical attempt intent was recorded before completion. */
    STARTED,
    /** Physical attempt is actively receiving streaming chunks. */
    STREAMING,
    /** Physical attempt completed successfully at the provider boundary. */
    SUCCEEDED,
    /** Physical attempt terminated with an error. */
    FAILED,
    /** Physical attempt was cancelled before completion. */
    CANCELLED,
    /** Physical attempt outcome could not be confirmed at the provider boundary. */
    UNCERTAIN
}
