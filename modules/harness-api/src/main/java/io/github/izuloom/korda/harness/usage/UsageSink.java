package io.github.izuloom.korda.harness.usage;

import java.util.concurrent.CompletionStage;

/**
 * Trusted write-side ingestion port for recording provider observations and audited corrections.
 *
 * <p>Confined strictly to trusted host collectors and provider adapters; end users and read-only
 * observers must never receive a {@code UsageSink}.</p>
 */
public interface UsageSink {
    /**
     * Validates, reduces, and durably records a {@link UsageObservation}.
     *
     * @param observation trusted observation payload
     * @return stage completing with the {@link IngestResult}
     */
    CompletionStage<IngestResult> record(UsageObservation observation);

    /**
     * Validates and durably appends a new authoritative revision for an existing usage fact.
     *
     * @param correction trusted correction payload
     * @return stage completing with the {@link CorrectionReceipt}
     */
    CompletionStage<CorrectionReceipt> correct(UsageCorrection correction);
}
