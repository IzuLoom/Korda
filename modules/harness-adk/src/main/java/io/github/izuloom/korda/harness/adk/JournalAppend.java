package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

/**
 * Atomic compare-and-swap append request binding session state, event payload, and outbox marker
 * under the active writer {@link Lease} (AD-T04 / AD-J05).
 *
 * <p>Implementations deduplicate by {@code (session, eventId)} before checking
 * {@code expectedRevision} and reject changed event digests with {@code JOURNAL_CONFLICT}.</p>
 *
 * @param key session journal isolation key
 * @param expectedRevision expected current head revision for optimistic compare-and-swap
 * @param writer active writer lease carrying the fencing epoch
 * @param event immutable journal event snapshot to persist atomically
 * @param outboxId durable outbox correlation identifier bound to the same transaction
 */
public record JournalAppend(
        JournalKey key,
        long expectedRevision,
        Lease writer,
        JournalEvent event,
        String outboxId) {

    /**
     * Validates non-null components, non-negative {@code expectedRevision}, and bounded opaque
     * {@code outboxId}.
     *
     * @param key session journal isolation key
     * @param expectedRevision expected current head revision ({@code >= 0})
     * @param writer active writer lease
     * @param event immutable journal event snapshot
     * @param outboxId non-blank opaque outbox correlation identifier
     */
    public JournalAppend {
        AdkChecks.requireNonNull(key, "key");
        if (expectedRevision < 0L) {
            throw new IllegalArgumentException("expectedRevision must be non-negative");
        }
        AdkChecks.requireNonNull(writer, "writer");
        AdkChecks.requireNonNull(event, "event");
        AdkChecks.requireIdentifier(outboxId, "outboxId");
    }

    /**
     * Returns a safe summary free of session payload data.
     *
     * @return constant redacted summary {@code "JournalAppend"}
     */
    @Override
    public final String toString() {
        return "JournalAppend";
    }
}
