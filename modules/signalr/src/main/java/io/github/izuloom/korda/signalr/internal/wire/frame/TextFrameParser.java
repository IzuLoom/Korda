package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * Incremental bounded scanner for SignalR text frames delimited by ASCII record separator {@code 0x1E}.
 */
public final class TextFrameParser {

    /** ASCII record separator byte terminating every SignalR text frame. */
    public static final byte RECORD_SEPARATOR = 0x1E;

    private static final int INITIAL_BUFFER_CAPACITY = 256;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private final int maxFramedBytes;
    private byte[] buffer;
    private int size;

    /**
     * Creates a text frame parser enforcing the given maximum framed byte count including {@code 0x1E}.
     *
     * @param maxFramedBytes maximum permitted framed record length in bytes, at least 1
     * @throws IllegalArgumentException if {@code maxFramedBytes} is less than 1
     */
    public TextFrameParser(int maxFramedBytes) {
        if (maxFramedBytes < 1) {
            throw new IllegalArgumentException("maxFramedBytes must be at least 1");
        }
        this.maxFramedBytes = maxFramedBytes;
    }

    /**
     * Returns the configured maximum framed length in bytes including the trailing record separator.
     *
     * @return maximum framed length in bytes
     */
    public int maxFramedBytes() {
        return maxFramedBytes;
    }

    /**
     * Feeds newly arrived bytes into the parser, advancing {@code input}'s position only by consumed bytes.
     *
     * @param input caller-owned readable buffer
     * @return completed frame, {@link FrameParseResult.NeedMore#INSTANCE}, or a size-limit failure
     */
    public FrameParseResult feed(ByteBuffer input) {
        Objects.requireNonNull(input, "input");
        int pos = input.position();
        int limit = input.limit();
        int available = limit - pos;
        if (available == 0) {
            return FrameParseResult.NeedMore.INSTANCE;
        }

        int remainingBudget = maxFramedBytes - size;
        int scanLen = Math.min(available, remainingBudget);
        int scanEnd = pos + scanLen;
        int separatorIndex = -1;
        for (int i = pos; i < scanEnd; i++) {
            if (input.get(i) == RECORD_SEPARATOR) {
                separatorIndex = i;
                break;
            }
        }

        if (separatorIndex >= 0) {
            int chunkLen = separatorIndex - pos;
            byte[] body;
            if (size == 0) {
                if (chunkLen == 0) {
                    body = EMPTY_BYTES;
                } else {
                    body = new byte[chunkLen];
                    input.get(body);
                }
            } else {
                body = new byte[size + chunkLen];
                System.arraycopy(buffer, 0, body, 0, size);
                if (chunkLen > 0) {
                    input.get(body, size, chunkLen);
                }
                size = 0;
            }
            // Consume the 0x1E separator byte while leaving any subsequent bytes unread.
            input.get();
            return new FrameParseResult.Frame(body, body.length + 1);
        }

        if (size + scanLen >= maxFramedBytes) {
            input.position(scanEnd);
            release();
            return new FrameParseResult.Failure(
                    WireErrorCode.FRAME_TOO_LARGE,
                    "Text frame exceeded maximum framed size of " + maxFramedBytes + " bytes without 0x1E");
        }

        ensureCapacity(size + scanLen);
        input.get(buffer, size, scanLen);
        size += scanLen;
        return FrameParseResult.NeedMore.INSTANCE;
    }

    /**
     * Returns whether this parser currently holds uncommitted partial frame bytes.
     *
     * @return {@code true} if partial bytes have been accumulated since the last complete frame
     */
    public boolean hasPartialData() {
        return size > 0;
    }

    /**
     * Discards any buffered partial frame bytes without altering the configured limit.
     */
    public void discardPartial() {
        size = 0;
    }

    /**
     * Releases all internal buffer storage held by this parser.
     */
    public void release() {
        size = 0;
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
     * Ensures the private accumulation buffer can store at least {@code required} bytes using geometric growth capped
     * at {@code maxFramedBytes - 1}.
     *
     * @param required minimum capacity needed for accumulated body bytes
     */
    private void ensureCapacity(int required) {
        if (buffer != null && buffer.length >= required) {
            return;
        }
        int maxBodyCap = Math.max(1, maxFramedBytes - 1);
        int cap = (buffer == null) ? Math.min(maxBodyCap, INITIAL_BUFFER_CAPACITY) : buffer.length;
        while (cap < required) {
            long doubled = (long) cap * 2L;
            cap = (doubled >= maxBodyCap) ? maxBodyCap : (int) doubled;
        }
        buffer = (buffer == null) ? new byte[cap] : Arrays.copyOf(buffer, cap);
    }
}
