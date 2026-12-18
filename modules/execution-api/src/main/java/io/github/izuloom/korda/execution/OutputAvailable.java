package io.github.izuloom.korda.execution;

import java.util.Objects;

/**
 * Event detail announcing a persisted, readable half-open byte range {@code [from, through)} on a
 * single output channel without carrying raw output bytes.
 *
 * @param channel output channel that received retained bytes
 * @param from nonnegative inclusive start offset
 * @param through exclusive end offset strictly greater than {@code from}
 */
public record OutputAvailable(Channel channel, long from, long through) implements Detail {
    /**
     * Validates non-null channel and {@code 0 <= from < through}.
     *
     * @throws NullPointerException if {@code channel} is null
     * @throws IllegalArgumentException if {@code from < 0} or {@code through <= from}
     */
    public OutputAvailable {
        Objects.requireNonNull(channel, "channel");
        if (from < 0L || through <= from) {
            throw new IllegalArgumentException("require 0 <= from < through");
        }
    }

    /**
     * Renders this output availability detail in redacted form.
     *
     * @return {@code "OutputAvailable[redacted]"}
     */
    @Override
    public final String toString() {
        return "OutputAvailable[redacted]";
    }
}
