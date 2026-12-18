package io.github.izuloom.korda.execution;

/**
 * Acknowledgement returned after a sequenced standard input chunk has been flushed into the
 * process pipe.
 *
 * <p>Acknowledgement proves pipe acceptance only and never guarantees child consumption.
 *
 * @param seq strictly positive acknowledged write sequence number
 * @param acceptedThrough strictly positive cumulative byte offset accepted into stdin
 */
public record WriteAck(long seq, long acceptedThrough) {
    /**
     * Validates that both {@code seq} and {@code acceptedThrough} are strictly positive.
     *
     * @throws IllegalArgumentException if {@code seq <= 0} or {@code acceptedThrough <= 0}
     */
    public WriteAck {
        if (seq <= 0L) {
            throw new IllegalArgumentException("seq must be positive");
        }
        if (acceptedThrough <= 0L) {
            throw new IllegalArgumentException("acceptedThrough must be positive");
        }
    }

    /**
     * Renders this write acknowledgement in redacted form.
     *
     * @return {@code "WriteAck[redacted]"}
     */
    @Override
    public final String toString() {
        return "WriteAck[redacted]";
    }
}
