package io.github.izuloom.korda.harness.usage;

/**
 * Event classification emitted by the usage ledger outbox and watch stream.
 */
public enum UsageKind {
    /** A provisional or non-authoritative estimate was recorded. */
    ESTIMATED,
    /** An authoritative terminal revision was confirmed for a physical attempt. */
    CONFIRMED,
    /** An existing authoritative fact was superseded by a trusted correction revision. */
    CORRECTED,
    /** Coverage completeness, gap state, or field availability changed without a valid numeric delta. */
    COVERAGE_CHANGED
}
