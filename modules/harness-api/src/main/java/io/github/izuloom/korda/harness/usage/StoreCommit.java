package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Commit outcome returned by {@link UsageStore#append(String, long, StoreEntry)}.
 *
 * @param duplicate {@code true} if the source ID and digest matched an already-committed entry
 * @param seq positive committed ledger sequence number
 * @param factId usage fact identifier committed by this entry
 * @param revision nonnegative revision committed by this entry
 */
public record StoreCommit(
        boolean duplicate,
        long seq,
        UsageFactId factId,
        long revision) {
    /** Validates positive sequence, non-null fact identifier, and nonnegative revision. */
    public StoreCommit {
        Validation.requirePositive(seq, "seq");
        Validation.requireNonNull(factId, "factId");
        Validation.requireNonNegative(revision, "revision");
    }
}
