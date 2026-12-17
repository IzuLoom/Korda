package io.github.izuloom.korda.harness.usage;

/**
 * Outcome status returned when ingesting a {@link UsageObservation} into {@link UsageSink}.
 */
public enum IngestStatus {
    /** Observation created or finalized an authoritative revision or recorded a scope gap. */
    RECORDED,
    /** Observation matched a previously committed observation ID and canonical digest or corroborating chunk. */
    DUPLICATE,
    /** Observation was recorded as non-authoritative preview or incomplete delta evidence. */
    PROVISIONAL,
    /** Observation contradicted established evidence and was quarantined for audit. */
    QUARANTINED
}
