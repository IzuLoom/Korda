package io.github.izuloom.korda.execution;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Consistent authorized event page starting strictly after {@code resolved}, carrying contiguous
 * events, the next cursor, and mutually exclusive {@code more} and {@code complete} flags.
 *
 * @param resolved nonnegative resolved sequence of the later validated input cursor
 * @param events immutable list of contiguous events starting at {@code resolved + 1}
 * @param next cursor of the last returned event, or the resolved position cursor on an empty page
 * @param more {@code true} if additional retained events exist beyond this page in the same read
 * @param complete {@code true} if the terminal {@link Recorded} sequence has been reached
 */
public record EventPage(
        long resolved,
        List<ExecutionEvent> events,
        Cursor next,
        boolean more,
        boolean complete) {
    /**
     * Validates nonnegative {@code resolved}, contiguous event sequences starting at
     * {@code resolved + 1}, non-null {@code next}, and flag consistency, defensively copying
     * {@code events}.
     *
     * @throws NullPointerException if {@code events}, {@code next}, or any event is null
     * @throws IllegalArgumentException if sequence continuity or {@code more}/{@code complete} invariants fail
     */
    public EventPage {
        if (resolved < 0L) {
            throw new IllegalArgumentException("resolved must be nonnegative");
        }
        Objects.requireNonNull(events, "events");
        Objects.requireNonNull(next, "next");
        if (more && complete) {
            throw new IllegalArgumentException("more and complete cannot both be true");
        }
        List<ExecutionEvent> copy = new ArrayList<>(events.size());
        long expectedSeq = resolved;
        for (ExecutionEvent event : events) {
            Objects.requireNonNull(event, "event");
            expectedSeq = Math.addExact(expectedSeq, 1L);
            if (event.seq() != expectedSeq) {
                throw new IllegalArgumentException("events must be contiguous starting at resolved + 1");
            }
            copy.add(event);
        }
        if (copy.isEmpty() && more) {
            throw new IllegalArgumentException("empty page cannot have more=true");
        }
        events = List.copyOf(copy);
    }

    /**
     * Renders this event page in redacted form.
     *
     * @return {@code "EventPage[redacted]"}
     */
    @Override
    public final String toString() {
        return "EventPage[redacted]";
    }
}
