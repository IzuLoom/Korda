package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.Detail;
import io.github.izuloom.korda.execution.ExecutionEvent;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionJournal;
import io.github.izuloom.korda.execution.RuntimeRow;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Durable event construction and atomic journal commit helper producing schema-version-1 events
 * with 128-bit random identifiers and empty internal cursor placeholders.
 */
public final class EventLog {
    private static final ThreadLocal<SecureRandom> RANDOM = ThreadLocal.withInitial(SecureRandom::new);

    /** Prevents instantiation of this stateless event helper. */
    private EventLog() {}

    /**
     * Generates a fresh 128-bit random lowercase hexadecimal identifier suitable for event,
     * receipt, plan, or owner identifiers.
     *
     * @param prefix short ASCII prefix matching identifier grammar
     * @return unique identifier string
     */
    public static String newRandomId(String prefix) {
        byte[] bytes = new byte[16];
        RANDOM.get().nextBytes(bytes);
        return prefix + ExecutionCodec.toHex(bytes);
    }

    /**
     * Constructs one durable schema-version-1 {@link ExecutionEvent} with an empty internal cursor
     * placeholder (hydrated to a recipient-scoped token on read).
     *
     * @param executionId owning execution identifier
     * @param seq strictly positive contiguous sequence number
     * @param occurredAt UTC occurrence instant in whole milliseconds
     * @param correlationId correlation identifier
     * @param causationId optional causing event identifier
     * @param detail typed event payload
     * @return immutable {@link ExecutionEvent}
     */
    public static ExecutionEvent newEvent(
            ExecutionId executionId,
            long seq,
            Instant occurredAt,
            String correlationId,
            Optional<String> causationId,
            Detail detail) {
        return new ExecutionEvent(
                1,
                executionId,
                seq,
                newRandomId("ev-"),
                Instant.ofEpochMilli(occurredAt.toEpochMilli()),
                correlationId,
                causationId,
                CursorAccess.ORIGIN,
                detail);
    }

    /**
     * Commits {@code nextRow} and {@code events} atomically at {@code expectedRevision} via
     * {@code journal}.
     *
     * @param journal durable execution journal
     * @param expectedRevision expected current journal revision
     * @param nextRow next runtime row with {@code revision == expectedRevision + 1}
     * @param events contiguous events to append atomically
     * @return {@code true} if the CAS commit succeeded; {@code false} on revision or epoch conflict
     */
    public static boolean commit(
            ExecutionJournal journal,
            long expectedRevision,
            RuntimeRow nextRow,
            List<ExecutionEvent> events) {
        Objects.requireNonNull(journal, "journal");
        Objects.requireNonNull(nextRow, "nextRow");
        Objects.requireNonNull(events, "events");
        return journal.commit(expectedRevision, nextRow, List.copyOf(events));
    }
}
