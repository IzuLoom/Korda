package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Durable schema-version-1 execution event carrying contiguous sequence, unique event identity,
 * occurrence timestamp, correlation metadata, observation-scoped cursor, and typed {@link Detail}.
 *
 * @param schemaVersion event schema version (must be {@code 1})
 * @param executionId owning execution identifier
 * @param seq strictly positive contiguous per-execution sequence number starting at 1
 * @param eventId unique event identifier
 * @param occurredAt UTC occurrence instant in whole milliseconds
 * @param correlationId correlation identifier linking related operations
 * @param causationId optional causing event identifier
 * @param cursor observation-specific cursor positioned at {@code seq}
 * @param detail typed event payload variant
 */
public record ExecutionEvent(
        int schemaVersion,
        ExecutionId executionId,
        long seq,
        String eventId,
        Instant occurredAt,
        String correlationId,
        Optional<String> causationId,
        Cursor cursor,
        Detail detail) {
    /**
     * Validates schema version 1, positive sequence, identifiers, whole-millisecond timestamp,
     * cursor, and payload detail.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if schema version is not 1, {@code seq <= 0}, or any ID/timestamp is malformed
     */
    public ExecutionEvent {
        if (schemaVersion != 1) {
            throw new IllegalArgumentException("schemaVersion must be 1");
        }
        Objects.requireNonNull(executionId, "executionId");
        if (seq <= 0L) {
            throw new IllegalArgumentException("seq must be positive");
        }
        Validation.requireId(eventId, "eventId");
        Validation.requireWholeMillis(occurredAt, "occurredAt");
        Validation.requireId(correlationId, "correlationId");
        Objects.requireNonNull(causationId, "causationId");
        causationId.ifPresent(id -> Validation.requireId(id, "causationId"));
        Objects.requireNonNull(cursor, "cursor");
        Objects.requireNonNull(detail, "detail");
    }

    /**
     * Renders this execution event in redacted form.
     *
     * @return {@code "ExecutionEvent[redacted]"}
     */
    @Override
    public final String toString() {
        return "ExecutionEvent[redacted]";
    }
}
