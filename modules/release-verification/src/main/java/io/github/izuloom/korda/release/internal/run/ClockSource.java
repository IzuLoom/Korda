package io.github.izuloom.korda.release.internal.run;

import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;

/**
 * Injectable monotonic and UTC wall-clock abstraction enabling exact deterministic virtual-time
 * testing alongside real system monotonic timing in production.
 */
public interface ClockSource {

    /**
     * Returns the current monotonic timestamp in nanoseconds.
     *
     * @return monotonic time in nanoseconds
     */
    long monotonicNanos();

    /**
     * Returns the current UTC wall-clock instant.
     *
     * @return current UTC instant
     */
    Instant utcNow();

    /**
     * Suspends the calling thread on {@code condition} (holding its associated lock) until either
     * {@code targetMonotonicNanos} is reached or the condition is signalled.
     *
     * @param condition condition associated with the caller's held lock
     * @param targetMonotonicNanos target monotonic wakeup timestamp in nanoseconds
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    void awaitUntil(Condition condition, long targetMonotonicNanos) throws InterruptedException;

    /**
     * Returns the production system clock backed by {@link System#nanoTime()} and
     * {@link Instant#now()}.
     *
     * @return system clock source
     */
    static ClockSource system() {
        return SystemClockSource.INSTANCE;
    }

    /** Production {@link ClockSource} using JVM monotonic and wall clocks. */
    final class SystemClockSource implements ClockSource {

        /** Singleton system clock instance. */
        static final SystemClockSource INSTANCE = new SystemClockSource();

        /** Creates the singleton system clock. */
        private SystemClockSource() {}

        /** {@inheritDoc} */
        @Override
        public long monotonicNanos() {
            return System.nanoTime();
        }

        /** {@inheritDoc} */
        @Override
        public Instant utcNow() {
            return Instant.now();
        }

        /** {@inheritDoc} */
        @Override
        public void awaitUntil(Condition condition, long targetMonotonicNanos) throws InterruptedException {
            long remaining = targetMonotonicNanos - System.nanoTime();
            if (remaining > 0L) {
                condition.awaitNanos(Math.min(remaining, TimeUnit.SECONDS.toNanos(1)));
            }
        }
    }
}
