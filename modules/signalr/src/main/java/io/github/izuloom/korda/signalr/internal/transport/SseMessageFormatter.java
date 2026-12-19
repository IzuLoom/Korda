package io.github.izuloom.korda.signalr.internal.transport;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Formats UTF-8 SignalR payloads into ASP.NET Core SignalR Server-Sent Events frames matching
 * {@code ServerSentEventsMessageFormatter.cs} byte-for-byte.
 */
final class SseMessageFormatter {

    /** Opening SSE comment bytes ({@code ":\r\n"}) flushed immediately when an SSE stream opens. */
    static final byte[] OPENING_COMMENT = new byte[] {':', '\r', '\n'};

    private static final byte[] DATA_PREFIX = new byte[] {'d', 'a', 't', 'a', ':', ' '};
    private static final byte[] CRLF = new byte[] {'\r', '\n'};
    private static final byte LF = (byte) '\n';
    private static final byte CR = (byte) '\r';

    /** Prevents instantiation of this static formatter utility. */
    private SseMessageFormatter() {}

    /**
     * Formats raw payload bytes into a single unnamed SSE event without introducing record separators or splitting
     * multi-byte UTF-8 sequences. Enforces the SR-HTTP {@code 8 * N + 10} expansion ceiling.
     *
     * @param payload immutable byte array containing the payload to format
     * @return formatted SSE event bytes
     */
    static byte[] format(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        int len = payload.length;
        int firstLf = indexOfLf(payload, 0, len);
        byte[] result;
        if (firstLf < 0) {
            if (len == 0) {
                result = CRLF.clone();
            } else {
                result = new byte[DATA_PREFIX.length + len + CRLF.length + CRLF.length];
                int pos = 0;
                System.arraycopy(DATA_PREFIX, 0, result, pos, DATA_PREFIX.length);
                pos += DATA_PREFIX.length;
                System.arraycopy(payload, 0, result, pos, len);
                pos += len;
                System.arraycopy(CRLF, 0, result, pos, CRLF.length);
                pos += CRLF.length;
                System.arraycopy(CRLF, 0, result, pos, CRLF.length);
            }
        } else {
            ByteArrayOutputStream out = new ByteArrayOutputStream(len + 16);
            int start = 0;
            while (true) {
                int lf = indexOfLf(payload, start, len);
                int segEnd;
                boolean more;
                if (lf < 0) {
                    segEnd = len;
                    more = false;
                } else {
                    int segLen = lf - start;
                    if (segLen > 1 && payload[lf - 1] == CR) {
                        segEnd = lf - 1;
                    } else {
                        segEnd = lf;
                    }
                    more = true;
                }
                out.writeBytes(DATA_PREFIX);
                if (segEnd > start) {
                    out.write(payload, start, segEnd - start);
                }
                out.writeBytes(CRLF);
                if (!more) {
                    break;
                }
                start = lf + 1;
            }
            out.writeBytes(CRLF);
            result = out.toByteArray();
        }
        long maxAllowed = 8L * len + 10L;
        if (result.length > maxAllowed) {
            throw new IllegalStateException("SSE formatted payload exceeded 8*N+10 bound");
        }
        return result;
    }

    /**
     * Formats the remaining bytes of {@code buffer} without mutating its position or limit.
     *
     * @param buffer non-null byte buffer view
     * @return formatted SSE event bytes
     */
    static byte[] format(ByteBuffer buffer) {
        Objects.requireNonNull(buffer, "buffer");
        ByteBuffer dup = buffer.duplicate();
        byte[] bytes = new byte[dup.remaining()];
        dup.get(bytes);
        return format(bytes);
    }

    /**
     * Finds the first ASCII line feed ({@code 0x0A}) in {@code bytes} starting at {@code fromIndex}.
     *
     * @param bytes source array
     * @param fromIndex inclusive start offset
     * @param limit exclusive end offset
     * @return index of first LF, or {@code -1} if none exists
     */
    private static int indexOfLf(byte[] bytes, int fromIndex, int limit) {
        for (int i = fromIndex; i < limit; i++) {
            if (bytes[i] == LF) {
                return i;
            }
        }
        return -1;
    }
}
