package io.github.izuloom.korda.execution;

/**
 * Policy governing how an output pump handles bytes produced beyond the per-channel retention cap.
 */
public enum Overflow {
    /** Discard retained suffix bytes while continuing to drain and hash the full observed stream. */
    GAP,
    /** Initiate process termination with {@code OUTPUT_LIMIT} while continuing to drain output. */
    TERMINATE
}
