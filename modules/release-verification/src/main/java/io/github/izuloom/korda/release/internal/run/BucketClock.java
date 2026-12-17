package io.github.izuloom.korda.release.internal.run;

import io.github.izuloom.korda.release.Bucket;
import io.github.izuloom.korda.release.Finding;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * Exact integer-nanosecond pacing calculator and contiguous per-second half-open bucket tracker
 * ({@code [s * 1e9, (s + 1) * 1e9)}) implementing REL-1.2 pacing, jitter, spillover, and tolerance
 * verification rules.
 */
public final class BucketClock {

    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private final int ratePerSecond;
    private final List<MutableBucket> buckets = new ArrayList<>();

    /**
     * Creates a bucket tracker for a paced run at {@code ratePerSecond} operations per second.
     *
     * @param ratePerSecond positive pacing rate ({@code 1..1_000_000})
     */
    public BucketClock(int ratePerSecond) {
        if (ratePerSecond <= 0) {
            throw new IllegalArgumentException("ratePerSecond must be positive: " + ratePerSecond);
        }
        this.ratePerSecond = ratePerSecond;
    }

    /**
     * Computes the exact intended monotonic offset in nanoseconds for pacing slot {@code slotIndex}
     * using {@code divmod(slotIndex, ratePerSecond)} without repeated truncated additions.
     *
     * @param slotIndex zero-based pacing slot index
     * @param ratePerSecond positive pacing rate
     * @return intended slot start offset in nanoseconds relative to {@code t0}
     */
    public static long slotStartNanos(long slotIndex, int ratePerSecond) {
        if (slotIndex < 0L || ratePerSecond <= 0) {
            throw new IllegalArgumentException("Invalid slotIndex or ratePerSecond");
        }
        long q = slotIndex / ratePerSecond;
        long r = slotIndex % ratePerSecond;
        long secPart = Math.multiplyExact(q, NANOS_PER_SECOND);
        long subPart = Math.multiplyExact(r, NANOS_PER_SECOND) / ratePerSecond;
        return Math.addExact(secPart, subPart);
    }

    /**
     * Returns the zero-based one-second bucket index containing {@code elapsedNanos} using
     * half-open intervals {@code [s * 1e9, (s + 1) * 1e9)}.
     *
     * @param elapsedNanos nonnegative elapsed nanoseconds from {@code t0}
     * @return zero-based bucket second index
     */
    public static int bucketSecond(long elapsedNanos) {
        if (elapsedNanos < 0L) {
            return 0;
        }
        long sec = elapsedNanos / NANOS_PER_SECOND;
        if (sec > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Elapsed seconds overflow int range: " + sec);
        }
        return (int) sec;
    }

    /**
     * Returns the first slot index {@code k} whose window {@code [T(k), T(k+1))} contains or lies
     * after {@code elapsedNanos}, using arithmetic advancement with zero per-slot loops across
     * empty whole seconds.
     *
     * @param currentSlot current unconsumed slot index
     * @param elapsedNanos current elapsed nanoseconds from {@code t0}
     * @return first non-expired slot index {@code >= currentSlot}
     */
    public long firstNonExpiredSlot(long currentSlot, long elapsedNanos) {
        if (elapsedNanos < 0L) {
            return currentSlot;
        }
        long nextStart = slotStartNanos(currentSlot + 1L, ratePerSecond);
        if (elapsedNanos < nextStart) {
            return currentSlot;
        }
        // Compute floor(elapsedNanos * rate / 1e9) via exact quotient/remainder without overflow.
        long wholeSecs = elapsedNanos / NANOS_PER_SECOND;
        long remNanos = elapsedNanos % NANOS_PER_SECOND;
        long approx = Math.addExact(
                Math.multiplyExact(wholeSecs, (long) ratePerSecond),
                Math.multiplyExact(remNanos, (long) ratePerSecond) / NANOS_PER_SECOND);
        long candidate = Math.max(currentSlot + 1L, approx);
        while (candidate > currentSlot && slotStartNanos(candidate, ratePerSecond) > elapsedNanos) {
            candidate--;
        }
        while (slotStartNanos(candidate + 1L, ratePerSecond) <= elapsedNanos) {
            candidate++;
        }
        return candidate;
    }

