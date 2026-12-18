package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.util.Arrays;
import java.util.Objects;

/**
 * Sequenced standard input payload chunk copied defensively on both construction and access.
 *
 * <p>Equality and hash code compare raw byte contents. Input bytes are never written to event
 * history or diagnostic logs.
 *
 * @param seq strictly positive contiguous write sequence starting at 1
 * @param bytes raw input payload of 1 to 65,536 bytes
 */
public record InputChunk(long seq, byte[] bytes) {
    /**
     * Validates positive sequence and byte length bounds ({@code 1..65536}) and defensively copies
     * {@code bytes}.
     *
     * @throws NullPointerException if {@code bytes} is null
     * @throws IllegalArgumentException if {@code seq <= 0} or {@code bytes.length} is outside {@code 1..65536}
     */
    public InputChunk {
        if (seq <= 0L) {
            throw new IllegalArgumentException("seq must be positive");
        }
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length < 1 || bytes.length > Validation.MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("bytes length must be 1..65536");
        }
        bytes = bytes.clone();
    }

    /**
     * Returns a defensive copy of the raw input bytes.
     *
     * @return fresh byte array containing the chunk payload
     */
    @Override
    public byte[] bytes() {
        return bytes.clone();
    }

    /**
     * Compares sequence number and raw byte contents for value equality.
     *
     * @param other object to compare against
     * @return {@code true} if {@code other} is an {@code InputChunk} with identical sequence and bytes
     */
    @Override
    public final boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof InputChunk that)) {
            return false;
        }
        return this.seq == that.seq && Arrays.equals(this.bytes, that.bytes);
    }

    /**
     * Computes a content-based hash code combining sequence number and raw payload bytes.
     *
     * @return content-based hash code
     */
    @Override
    public final int hashCode() {
        return 31 * Long.hashCode(seq) + Arrays.hashCode(bytes);
    }

    /**
     * Renders this input chunk in redacted form without exposing payload bytes.
     *
     * @return {@code "InputChunk[redacted]"}
     */
    @Override
    public final String toString() {
        return "InputChunk[redacted]";
    }
}
