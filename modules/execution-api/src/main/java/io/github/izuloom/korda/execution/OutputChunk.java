package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.util.Arrays;
import java.util.Objects;

/**
 * Raw output byte range returned from an authorized {@link OutputReader} call, copied defensively on
 * both construction and access.
 *
 * <p>An empty chunk with {@code eof == false} represents a live tail at the current retained end.
 *
 * @param channel source output channel ({@link Channel#STDOUT} or {@link Channel#STDERR})
 * @param offset nonnegative raw byte start offset
 * @param bytes raw byte slice of 0 to 65,536 bytes
 * @param eof {@code true} if the exact natural stream end has been reached
 * @param truncated {@code true} if bytes beyond the retained prefix were omitted or drain was incomplete
 */
public record OutputChunk(Channel channel, long offset, byte[] bytes, boolean eof, boolean truncated) {
    /**
     * Validates channel, nonnegative offset, byte length cap ({@code 0..65536}), and defensively
     * copies {@code bytes}.
     *
     * @throws NullPointerException if {@code channel} or {@code bytes} is null
     * @throws IllegalArgumentException if {@code offset < 0} or {@code bytes.length > 65536}
     */
    public OutputChunk {
        Objects.requireNonNull(channel, "channel");
        if (offset < 0L) {
            throw new IllegalArgumentException("offset must be nonnegative");
        }
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length > Validation.MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("bytes length must be 0..65536");
        }
        bytes = bytes.clone();
    }

    /**
     * Returns a defensive copy of the raw output bytes.
     *
     * @return fresh byte array containing the output slice
     */
    @Override
    public byte[] bytes() {
        return bytes.clone();
    }

    /**
     * Compares channel, offset, flags, and raw byte contents for value equality.
     *
     * @param other object to compare against
     * @return {@code true} if {@code other} is an {@code OutputChunk} with identical fields and bytes
     */
    @Override
    public final boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof OutputChunk that)) {
            return false;
        }
        return this.channel == that.channel
                && this.offset == that.offset
                && this.eof == that.eof
                && this.truncated == that.truncated
                && Arrays.equals(this.bytes, that.bytes);
    }

    /**
     * Computes a content-based hash code over channel, offset, flags, and raw bytes.
     *
     * @return content-based hash code
     */
    @Override
    public final int hashCode() {
        int result = Objects.hash(channel, offset, eof, truncated);
        return 31 * result + Arrays.hashCode(bytes);
    }

    /**
     * Renders this output chunk in redacted form without exposing raw bytes.
     *
     * @return {@code "OutputChunk[redacted]"}
     */
    @Override
    public final String toString() {
        return "OutputChunk[redacted]";
    }
}
