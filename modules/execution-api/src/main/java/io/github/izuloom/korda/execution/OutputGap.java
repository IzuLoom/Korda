package io.github.izuloom.korda.execution;

import java.util.Objects;

/**
 * Event detail announcing one nonempty half-open omitted byte range {@code [from, through)} on a
 * single output channel prior to terminal receipt publication.
 *
 * @param channel output channel where bytes were omitted
 * @param from nonnegative inclusive start offset of omitted bytes
 * @param through exclusive end offset strictly greater than {@code from}
 */
public record OutputGap(Channel channel, long from, long through) implements Detail {
    /**
     * Validates non-null channel and {@code 0 <= from < through}.
     *
     * @throws NullPointerException if {@code channel} is null
     * @throws IllegalArgumentException if {@code from < 0} or {@code through <= from}
     */
    public OutputGap {
        Objects.requireNonNull(channel, "channel");
        if (from < 0L || through <= from) {
            throw new IllegalArgumentException("require 0 <= from < through");
        }
    }

    /**
     * Renders this output gap detail in redacted form.
     *
     * @return {@code "OutputGap[redacted]"}
     */
    @Override
    public final String toString() {
        return "OutputGap[redacted]";
    }
}
