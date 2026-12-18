package io.github.izuloom.korda.device.jdk.internal;

import java.util.Objects;
import java.util.function.DoubleSupplier;

/**
 * Deterministic DEV-C01 reconnect backoff and heartbeat liveness calculator.
 *
 * <p>Implements full jitter in {@code [0, min(30000, 250 * 2^min(attempt, 7))]} milliseconds,
 * resetting the attempt counter only after 60,000 ms of continuous healthy {@code ONLINE}
 * operation. Heartbeat cadence is 10,000 ms, suspicion threshold is 20,000 ms without verified
 * business renewal, and lease expiry is 30,000 ms.
 */
public final class Reconnect {

    /** Base exponential backoff unit in milliseconds. */
    public static final long BASE_DELAY_MS = 250L;

    /** Maximum reconnect delay ceiling in milliseconds. */
    public static final long MAX_DELAY_MS = 30_000L;

    /** Maximum exponent applied to {@link #BASE_DELAY_MS}. */
    public static final int MAX_EXPONENT = 7;

    /** Continuous healthy duration required before resetting reconnect backoff. */
    public static final long HEALTHY_RESET_MS = 60_000L;

    /** Application heartbeat interval in milliseconds. */
    public static final long HEARTBEAT_INTERVAL_MS = 10_000L;

    /** Elapsed time without verified business renewal before entering {@code SUSPECT}. */
    public static final long SUSPECT_THRESHOLD_MS = 20_000L;

    /** Elapsed time without verified business renewal before expiring the transport lease. */
    public static final long LEASE_EXPIRY_MS = 30_000L;

    private final DoubleSupplier unitRandom;
    private int attempts;
    private long onlineSinceMs = -1L;

    /**
     * Creates a reconnect scheduler using the supplied uniform random fraction source in
     * {@code [0.0, 1.0)}.
     *
     * @param unitRandom supplier returning values in {@code [0.0, 1.0]} for deterministic testing
     */
    public Reconnect(DoubleSupplier unitRandom) {
        this.unitRandom = Objects.requireNonNull(unitRandom, "unitRandom");
    }

    /**
     * Computes the deterministic upper bound in milliseconds for the given 0-based retry attempt.
     *
     * @param attempt zero-based reconnect attempt count
     * @return inclusive delay cap {@code min(30000, 250 * 2^min(attempt, 7))}
     */
    public static long capMillis(int attempt) {
        int clamped = Math.max(0, Math.min(attempt, MAX_EXPONENT));
        long raw = BASE_DELAY_MS << clamped;
        return Math.min(MAX_DELAY_MS, raw);
    }

    /**
     * Computes the next full-jitter delay in milliseconds and advances the attempt counter.
     *
     * @return delay in {@code [0, capMillis(currentAttempt)]}
     */
    public synchronized long nextDelayMillis() {
        long cap = capMillis(attempts);
        attempts = Math.min(attempts + 1, MAX_EXPONENT + 1);
        onlineSinceMs = -1L;
        double sample = unitRandom.getAsDouble();
        if (Double.isNaN(sample) || sample <= 0.0d) {
            return 0L;
        }
        if (sample >= 1.0d) {
            return cap;
        }
        return (long) Math.floor(sample * (cap + 1L));
    }

    /**
     * Marks the timestamp at which the connection entered healthy {@code ONLINE} operation.
     *
     * @param nowMs current monotonic or clock millisecond instant
     */
    public synchronized void markOnline(long nowMs) {
        if (onlineSinceMs < 0L) {
            onlineSinceMs = nowMs;
        }
    }

    /**
     * Resets the reconnect attempt counter if the session has remained healthy for at least
     * {@link #HEALTHY_RESET_MS}.
     *
     * @param nowMs current millisecond instant
     * @return {@code true} if the healthy threshold was satisfied and attempts were reset
     */
    public synchronized boolean checkHealthyReset(long nowMs) {
        if (onlineSinceMs >= 0L && nowMs - onlineSinceMs >= HEALTHY_RESET_MS) {
            attempts = 0;
            return true;
        }
        return false;
    }

    /**
     * Clears the active online timestamp when leaving healthy {@code ONLINE} status.
     */
    public synchronized void markUnhealthy() {
        onlineSinceMs = -1L;
    }

    /**
     * Returns the current reconnect attempt counter for diagnostics and tests.
     *
     * @return current attempt count
     */
    public synchronized int attempts() {
        return attempts;
    }
}
