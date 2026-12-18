package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Objects;
import java.util.Optional;

/**
 * Authoritative dispatch journal reservation binding a length-framed key digest, eight-field
 * dispatch digest, positive fencing epoch, lifecycle {@link State} and optional committed terminal
 * result.
 *
 * <p>For {@code key}, use the same four-byte big-endian length framing as {@link Dispatch}
 * over three UTF-8 fields in order. Hash the framed tenant, subject and idempotency key with
 * SHA-256 and encode the result as lowercase hex. The journal must compare the original tuple
 * as well as the hash when looking up an existing reservation.
 *
 * @param key lowercase 64-character SHA-256 handle over length-framed tenant, subject and
 *     idempotency key
 * @param digest lowercase 64-character SHA-256 dispatch digest
 * @param epoch strictly positive owner fencing epoch
 * @param state reservation lifecycle state
 * @param previous committed terminal result, present if and only if {@code state == State.COMPLETE}
 */
public record Reservation(
        String key, String digest, long epoch, State state, Optional<DispatchResult> previous) {
    /**
     * Lifecycle states of a durable dispatch reservation.
     */
    public enum State {
        /** Reserved and eligible for a single atomic consume transition. */
        NEW,
        /** Consumed by one handler and currently executing without a committed terminal outcome. */
        IN_FLIGHT,
        /** Settled with an immutable committed {@link DispatchResult}. */
        COMPLETE
    }

    /**
     * Validates SHA-256 digests, positive epoch, non-null state and {@code previous} consistency.
     *
     * @throws NullPointerException if {@code key}, {@code digest}, {@code state} or
     *     {@code previous} is null
     * @throws IllegalArgumentException if digests are malformed, {@code epoch <= 0}, or
     *     {@code previous} presence disagrees with {@code state}
     */
    public Reservation {
        FieldLimits.requireSha256Hex(key, "key");
        FieldLimits.requireSha256Hex(digest, "digest");
        FieldLimits.requirePositiveLong(epoch, "epoch");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(previous, "previous");
        if (state == State.COMPLETE) {
            if (previous.isEmpty()) {
                throw new IllegalArgumentException("COMPLETE reservation requires a previous DispatchResult");
            }
        } else if (previous.isPresent()) {
            throw new IllegalArgumentException(state + " reservation must not carry a previous DispatchResult");
        }
    }

    /**
     * Returns a sanitized type-name representation omitting key, digest and result metadata.
     *
     * @return {@code "Reservation"}
     */
    @Override
    public final String toString() {
        return "Reservation";
    }
}
