package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Immutable durable log entry persisted in {@link UsageStore}.
 *
 * <p>Each entry carries a positive monotonic sequence number, a kind-prefixed {@code sourceId}
 * ({@code o/<observationId>} or {@code c/<correctionId>}), its canonical lowercase SHA-256
 * {@code sourceDigest}, and exactly one of {@code observation} or {@code correction}. An absent
 * {@code event} denotes a corroborating entry with no public change.</p>
 *
 * @param seq positive contiguous ledger sequence number
 * @param sourceId non-blank kind-prefixed source identifier
 * @param sourceDigest 64-character lowercase hexadecimal SHA-256 digest of the canonical source payload
 * @param factId deterministic usage fact identifier affected by this entry
 * @param revision nonnegative effective revision ({@code 0} for provisional, {@code >= 1} for definitive)
 * @param observation optional observation payload; mutually exclusive with {@code correction}
 * @param correction optional correction payload; mutually exclusive with {@code observation}
 * @param event optional outbox usage event carrying an empty persisted cursor
 */
public record StoreEntry(
        long seq,
        String sourceId,
        String sourceDigest,
        UsageFactId factId,
        long revision,
        Optional<UsageObservation> observation,
        Optional<UsageCorrection> correction,
        Optional<UsageEvent> event) {
    /** Validates positive sequence, SHA-256 digest, nonnegative revision, and observation/correction XOR. */
    public StoreEntry {
        Validation.requirePositive(seq, "seq");
        Validation.requireNonBlank(sourceId, "sourceId");
        Validation.requireSha256(sourceDigest, "sourceDigest");
        Validation.requireNonNull(factId, "factId");
        Validation.requireNonNegative(revision, "revision");
        Validation.requireOptional(observation, "observation");
        Validation.requireOptional(correction, "correction");
        Validation.requireOptional(event, "event");
        if (observation.isPresent() == correction.isPresent()) {
            throw new IllegalArgumentException("StoreEntry must contain exactly one of observation or correction");
        }
    }
}
