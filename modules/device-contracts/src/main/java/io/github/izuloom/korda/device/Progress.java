package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Arrays;
import java.util.Objects;

/**
 * Coalescible progress notice describing one positive stream sequence position and copied UTF-8
 * JSON object payload up to 32768 bytes.
 *
 * <p>Byte arrays are defensively copied on entry and access and compared by content.
 *
 * @param streamId progress stream identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param seq positive 1-based sequence number
 * @param payload bounded non-empty UTF-8 JSON object bytes (up to 32768 bytes)
 */
public record Progress(String streamId, long seq, byte[] payload) {
    /**
     * Validates stream ID, positive sequence number and copied bounded UTF-8 JSON object payload.
     *
     * @throws NullPointerException if {@code streamId} or {@code payload} is null
     * @throws IllegalArgumentException if {@code streamId} is invalid, {@code seq <= 0}, or
     *     {@code payload} is empty, oversized or not a valid UTF-8 JSON object
     */
    public Progress {
        FieldLimits.requirePlainId(streamId, "streamId");
        FieldLimits.requirePositiveLong(seq, "seq");
        payload = FieldLimits.copyAndValidateJsonPayload(payload, "payload");
    }

    /**
     * Returns a sanitized type-name representation omitting stream and payload data.
     *
     * @return {@code "Progress"}
     */
    @Override
    public final String toString() {
        return "Progress";
    }

    /**
     * Computes a hash code from stream ID, sequence number and payload byte content.
     *
     * @return hash code consistent with {@link #equals(Object)}
     */
    @Override
    public final int hashCode() {
        int result = Objects.hash(streamId, seq);
        result = 31 * result + Arrays.hashCode(payload);
        return result;
    }

    /**
     * Compares stream ID, sequence number and payload byte content.
     *
     * @param other candidate object for equality comparison
     * @return {@code true} if {@code other} is a {@code Progress} with identical fields and bytes
     */
    @Override
    public final boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Progress that)) {
            return false;
        }
        return seq == that.seq
                && streamId.equals(that.streamId)
                && Arrays.equals(payload, that.payload);
    }

    /**
     * Returns the progress stream identifier.
     *
     * @return validated stream identifier
     */
    @Override
    public String streamId() {
        return streamId;
    }

    /**
     * Returns the positive 1-based sequence number.
     *
     * @return positive sequence number
     */
    @Override
    public long seq() {
        return seq;
    }

    /**
     * Returns a freshly copied byte array of the validated UTF-8 JSON progress payload.
     *
     * @return defensive copy of progress payload bytes
     */
    @Override
    public byte[] payload() {
        return payload.clone();
    }
}
