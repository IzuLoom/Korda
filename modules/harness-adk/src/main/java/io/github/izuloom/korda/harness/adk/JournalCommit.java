package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

/**
 * Immutable commit receipt returned by {@link SessionJournal#append(JournalAppend)} and
 * {@link SessionJournal#delete(JournalKey, long, long)}.
 *
 * @param key durable session identity key
 * @param revision committed head revision after the mutation
 * @param seq committed event sequence watermark
 * @param duplicate {@code true} when an identical replay matched an already-committed entry
 */
public record JournalCommit(JournalKey key, long revision, long seq, boolean duplicate) {

    /**
     * Validates non-null key and nonnegative revision and sequence numbers synchronously.
     *
     * @throws NullPointerException if {@code key} is null
     * @throws IllegalArgumentException if {@code revision < 0} or {@code seq < 0}
     */
    public JournalCommit {
        AdkChecks.requireNonNull(key, "key");
        AdkChecks.requireNonNegative(revision, "revision");
        AdkChecks.requireNonNegative(seq, "seq");
    }
}
