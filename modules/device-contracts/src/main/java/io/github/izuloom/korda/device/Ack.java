package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

/**
 * Durable contiguous prefix acknowledgment for a receipt stream.
 *
 * <p>A {@code through} value of {@code 0} indicates no committed items on the stream.
 *
 * @param streamId receipt stream identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param through nonnegative contiguous committed sequence number
 */
public record Ack(String streamId, long through) {
    /**
     * Validates stream identifier and nonnegative contiguous watermark.
     *
     * @throws NullPointerException if {@code streamId} is null
     * @throws IllegalArgumentException if {@code streamId} is invalid or {@code through < 0}
     */
    public Ack {
        FieldLimits.requirePlainId(streamId, "streamId");
        FieldLimits.requireNonNegativeLong(through, "through");
    }

    /**
     * Returns a sanitized type-name representation omitting stream metadata.
     *
     * @return {@code "Ack"}
     */
    @Override
    public final String toString() {
        return "Ack";
    }
}
