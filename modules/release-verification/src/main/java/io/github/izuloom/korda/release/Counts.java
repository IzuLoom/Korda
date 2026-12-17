package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.util.List;

/**
 * Sealed execution outcome counters and optional contiguous per-second pacing buckets.
 *
 * <p>All counters are nonnegative and satisfy checked REL-1.2 identities:
 * {@code scheduled == started + skipped} and {@code started == succeeded + failed + cancelled}. For
 * rate-limited runs, {@code buckets} forms a contiguous timeline starting at second {@code 0} with
 * {@code sum(due) == scheduled}, {@code sum(started) == started}, and
 * {@code sum(completed) <= succeeded}. Unpaced runs supply an empty bucket list. Replay, warmup,
 * and retry observations never replace primary successes. {@code activeNanos} excludes setup and
 * warmup. Instances are immutable and thread-safe, with standard component-based {@code equals},
 * {@code hashCode}, and {@code toString}.
 *
 * @param scheduled total logical or paced slots accounted ({@code started + skipped})
 * @param started total operations started ({@code succeeded + failed + cancelled})
 * @param succeeded total operations completed successfully
 * @param failed total operations failed or timed out
 * @param cancelled total started operations cancelled before completion
 * @param skipped total due slots skipped without execution
 * @param retried auxiliary retry counter (never replaces primary successes)
 * @param warmup auxiliary warmup counter (never replaces primary successes)
 * @param activeNanos elapsed active execution time in nanoseconds excluding setup and warmup
 * @param buckets contiguous per-second buckets for paced runs, or empty for unpaced runs
 */
public record Counts(
        long scheduled,
        long started,
        long succeeded,
        long failed,
        long cancelled,
        long skipped,
        long retried,
        long warmup,
        long activeNanos,
        List<Bucket> buckets) {

    /**
     * Validates nonnegativity, checked REL-1.2 counter reconciliation, contiguous bucket timeline,
     * and copies {@code buckets} into an unmodifiable list.
     *
     * @param scheduled total scheduled slots
     * @param started total started operations
     * @param succeeded total succeeded operations
     * @param failed total failed operations
     * @param cancelled total cancelled operations
     * @param skipped total skipped slots
     * @param retried total retried operations
     * @param warmup total warmup operations
     * @param activeNanos active duration in nanoseconds
     * @param buckets per-second buckets (empty for unpaced runs)
     * @throws NullPointerException if {@code buckets} or any element is null
     * @throws IllegalArgumentException if any counter is negative, checked sums fail to reconcile,
     *     or bucket invariants are violated
     */
    public Counts {
        if (scheduled < 0L
                || started < 0L
                || succeeded < 0L
                || failed < 0L
                || cancelled < 0L
                || skipped < 0L
                || retried < 0L
                || warmup < 0L
                || activeNanos < 0L) {
            throw new IllegalArgumentException("Counts fields must all be nonnegative");
        }
        buckets = Validation.copyList(buckets, "buckets");
        try {
            if (Math.addExact(started, skipped) != scheduled) {
                throw new IllegalArgumentException(
                        "scheduled (" + scheduled + ") must equal started + skipped");
            }
            if (Math.addExact(Math.addExact(succeeded, failed), cancelled) != started) {
                throw new IllegalArgumentException(
                        "started (" + started + ") must equal succeeded + failed + cancelled");
            }
            if (!buckets.isEmpty()) {
                long sumDue = 0L;
                long sumStarted = 0L;
                long sumCompleted = 0L;
                for (int i = 0; i < buckets.size(); i++) {
                    Bucket b = buckets.get(i);
                    if (b.second() != i) {
                        throw new IllegalArgumentException(
                                "buckets must be contiguous starting at 0; expected " + i + " got " + b.second());
                    }
                    sumDue = Math.addExact(sumDue, b.due());
                    sumStarted = Math.addExact(sumStarted, b.started());
                    sumCompleted = Math.addExact(sumCompleted, b.completed());
                }
                if (sumDue != scheduled) {
                    throw new IllegalArgumentException(
                            "bucket due sum (" + sumDue + ") must equal scheduled (" + scheduled + ")");
                }
                if (sumStarted != started) {
                    throw new IllegalArgumentException(
                            "bucket started sum (" + sumStarted + ") must equal started (" + started + ")");
                }
                if (sumCompleted > succeeded) {
                    throw new IllegalArgumentException(
                            "bucket completed sum (" + sumCompleted + ") cannot exceed succeeded (" + succeeded + ")");
                }
            }
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("Counter sum overflow in Counts", ex);
        }
    }
}
