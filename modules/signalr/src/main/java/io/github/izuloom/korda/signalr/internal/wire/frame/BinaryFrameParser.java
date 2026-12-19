package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.nio.ByteBuffer;

/**
 * Incremental bounded parser for SignalR unsigned base-128 length-prefixed binary frames.
 */
public final class BinaryFrameParser {

    private final long maxFramedBytes;

    /**
     * Creates a binary frame parser enforcing the given maximum framed length including the varint prefix.
     *
     * @param maxFramedBytes maximum permitted framed length in bytes, at least 1
     * @throws IllegalArgumentException if {@code maxFramedBytes} is less than 1
     */
    public BinaryFrameParser(int maxFramedBytes) {
        this((long) maxFramedBytes);
    }

    /**
     * Creates a binary frame parser with an explicit 64-bit framed byte ceiling for framing-only boundary tests.
     *
     * @param maxFramedBytes maximum permitted framed length in bytes, at least 1
     * @throws IllegalArgumentException if {@code maxFramedBytes} is less than 1
     */
    BinaryFrameParser(long maxFramedBytes) {
        if (maxFramedBytes < 1L) {
            throw new IllegalArgumentException("maxFramedBytes must be at least 1");
        }
        this.maxFramedBytes = maxFramedBytes;
    }

    /**
     * Returns the configured maximum framed length in bytes including the varint length prefix.
     *
     * @return maximum framed length in bytes
     */
    public long maxFramedBytes() {
        return maxFramedBytes;
    }

    /**
     * Feeds newly arrived bytes into the parser, advancing {@code input}'s position only by consumed bytes.
     *
     * @param input caller-owned readable buffer
     * @return completed frame, {@link FrameParseResult.NeedMore#INSTANCE}, or a framing/varint failure
     */
    public FrameParseResult feed(ByteBuffer input) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns whether this parser currently holds an incomplete varint prefix or partial frame body.
     *
     * @return {@code true} if partial prefix or payload bytes are buffered
     */
    public boolean hasPartialData() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Discards any partial prefix or payload bytes while keeping the parser usable for subsequent frames.
     */
    public void discardPartial() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Releases all internal buffer storage held by this parser.
     */
    public void release() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns the current private buffer capacity in bytes for resource-cleanup verification.
     *
     * @return allocated private buffer length in bytes, or {@code 0} when released
     */
    int retainedBufferCapacity() {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
