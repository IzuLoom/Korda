package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

/**
 * Immutable slot binding a {@link JournalKey}, payload {@link ValueRole}, destination sequence
 * number, and source event identifier into authenticated encryption associated data (AAD).
 *
 * <p>Sequence {@code 0} permits only {@link ValueRole#STATE} with {@code eventId == "seed"}.
 * Sequences {@code >= 1} accept {@link ValueRole#EVENT}, {@link ValueRole#STATE}, or
 * {@link ValueRole#DELTA} with a strict {@code [A-Za-z0-9_-]{1,128}} event identifier.</p>
 *
 * @param key durable session key
 * @param role protected payload role
 * @param seq nonnegative destination sequence ({@code 0} for seed, {@code >= 1} for events)
 * @param eventId {@code "seed"} when {@code seq == 0}, or strict source event identifier
 */
public record JournalSlot(JournalKey key, ValueRole role, long seq, String eventId) {

    /**
     * Validates slot identity, role-sequence rules, and strict {@code eventId} grammar synchronously.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code seq < 0}, {@code seq == 0} does not use
     *     {@link ValueRole#STATE} and {@code "seed"}, or {@code eventId} violates
     *     {@code [A-Za-z0-9_-]{1,128}}
     */
    public JournalSlot {
        AdkChecks.requireNonNull(key, "key");
        AdkChecks.requireNonNull(role, "role");
        AdkChecks.requireNonNegative(seq, "seq");
        AdkChecks.requireSafeId(eventId, "eventId");
        if (seq == 0L) {
            if (role != ValueRole.STATE || !"seed".equals(eventId)) {
                throw new IllegalArgumentException("Sequence 0 slot requires role=STATE and eventId='seed'");
            }
        }
    }
}
