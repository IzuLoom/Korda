package io.github.izuloom.korda.device.internal;

import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Problem;

import java.util.Objects;

/**
 * Pure DEV-C01 lease TTL, epoch counter monotonicity, identity comparison and expiry fencing rules.
 */
public final class LeaseRules {
    /** Maximum lease TTL in milliseconds permitted under Wire v1 (30 seconds). */
    public static final long MAX_TTL_MS = 30_000L;

    /** Heartbeat interval in milliseconds under Wire v1 (10 seconds). */
    public static final long HEARTBEAT_MS = 10_000L;

    /** Missed-renewal threshold in milliseconds entering SUSPECT state (20 seconds). */
    public static final long SUSPECT_MS = 20_000L;

    /** Prevents instantiation of this stateless lease rule utility. */
    private LeaseRules() {}

    /**
     * Validates that a lease TTL is positive and at most {@code 30000} ms under Wire v1.
     *
     * @param ttlMs requested lease TTL in milliseconds
     * @return validated TTL
     * @throws IllegalArgumentException if {@code ttlMs < 1} or {@code ttlMs > 30000}
     */
    public static long requireValidTtlMs(long ttlMs) {
        if (ttlMs < 1L || ttlMs > MAX_TTL_MS) {
            throw new IllegalArgumentException("Lease ttlMs must be in 1..30000");
        }
        return ttlMs;
    }

    /**
     * Computes the next strictly increasing positive epoch counter, failing closed on signed 64-bit
     * counter exhaustion.
     *
     * @param previousEpoch previous durable epoch ({@code 0} when no prior claim exists)
     * @param traceId trace identifier for sanitized error reporting
     * @return {@code previousEpoch + 1}
     * @throws IllegalArgumentException if {@code previousEpoch < 0}
     * @throws DeviceException with {@code INTERNAL} if {@code previousEpoch == Long.MAX_VALUE}
     */
    public static long nextEpoch(long previousEpoch, String traceId) {
        FieldLimits.requireNonNegativeLong(previousEpoch, "previousEpoch");
        FieldLimits.requirePlainId(traceId, "traceId");
        if (previousEpoch == Long.MAX_VALUE) {
            throw new DeviceException(new Problem(
                    "INTERNAL", "Epoch counter exhausted", false, 0L, traceId));
        }
        return previousEpoch + 1L;
    }

    /**
     * Computes the authoritative expiry timestamp {@code nowMs + ttlMs} with overflow protection.
     *
     * @param nowMs positive current authoritative UTC milliseconds
     * @param ttlMs validated Wire v1 TTL in {@code 1..30000}
     * @return positive UTC expiry timestamp
     * @throws IllegalArgumentException if {@code nowMs <= 0}, {@code ttlMs} is invalid, or addition
     *     overflows
     */
    public static long computeExpiresMs(long nowMs, long ttlMs) {
        FieldLimits.requirePositiveLong(nowMs, "nowMs");
        requireValidTtlMs(ttlMs);
        if (nowMs > Long.MAX_VALUE - ttlMs) {
            throw new IllegalArgumentException("Lease expiry overflows signed 64-bit UTC milliseconds");
        }
        return nowMs + ttlMs;
    }

    /**
     * Checks whether two leases describe the exact same active owner tuple
     * {@code (instance, node, connectionId, epoch)}, ignoring volatile {@code expiresMs}.
     *
     * @param active currently recorded owner lease (may be {@code null})
     * @param observed caller-presented lease snapshot
     * @return {@code true} if {@code active} is non-null and matches all four identity fields
     */
    public static boolean matchesOwnerTuple(Lease active, Lease observed) {
        Objects.requireNonNull(observed, "observed");
        if (active == null) {
            return false;
        }
        return active.epoch() == observed.epoch()
                && active.instance().equals(observed.instance())
                && active.node().equals(observed.node())
                && active.connectionId().equals(observed.connectionId());
    }

    /**
     * Checks whether a lease is unexpired at the authoritative UTC time {@code nowMs}.
     *
     * @param lease lease to test
     * @param nowMs current authoritative UTC milliseconds
     * @return {@code true} if {@code nowMs < lease.expiresMs()}
     */
    public static boolean isLive(Lease lease, long nowMs) {
        Objects.requireNonNull(lease, "lease");
        return nowMs < lease.expiresMs();
    }

    /**
     * Checks whether {@code observed} matches the active lease tuple and remains unexpired at
     * {@code nowMs}.
     *
     * @param active currently recorded owner lease (may be {@code null})
     * @param observed caller-presented lease snapshot
     * @param nowMs current authoritative UTC milliseconds
     * @return {@code true} if {@code active} is live and matches {@code observed}
     */
    public static boolean isActiveOwner(Lease active, Lease observed, long nowMs) {
        return matchesOwnerTuple(active, observed) && isLive(active, nowMs);
    }

    /**
     * Builds a renewed {@link Lease} preserving every identity field of {@code active} while
     * updating only {@code expiresMs}.
     *
     * @param active currently live owner lease
     * @param nowMs current authoritative UTC milliseconds
     * @param ttlMs validated Wire v1 TTL in {@code 1..30000}
     * @return renewed lease with updated expiry
     */
    public static Lease renewLease(Lease active, long nowMs, long ttlMs) {
        Objects.requireNonNull(active, "active");
        long newExpiry = computeExpiresMs(nowMs, ttlMs);
        return new Lease(active.instance(), active.node(), active.connectionId(), active.epoch(), newExpiry);
    }
}
