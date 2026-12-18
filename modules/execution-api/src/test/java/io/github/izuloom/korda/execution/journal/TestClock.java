package io.github.izuloom.korda.execution.journal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Deterministic UTC {@link Clock} and independently stepped monotonic nanosecond ticker for
 * reproducible lifecycle, lease, backoff, and deadline tests.
 */
public final class TestClock extends Clock implements LongSupplier {
    private final AtomicLong utcMillis;
    private final AtomicLong monoNanos;

    /**
     * Creates a deterministic test clock initialized to {@code initialUtc}.
     *
     * @param initialUtc starting UTC instant in whole milliseconds
     */
    public TestClock(Instant initialUtc) {
        this.utcMillis = new AtomicLong(initialUtc.toEpochMilli());
        this.monoNanos = new AtomicLong(1_000_000_000L);
    }

    /**
     * Advances both UTC and monotonic clocks by {@code duration}.
     *
     * @param duration nonnegative duration to advance
     */
    public void advance(Duration duration) {
        utcMillis.addAndGet(duration.toMillis());
        monoNanos.addAndGet(duration.toNanos());
    }

    /**
     * Advances only the UTC wall clock by {@code millis} without modifying monotonic time.
     *
     * @param millis milliseconds to add (may be negative to test clock rollback immunity)
     */
    public void advanceUtcMillis(long millis) {
        utcMillis.addAndGet(millis);
    }

    /**
     * Advances only the monotonic nanosecond ticker by {@code millis}.
     *
     * @param millis nonnegative milliseconds to advance monotonic time
     */
    public void advanceMonoMillis(long millis) {
        monoNanos.addAndGet(millis * 1_000_000L);
    }

    /** Returns the UTC time zone. */
    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    /** Returns this clock unchanged since tests stay in UTC. */
    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }

    /** Returns the current deterministic UTC instant. */
    @Override
    public Instant instant() {
        return Instant.ofEpochMilli(utcMillis.get());
    }

    /** Returns the current deterministic UTC epoch milliseconds. */
    @Override
    public long millis() {
        return utcMillis.get();
    }

    /** Returns the current deterministic monotonic nanoseconds. */
    @Override
    public long getAsLong() {
        return monoNanos.get();
    }
}
