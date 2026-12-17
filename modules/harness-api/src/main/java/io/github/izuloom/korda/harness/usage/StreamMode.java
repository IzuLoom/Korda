package io.github.izuloom.korda.harness.usage;

/**
 * Reporting semantics of sequential usage observations emitted by a capture source.
 */
public enum StreamMode {
    /** Each source sequence carries a cumulative running snapshot rather than an increment. */
    CUMULATIVE,
    /** Each positive contiguous source sequence carries a non-overlapping additive delta. */
    DELTA,
    /** Stream reporting semantics are unknown; observations remain provisional estimates. */
    UNKNOWN,
    /** Source reports a single self-contained observation or corroborating terminal snapshot. */
    SINGLE
}
