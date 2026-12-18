package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

/**
 * Immutable pending outbox projection record returned by {@link SessionJournal#pending(JournalKey, int)}.
 *
 * <p>Delivered in strictly increasing sequence order so the adapter can project committed ADK
 * events into {@link io.github.izuloom.korda.harness.RunStore} idempotently and acknowledge them
 * once durable receipts are confirmed.</p>
 *
 * @param key durable session identity key
 * @param outboxId deterministic outbox identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param event committed journal event metadata whose {@code resultingState} matches this entry
 * @param prefixDigest lowercase 64-character SHA-256 hex chain digest through {@code event.seq()}
 */
public record Projection(
        JournalKey key,
        String outboxId,
        JournalEvent event,
        String prefixDigest) {

    /**
     * Validates non-null fields, strict {@code outboxId} grammar, and SHA-256 {@code prefixDigest}.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code outboxId} or {@code prefixDigest} is invalid
     */
    public Projection {
        AdkChecks.requireNonNull(key, "key");
        AdkChecks.requireSafeId(outboxId, "outboxId");
        AdkChecks.requireNonNull(event, "event");
        AdkChecks.requireSha256(prefixDigest, "prefixDigest");
    }
}
