package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Result returned by {@link UsageSink#record(UsageObservation)}.
 *
 * @param status ingestion classification ({@code RECORDED}, {@code DUPLICATE}, {@code PROVISIONAL}, or {@code QUARANTINED})
 * @param factId deterministic usage fact identifier derived for the observation
 * @param revision effective nonnegative revision of the fact ({@code 0} when provisional)
 */
public record IngestResult(
        IngestStatus status,
        UsageFactId factId,
        long revision) {
    /** Validates non-null status and fact identifier and nonnegative revision. */
    public IngestResult {
        Validation.requireNonNull(status, "status");
        Validation.requireNonNull(factId, "factId");
        Validation.requireNonNegative(revision, "revision");
    }
}
