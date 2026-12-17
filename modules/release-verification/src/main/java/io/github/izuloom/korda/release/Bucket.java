package io.github.izuloom.korda.release;

/**
 * One contiguous one-second pacing accounting bucket for a rate-limited scenario run.
 *
 * <p>All fields are nonnegative. {@code late} never exceeds {@code started}. Completion spillover
 * from prior seconds may increase {@code completed} above {@code started}. Instances are immutable
 * and thread-safe, with standard component-based {@code equals}, {@code hashCode}, and
 * {@code toString}.
 *
 * @param second zero-based elapsed second index
 * @param due number of pacing slots due in this second
 * @param started number of operations actually started in this second
 * @param completed number of credited successful completions in this second
 * @param late number of starts occurring strictly after their scheduled slot boundary
 * @param maxJitterNanos maximum absolute start scheduling jitter in nanoseconds
 */
public record Bucket(
        int second, long due, long started, long completed, long late, long maxJitterNanos) {

    /**
     * Validates nonnegativity of all counters and enforces {@code late <= started}.
     *
     * @param second zero-based elapsed second index
     * @param due number of slots due
     * @param started number of actual starts
     * @param completed number of credited completions
     * @param late number of late starts
     * @param maxJitterNanos maximum scheduling jitter in nanoseconds
     * @throws IllegalArgumentException if any field is negative or {@code late > started}
     */
    public Bucket {
        if (second < 0 || due < 0L || started < 0L || completed < 0L || late < 0L || maxJitterNanos < 0L) {
            throw new IllegalArgumentException("Bucket fields must all be nonnegative");
        }
        if (late > started) {
            throw new IllegalArgumentException("late (" + late + ") cannot exceed started (" + started + ")");
        }
    }
}
