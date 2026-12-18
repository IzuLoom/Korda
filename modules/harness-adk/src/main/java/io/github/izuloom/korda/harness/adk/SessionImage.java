package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

/**
 * Immutable snapshot of one durable ADK session head stored in a {@link SessionJournal}.
 *
 * <p>Schema version {@code 1} records the pinned SDK version, optimistic-concurrency revision,
 * contiguous last event sequence, authenticated chain prefix digest, protected state reference,
 * and tombstone flag.</p>
 *
 * @param key durable session identity key
 * @param schemaVersion positive journal schema version ({@code 1} in v1)
 * @param sdkVersion non-blank pinned ADK SDK version string
 * @param revision nonnegative monotonic optimistic-concurrency revision
 * @param lastSeq nonnegative highest contiguous committed event sequence ({@code 0} at seed)
 * @param prefixDigest lowercase 64-character SHA-256 hex chain digest through {@code lastSeq}
 * @param state protected reference to the committed canonical state snapshot at {@code lastSeq}
 * @param deleted {@code true} once the session head has been irreversibly tombstoned
 */
public record SessionImage(
        JournalKey key,
        int schemaVersion,
        String sdkVersion,
        long revision,
        long lastSeq,
        String prefixDigest,
        ProtectedValue state,
        boolean deleted) {

    /**
     * Validates all session image fields and bounds synchronously.
     *
     * @throws NullPointerException if any reference component is null
     * @throws IllegalArgumentException if {@code schemaVersion <= 0}, {@code sdkVersion} is blank,
     *     {@code revision < 0}, {@code lastSeq < 0}, or {@code prefixDigest} is not valid SHA-256 hex
     */
    public SessionImage {
        AdkChecks.requireNonNull(key, "key");
        AdkChecks.requirePositive(schemaVersion, "schemaVersion");
        AdkChecks.requireNonBlank(sdkVersion, "sdkVersion");
        AdkChecks.requireNonNegative(revision, "revision");
        AdkChecks.requireNonNegative(lastSeq, "lastSeq");
        AdkChecks.requireSha256(prefixDigest, "prefixDigest");
        AdkChecks.requireNonNull(state, "state");
    }
}
