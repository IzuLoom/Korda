package io.github.izuloom.korda.device.internal;

import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Reservation;

import java.util.Objects;

/**
 * Pure DEV-C01 dispatch reservation state transitions, pre-consume denial arbitration, idempotent
 * completion vs conflict quarantine checks, and duplicate observer backoff schedule.
 */
public final class ReservationRules {
    /** Duplicate observer backoff delays in milliseconds per DEV-C01 rehearsal rules. */
    private static final long[] OBSERVE_BACKOFF_MS = {0L, 100L, 200L, 400L, 800L, 1_000L};

    /** Prevents instantiation of this stateless reservation rule utility. */
    private ReservationRules() {}

    /**
     * Returns the wait delay in milliseconds before the given 0-based duplicate observer attempt.
     *
     * @param attemptIndex 0-based observer poll index
     * @return delay in milliseconds ({@code 0, 100, 200, 400, 800, 1000, 1000, ...})
     * @throws IllegalArgumentException if {@code attemptIndex < 0}
     */
    public static long observeDelayMs(int attemptIndex) {
        if (attemptIndex < 0) {
            throw new IllegalArgumentException("attemptIndex must be nonnegative");
        }
        return attemptIndex < OBSERVE_BACKOFF_MS.length
                ? OBSERVE_BACKOFF_MS[attemptIndex]
                : OBSERVE_BACKOFF_MS[OBSERVE_BACKOFF_MS.length - 1];
    }

    /**
     * Checks that two dispatch digests agree under the same reservation key, throwing
     * {@code IDEMPOTENCY_CONFLICT} on mismatch.
     *
     * @param existingDigest digest stored on the durable reservation
     * @param incomingDigest digest of the incoming dispatch
     * @param traceId trace identifier for sanitized error reporting
     * @throws DeviceException with {@code IDEMPOTENCY_CONFLICT} if the digests differ
     */
    public static void requireMatchingDigest(String existingDigest, String incomingDigest, String traceId) {
        FieldLimits.requireSha256Hex(existingDigest, "existingDigest");
        FieldLimits.requireSha256Hex(incomingDigest, "incomingDigest");
        FieldLimits.requirePlainId(traceId, "traceId");
        if (!existingDigest.equals(incomingDigest)) {
            throw new DeviceException(new Problem(
                    "IDEMPOTENCY_CONFLICT",
                    "Idempotency key reused with different dispatch digest",
                    false,
                    0L,
                    traceId));
        }
    }

    /**
     * Evaluates whether a conditional transition from {@link Reservation.State#NEW} is eligible
     * under the matching reservation key, digest and active owner epoch.
     *
     * @param currentState durable reservation state
     * @param storedKey durable reservation key
     * @param storedDigest durable dispatch digest
     * @param storedEpoch durable owner epoch
     * @param reservation caller-supplied reservation handle
     * @param owner caller-supplied owner lease
     * @return {@code true} if the reservation is still {@link Reservation.State#NEW} and matches
     */
    public static boolean canTransitionFromNew(
            Reservation.State currentState,
            String storedKey,
            String storedDigest,
            long storedEpoch,
            Reservation reservation,
            Lease owner) {
        Objects.requireNonNull(currentState, "currentState");
        Objects.requireNonNull(reservation, "reservation");
        Objects.requireNonNull(owner, "owner");
        return currentState == Reservation.State.NEW
                && storedKey.equals(reservation.key())
                && storedDigest.equals(reservation.digest())
                && storedEpoch == reservation.epoch()
                && storedEpoch == owner.epoch();
    }

    /**
     * Compares an incoming completion {@link DispatchResult} against an already committed terminal
     * result.
     *
     * @param committed already committed terminal result
     * @param incoming newly offered terminal result
     * @return {@code true} if both results are byte-for-byte identical (idempotent completion), or
     *     {@code false} if they conflict and require quarantine
     */
    public static boolean isIdempotentCompletion(DispatchResult committed, DispatchResult incoming) {
        Objects.requireNonNull(committed, "committed");
        Objects.requireNonNull(incoming, "incoming");
        return committed.equals(incoming);
    }

    /**
     * Creates a sanitized non-retryable {@code IDEMPOTENCY_CONFLICT} {@link DeviceException}.
     *
     * @param message safe explanation of at most 256 UTF-8 bytes
     * @param traceId trace identifier
     * @return {@code IDEMPOTENCY_CONFLICT} exception
     */
    public static DeviceException idempotencyConflict(String message, String traceId) {
        return new DeviceException(new Problem("IDEMPOTENCY_CONFLICT", message, false, 0L, traceId));
    }

    /**
     * Creates a sanitized non-retryable {@code UNKNOWN} {@link DeviceException} for unresolved
     * post-admission or post-consume uncertainty.
     *
     * @param message safe explanation of at most 256 UTF-8 bytes
     * @param traceId trace identifier
     * @return {@code UNKNOWN} exception
     */
    public static DeviceException unknownOutcome(String message, String traceId) {
        return new DeviceException(new Problem("UNKNOWN", message, false, 0L, traceId));
    }
}
