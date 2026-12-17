package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Map;

/**
 * Atomic transaction commit receipt returned by a {@link RunStore}.
 *
 * @param watermark the nonnegative global commit watermark assigned by the store
 * @param revisions immutable map from updated row keys to their committed nonnegative revisions
 * @param committedAt the store UTC timestamp when the transaction committed
 */
public record Commit(
        long watermark,
        Map<RowKey, Long> revisions,
        Instant committedAt) {

    /** Validates watermark, timestamp, and defensively copies committed row revisions. */
    public Commit {
        Validation.requireNonNegative(watermark, "watermark");
        revisions = Validation.copyMap(revisions, "revisions");
        for (Long revision : revisions.values()) {
            Validation.requireNonNegative(revision, "revisions value");
        }
        Validation.requireNonNull(committedAt, "committedAt");
    }
}
