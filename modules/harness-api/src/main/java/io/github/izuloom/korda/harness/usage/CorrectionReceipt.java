package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Receipt returned by {@link UsageSink#correct(UsageCorrection)} upon durable commit or deduplication.
 *
 * @param factId identifier of the corrected usage fact
 * @param revision new authoritative revision number assigned to the correction
 * @param sequence committed ledger sequence number of the correction entry
 */
public record CorrectionReceipt(
        UsageFactId factId,
        long revision,
        long sequence) {
    /** Validates non-null fact identifier, positive sequence, and positive revision. */
    public CorrectionReceipt {
        Validation.requireNonNull(factId, "factId");
        Validation.requirePositive(revision, "revision");
        Validation.requirePositive(sequence, "sequence");
    }
}