    /**
     * Records skipped due slots {@code [fromSlot, toSlotExclusive)} into their respective due
     * second buckets in O(spanned seconds) time using exact arithmetic per bucket.
     *
     * @param fromSlot first skipped slot index (inclusive)
     * @param toSlotExclusive first unskipped slot index (exclusive)
     * @return number of skipped slots recorded
     */
    public long recordSkippedRange(long fromSlot, long toSlotExclusive) {
        if (toSlotExclusive <= fromSlot) {
            return 0L;
        }
        long firstSec = fromSlot / ratePerSecond;
        long lastSec = (toSlotExclusive - 1L) / ratePerSecond;
        ensureBucket((int) lastSec);
        for (long s = firstSec; s <= lastSec; s++) {
            long secStartSlot = s * ratePerSecond;
            long secEndSlot = (s + 1L) * ratePerSecond;
            long lo = Math.max(fromSlot, secStartSlot);
            long hi = Math.min(toSlotExclusive, secEndSlot);
            buckets.get((int) s).due += (hi - lo);
        }
        return toSlotExclusive - fromSlot;
    }

    /**
     * Records an actual operation start assigned to pacing slot {@code slotIndex} at
     * {@code actualElapsedNanos}.
     *
     * @param slotIndex zero-based pacing slot index
     * @param actualElapsedNanos actual start offset in nanoseconds relative to {@code t0}
     */
    public void recordStart(long slotIndex, long actualElapsedNanos) {
        long intended = slotStartNanos(slotIndex, ratePerSecond);
        int dueSec = (int) (slotIndex / ratePerSecond);
        int startSec = bucketSecond(Math.max(0L, actualElapsedNanos));
        ensureBucket(Math.max(dueSec, startSec));
        buckets.get(dueSec).due++;
        MutableBucket sb = buckets.get(startSec);
        sb.started++;
        long jitter = Math.abs(actualElapsedNanos - intended);
        if (actualElapsedNanos > intended) {
            sb.late++;
        }
        if (jitter > sb.maxJitterNanos) {
            sb.maxJitterNanos = jitter;
        }
    }

    /**
     * Records a successful operation completion at {@code completionElapsedNanos} into its actual
     * half-open second bucket.
     *
     * @param completionElapsedNanos completion offset in nanoseconds relative to {@code t0}
     */
    public void recordCreditedCompletion(long completionElapsedNanos) {
        int sec = bucketSecond(Math.max(0L, completionElapsedNanos));
        ensureBucket(sec);
        buckets.get(sec).completed++;
    }

    /**
     * Ensures contiguous buckets exist through {@code secondIndex} inclusive.
     *
     * @param secondIndex zero-based bucket index to ensure
     */
    public void ensureBucket(int secondIndex) {
        if (secondIndex < 0) {
            return;
        }
        while (buckets.size() <= secondIndex) {
            buckets.add(new MutableBucket(buckets.size()));
        }
    }

    /**
     * Evaluates every bucket with {@code due > 0} against {@code tolerancePpm} using
     * {@code ceil(due * (1_000_000 - tolerancePpm) / 1_000_000)} and appends {@code RATE_SHORTFALL}
     * findings for any failing bucket.
     *
     * @param tolerancePpm allowed shortfall in parts per million ({@code 0..100_000})
     * @param outFindings target list receiving discrepancy findings (bounded externally if needed)
     * @return true if every due bucket satisfied the tolerance threshold
     */
    public boolean checkTolerances(int tolerancePpm, List<Finding> outFindings) {
        boolean allPass = true;
        long keepPpm = 1_000_000L - tolerancePpm;
        for (MutableBucket b : buckets) {
            if (b.due <= 0L) {
                continue;
            }
            long required = (Math.multiplyExact(b.due, keepPpm) + 999_999L) / 1_000_000L;
            if (b.completed < required) {
                allPass = false;
                outFindings.add(new Finding(
                        "RATE_SHORTFALL",
                        "second=" + b.second + ":completed>=" + required + "(due=" + b.due + ")",
                        "second=" + b.second + ":completed=" + b.completed,
                        OptionalLong.empty()));
            }
        }
        return allPass;
    }

    /**
     * Seals the tracked buckets into an immutable list of {@link Bucket} records.
     *
     * @return immutable contiguous bucket list
     */
    public List<Bucket> seal() {
        List<Bucket> out = new ArrayList<>(buckets.size());
        for (MutableBucket b : buckets) {
            out.add(new Bucket(b.second, b.due, b.started, b.completed, b.late, b.maxJitterNanos));
        }
        return List.copyOf(out);
    }

    /** Mutable per-second accumulator sealed at context close. */
    private static final class MutableBucket {
        final int second;
        long due;
        long started;
        long completed;
        long late;
        long maxJitterNanos;

        /**
         * Creates an empty bucket accumulator for {@code second}.
         *
         * @param second zero-based elapsed second
         */
        MutableBucket(int second) {
            this.second = second;
        }
    }
}
