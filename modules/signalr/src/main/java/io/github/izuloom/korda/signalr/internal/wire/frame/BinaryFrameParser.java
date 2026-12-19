package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * Incremental bounded parser for SignalR unsigned base-128 length-prefixed binary frames.
 */
public final class BinaryFrameParser {

    private static final int INITIAL_BUFFER_CAPACITY = 256;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private final long maxFramedBytes;
    private int prefixBytesRead;
    private long declaredBodyLength;
    private boolean readingBody;
    private int bodyBytesRead;
    private byte[] buffer;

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
        Objects.requireNonNull(input, "input");

        while (!readingBody && input.hasRemaining()) {
            int b = input.get() & 0xFF;
            int idx = prefixBytesRead;

            if (idx > 0 && b == 0) {
                release();
                return new FrameParseResult.Failure(
                        WireErrorCode.INVALID_VARINT, "Redundant terminal zero group in binary length prefix");
            }
            if (idx == 4) {
                if ((b & 0x80) != 0) {
                    release();
                    return new FrameParseResult.Failure(
                            WireErrorCode.INVALID_VARINT, "Binary length prefix exceeds five bytes");
                }
                if ((b & 0x7F) > 7) {
                    release();
                    return new FrameParseResult.Failure(
                            WireErrorCode.INVALID_VARINT, "Binary length prefix overflows 31-bit limit");
                }
            }

            declaredBodyLength |= ((long) (b & 0x7F)) << (7 * idx);
            prefixBytesRead++;

            if ((b & 0x80) == 0) {
                long totalFramed = (long) prefixBytesRead + declaredBodyLength;
                if (totalFramed > maxFramedBytes) {
                    release();
                    return new FrameParseResult.Failure(
                            WireErrorCode.FRAME_TOO_LARGE,
                            "Binary frame length " + totalFramed + " exceeds limit of " + maxFramedBytes + " bytes");
                }
                if (declaredBodyLength == 0L) {
                    int framedLen = prefixBytesRead;
                    resetFrameState();
                    return new FrameParseResult.Frame(EMPTY_BYTES, framedLen);
                }
                readingBody = true;
                bodyBytesRead = 0;
            }
        }

        if (!readingBody) {
            return FrameParseResult.NeedMore.INSTANCE;
        }

        int bodyTarget = (int) declaredBodyLength;
        int remainingNeeded = bodyTarget - bodyBytesRead;
        int available = input.remaining();
        if (available == 0) {
            return FrameParseResult.NeedMore.INSTANCE;
        }

        if (bodyBytesRead == 0 && available >= bodyTarget) {
            byte[] body = new byte[bodyTarget];
            input.get(body);
            int framedLen = prefixBytesRead + bodyTarget;
            resetFrameState();
            return new FrameParseResult.Frame(body, framedLen);
        }

        int toCopy = Math.min(remainingNeeded, available);
        ensureCapacity(bodyBytesRead + toCopy, bodyTarget);
        input.get(buffer, bodyBytesRead, toCopy);
        bodyBytesRead += toCopy;

        if (bodyBytesRead == bodyTarget) {
            byte[] body = Arrays.copyOf(buffer, bodyTarget);
            int framedLen = prefixBytesRead + bodyTarget;
            resetFrameState();
            return new FrameParseResult.Frame(body, framedLen);
        }

        return FrameParseResult.NeedMore.INSTANCE;
    }

    /**
     * Returns whether this parser currently holds an incomplete varint prefix or partial frame body.
     *
     * @return {@code true} if partial prefix or payload bytes are buffered
     */
    public boolean hasPartialData() {
        return prefixBytesRead > 0 || readingBody;
    }

    /**
     * Discards any partial prefix or payload bytes while keeping the parser usable for subsequent frames.
     */
    public void discardPartial() {
        resetFrameState();
    }

    /**
     * Releases all internal buffer storage held by this parser.
     */
    public void release() {
        resetFrameState();
        buffer = null;
    }

    /**
     * Returns the current private buffer capacity in bytes for resource-cleanup verification.
     *
     * @return allocated private buffer length in bytes, or {@code 0} when released
     */
    int retainedBufferCapacity() {
        return buffer == null ? 0 : buffer.length;
    }

    /**
     * Resets per-frame parsing counters without discarding reusable buffer capacity.
     */
    private void resetFrameState() {
        prefixBytesRead = 0;
        declaredBodyLength = 0L;
        readingBody = false;
        bodyBytesRead = 0;
    }

    /**
     * Grows the private accumulation buffer geometrically to hold at least {@code required} bytes, capped at the
     * validated frame body size {@code bodyTarget} and never preallocated from untrusted counts.
     *
     * @param required minimum capacity needed for bytes already received
     * @param bodyTarget validated target body length for the active frame
     */
    private void ensureCapacity(int required, int bodyTarget) {
        if (buffer != null && buffer.length >= required) {
            return;
        }
        int cap = (buffer == null) ? Math.min(bodyTarget, INITIAL_BUFFER_CAPACITY) : buffer.length;
        while (cap < required) {
            long doubled = (long) cap * 2L;
            cap = (doubled >= bodyTarget) ? bodyTarget : (int) doubled;
        }
        buffer = (buffer == null) ? new byte[cap] : Arrays.copyOf(buffer, cap);
    }
}
