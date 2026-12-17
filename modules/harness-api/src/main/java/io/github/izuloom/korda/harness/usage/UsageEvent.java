package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Map;

/**
 * Immutable usage change event persisted in the ledger outbox and delivered to authorized watchers.
 *
 * <p>Persisted events always carry an empty {@link Cursor}; each authorized watch delivery
 * substitutes a freshly issued scope-bound exclusive resume cursor.</p>
 *
 * @param kind classification of the usage change
 * @param eventId stable deterministic event identifier preserved across redeliveries
 * @param scope originating usage scope of the affected fact
 * @param seq nonnegative ledger sequence number
 * @param cursor empty when persisted, or scope-bound exclusive resume cursor on watch delivery
 * @param factId identifier of the affected usage fact
 * @param revision fact revision associated with this change
 * @param delta signed per-field deltas for fields known in both old and new revisions (may be negative)
 * @param coverage resulting coverage classification
 * @param occurredAt UTC timestamp when the change occurred
 */
public record UsageEvent(
        UsageKind kind,
        String eventId,
        UsageScope scope,
        long seq,
        Cursor cursor,
        UsageFactId factId,
        long revision,
        Map<String, Long> delta,
        Coverage coverage,
        Instant occurredAt) {
    /** Validates non-null fields, nonnegative sequence and revision, and copies {@code delta}. */
    public UsageEvent {
        Validation.requireNonNull(kind, "kind");
        Validation.requireNonBlank(eventId, "eventId");
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNegative(seq, "seq");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(factId, "factId");
        Validation.requireNonNegative(revision, "revision");
        delta = Validation.copyOrderedMap(delta, "delta");
        for (String key : delta.keySet()) {
            Validation.requireNonBlank(key, "delta key");
        }
        Validation.requireNonNull(coverage, "coverage");
        Validation.requireNonNull(occurredAt, "occurredAt");
    }
}
