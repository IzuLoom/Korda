package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Optional;

/**
 * Common metadata header carried by every {@link RunEvent} subtype.
 *
 * <p>Durable run events start at sequence {@code 1}; synthetic {@code StreamGap} events may carry
 * {@code 0} when no prior event has been delivered.</p>
 *
 * @param schemaVersion positive wire schema version
 * @param streamId the run identifier owning this event stream
 * @param seq nonnegative event sequence number within the stream
 * @param eventId case-sensitive event identifier (1 to 128 ASCII identifier characters)
 * @param occurredAt UTC instant when the event occurred
 * @param correlationId case-sensitive correlation identifier (1 to 128 ASCII identifier characters)
 * @param causationId optional case-sensitive causation identifier (1 to 128 ASCII identifier characters)
 * @param cursor exclusive stream continuation cursor bound to scope, stream, and sequence
 */
public record EventHeader(
        int schemaVersion,
        RunId streamId,
        long seq,
        String eventId,
        Instant occurredAt,
        String correlationId,
        Optional<String> causationId,
        Cursor cursor) {

    /** Validates schema version, identifiers, sequence number, and optional causation ID. */
    public EventHeader {
        Validation.requirePositive(schemaVersion, "schemaVersion");
        Validation.requireNonNull(streamId, "streamId");
        Validation.requireNonNegative(seq, "seq");
        Validation.requireId(eventId, "eventId");
        Validation.requireNonNull(occurredAt, "occurredAt");
        Validation.requireId(correlationId, "correlationId");
        Validation.requireOptional(causationId, "causationId");
        causationId.ifPresent(id -> Validation.requireId(id, "causationId"));
        Validation.requireNonNull(cursor, "cursor");
    }
}
