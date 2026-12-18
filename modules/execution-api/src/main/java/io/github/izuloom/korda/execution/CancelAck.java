package io.github.izuloom.korda.execution;

import java.util.Objects;

/**
 * Durable response to a cancellation request carrying proven cancellation status and the current
 * positive journal revision.
 *
 * @param status proven cancellation disposition
 * @param revision strictly positive journal revision at which {@code status} was observed
 */
public record CancelAck(Cancellation status, long revision) {
    /**
     * Validates non-null status and positive journal revision.
     *
     * @throws NullPointerException if {@code status} is null
     * @throws IllegalArgumentException if {@code revision <= 0}
     */
    public CancelAck {
        Objects.requireNonNull(status, "status");
        if (revision <= 0L) {
            throw new IllegalArgumentException("revision must be positive");
        }
    }

    /**
     * Renders this cancellation acknowledgement in redacted form.
     *
     * @return {@code "CancelAck[redacted]"}
     */
    @Override
    public final String toString() {
        return "CancelAck[redacted]";
    }
}
