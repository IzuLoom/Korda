package io.github.izuloom.korda.harness.usage;

/**
 * Completeness classification of usage observations for an attempt, scope, or rollup.
 */
public enum Coverage {
    /** All physical sends are accounted for with authoritative, non-conflicting counts. */
    COMPLETE,
    /** Some evidence is confirmed, while gaps, unresolved attempts, or discrepancies remain. */
    PARTIAL,
    /** No reliable confirmed observations exist or only opaque gap evidence is present. */
    UNKNOWN
}
