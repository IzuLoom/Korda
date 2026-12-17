package io.github.izuloom.korda.device.fixture;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Deterministic fake wall and monotonic clock for test-only authority and timeout verification.
 */
public final class TestClock {
    /** Frozen DEV-C01 Wire v1 test epoch timestamp (1800000000000 ms). */
    public static final long FROZEN_EPOCH_MS = 1_800_000_000_000L;

    private final AtomicLong wallMs;
    private final AtomicLong monotonicMs;

    /**
     * Creates a test clock initialized at {@link #FROZEN_EPOCH_MS} and monotonic zero.
     */
    public TestClock() {
        this(FROZEN_EPOCH_MS);
    }

    /**
     * Creates a test clock initialized at the supplied positive UTC wall-clock time.
     *
     * @param initialWallMs initial wall-clock UTC epoch milliseconds
     */
    public TestClock(long initialWallMs) {
        this.wallMs = new AtomicLong(initialWallMs);
        this.monotonicMs = new AtomicLong(0L);
    }

    /**
     * Returns the current fake UTC wall-clock milliseconds.
     *
     * @return current wall-clock milliseconds
     */
    public long wallMs() {
        return wallMs.get();
    }

    /**
     * Returns the current fake monotonic elapsed milliseconds.
     *
     * @return current monotonic milliseconds
     */
    public long monotonicMs() {
        return monotonicMs.get();
    }

    /**
     * Advances both wall and monotonic clocks by {@code deltaMs}.
     *
     * @param deltaMs nonnegative millisecond delta
     * @return updated wall-clock milliseconds
     */
    public long advanceMs(long deltaMs) {
        if (deltaMs < 0L) {
            throw new IllegalArgumentException("deltaMs must be nonnegative");
        }
        monotonicMs.addAndGet(deltaMs);
        return wallMs.addAndGet(deltaMs);
    }

    /**
     * Sets the fake wall-clock timestamp directly without changing the monotonic counter.
     *
     * @param newWallMs new wall-clock UTC epoch milliseconds
     */
    public void setWallMs(long newWallMs) {
        wallMs.set(newWallMs);
    }
}
