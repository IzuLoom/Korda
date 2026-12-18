package io.github.izuloom.korda.mcp.client.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Monotonic operation deadline combining a relative {@link System#nanoTime()} budget with UTC
 * {@link Clock} identity expiry and optional caller deadlines.
 */
public final class Deadline {
    private final Clock clock;
    private final long deadlineNanos;
    private final Instant utcInstant;

    /** Constructs a monotonic deadline bound to {@code clock}, {@code deadlineNanos}, and {@code utcInstant}. */
    private Deadline(Clock clock, long deadlineNanos, Instant utcInstant) {
        this.clock = clock;
        this.deadlineNanos = deadlineNanos;
        this.utcInstant = utcInstant;
    }

    /**
     * Creates a deadline bounded by the earliest of {@code timeout} from now and {@code identityExpiry}.
     *
     * @param clock UTC clock
     * @param timeout configured positive timeout duration
     * @param identityExpiry exclusive UTC identity expiry
     * @return monotonic deadline instance
     */
    public static Deadline start(Clock clock, Duration timeout, Instant identityExpiry) {
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(identityExpiry, "identityExpiry");
        Instant now = clock.instant();
        Instant byTimeout = now.plus(timeout);
        Instant effectiveUtc = byTimeout.isBefore(identityExpiry) ? byTimeout : identityExpiry;
        Duration effectiveDuration = Duration.between(now, effectiveUtc);
        if (effectiveDuration.isNegative()) {
            effectiveDuration = Duration.ZERO;
        }
        long nanos = safeAddNanos(System.nanoTime(), effectiveDuration);
        return new Deadline(clock, nanos, effectiveUtc);
    }

    /**
     * Creates a deadline bounded by the earliest of {@code timeout}, {@code identityExpiry}, and
     * {@code requestDeadline}.
     *
     * @param clock UTC clock
     * @param timeout configured positive timeout duration
     * @param identityExpiry exclusive UTC identity expiry
     * @param requestDeadline exclusive UTC request deadline
     * @return monotonic deadline instance
     */
    public static Deadline start(
            Clock clock, Duration timeout, Instant identityExpiry, Instant requestDeadline) {
        Objects.requireNonNull(requestDeadline, "requestDeadline");
        Instant earlier = identityExpiry.isBefore(requestDeadline) ? identityExpiry : requestDeadline;
        return start(clock, timeout, earlier);
    }

    /**
     * Returns whether this deadline has already been reached or passed on either monotonic or UTC
     * clock time.
     *
     * @return {@code true} if no positive time remains
     */
    public boolean isExpired() {
        return remainingNanos() <= 0L;
    }

    /**
     * Computes remaining monotonic time, bounded above by remaining UTC time until {@link #utcInstant()}.
     *
     * @return nonnegative remaining duration
     */
    public Duration remaining() {
        long rem = remainingNanos();
        return rem <= 0L ? Duration.ZERO : Duration.ofNanos(rem);
    }

    /**
     * Returns remaining time in nanoseconds, clamped at zero when expired.
     *
     * @return remaining nanoseconds ({@code >= 0})
     */
    public long remainingNanos() {
        long monoRem = deadlineNanos - System.nanoTime();
        if (monoRem <= 0L) {
            return 0L;
        }
        Instant now = clock.instant();
        if (!utcInstant.isAfter(now)) {
            return 0L;
        }
        Duration utcRem = Duration.between(now, utcInstant);
        long utcNanos = toSaturatedNanos(utcRem);
        return Math.min(monoRem, utcNanos);
    }

    /**
     * Returns the exclusive UTC deadline instant.
     *
     * @return exclusive UTC instant
     */
    public Instant utcInstant() {
        return utcInstant;
    }

    /**
     * Returns a narrowed deadline clamped to {@code cap} from now if shorter than this deadline.
     *
     * @param cap maximum duration ceiling
     * @return narrowed deadline
     */
    public Deadline cap(Duration cap) {
        Objects.requireNonNull(cap, "cap");
        Duration rem = remaining();
        if (rem.compareTo(cap) <= 0) {
            return this;
        }
        return start(clock, cap, utcInstant);
    }

    /** Adds a duration to a monotonic nanoTime baseline without overflowing signed 64-bit math. */
    private static long safeAddNanos(long baseNanos, Duration duration) {
        return baseNanos + toSaturatedNanos(duration);
    }

    /** Converts a positive duration to nanoseconds saturated at {@code Long.MAX_VALUE / 2}. */
    private static long toSaturatedNanos(Duration duration) {
        if (duration.isZero() || duration.isNegative()) {
            return 0L;
        }
        long max = Long.MAX_VALUE / 2L;
        long sec = duration.getSeconds();
        if (sec > max / 1_000_000_000L) {
            return max;
        }
        long total = sec * 1_000_000_000L + duration.getNano();
        return Math.min(total, max);
    }
}
