package io.github.izuloom.korda.sandbox;

/**
 * Assurance level recorded for one host capability {@link Evidence} observation.
 *
 * <p>{@link #ENFORCED} requires a current proof covering the complete requested scope.
 * {@link #OBSERVE_ONLY} records telemetry without enforcement. {@link #UNSUPPORTED} records a known
 * absence on the target. {@link #UNKNOWN} covers missing, expired, or conflicting evidence.
 */
public enum Assurance {
    /** Current proof confirms the host actively enforces the exact requested scope. */
    ENFORCED,
    /** Host provides telemetry or observation only without active enforcement. */
    OBSERVE_ONLY,
    /** Host affirmatively reports that the capability is unavailable on this target. */
    UNSUPPORTED,
    /** Evidence is missing, expired, contradictory, or cannot be verified. */
    UNKNOWN
}
