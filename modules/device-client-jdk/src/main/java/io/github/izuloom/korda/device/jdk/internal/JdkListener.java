package io.github.izuloom.korda.device.jdk.internal;

import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded JDK {@link WebSocket.Listener} enforcing DEV-C01 incremental UTF-8 framing, split
 * surrogate carry across fragments, intervening Ping/Pong preservation, single-callback demand
 * accounting, and binary frame rejection.
 *
 * <p>Borrowed JDK callback buffers are copied synchronously before returning from each callback.
 * Text assembly maintains an exact UTF-8 byte counter and trailing high-surrogate carry so
 * non-BMP supplementary characters split across fragments survive intact even when RFC 6455 Ping
 * or Pong frames interleave between text fragments.
 */
public final class JdkListener implements WebSocket.Listener {

    /** Private JDK WebSocket close code for protocol errors (mirrors RFC 6455 1002). */
    public static final int CLOSE_PROTOCOL_ERROR = 4002;

    /** Private JDK WebSocket close code for bad text / surrogate errors (mirrors RFC 6455 1007). */
    public static final int CLOSE_BAD_TEXT = 4007;

    /** Private JDK WebSocket close code for policy violations (mirrors RFC 6455 1008). */
    public static final int CLOSE_POLICY_VIOLATION = 4008;

    /** Private JDK WebSocket close code for oversized frames (mirrors RFC 6455 1009). */
    public static final int CLOSE_MESSAGE_TOO_BIG = 4009;

    /** Private JDK WebSocket close code for overload (mirrors RFC 6455 1013). */
    public static final int CLOSE_OVERLOAD = 4013;

    /**
     * Sink receiving reassembled complete text messages and transport lifecycle events.
     */
    public interface FrameSink {
        /**
         * Invoked when the underlying WebSocket opens.
         *
         * @param webSocket opened JDK WebSocket
         */
        void onOpen(WebSocket webSocket);

        /**
         * Invoked when one complete, UTF-8-bounded text message has been assembled.
         *
         * @param utf8Bytes newly allocated UTF-8 bytes of the complete text message
         */
        void onCompleteText(byte[] utf8Bytes);

        /**
         * Invoked when a transport Ping or Pong control frame is observed.
         *
         * @param pong {@code true} for Pong, {@code false} for Ping
         * @param payload copied control payload bytes
         */
        void onControlFrame(boolean pong, byte[] payload);

        /**
         * Invoked once when the listener rejects an inbound frame for violating framing limits.
         *
         * @param closeCode private DEV-C01 close code (4002..4013)
         * @param reason safe static close reason
         */
        void onFrameViolation(int closeCode, String reason);

        /**
         * Invoked at most once when the transport terminates cleanly or with an error.
         *
         * @param statusCode RFC 6455 close status code, or {@code -1} on transport error
         * @param error transport error, or {@code null} on normal close
         */
        void onTerminated(int statusCode, Throwable error);
    }

    private final Object assemblyLock = new Object();
    private final FrameSink sink;
    private final AtomicBoolean terminated = new AtomicBoolean();
    private volatile int maxBytes;
    private StringBuilder textBuffer;
    private int accumulatedUtf8Bytes;
    private char pendingHighSurrogate;

    /**
     * Creates a listener with an initial UTF-8 message byte ceiling.
     *
     * @param initialMaxBytes initial maximum assembled UTF-8 text size ({@code 8192..65536})
     * @param sink target frame and lifecycle sink
     */
    public JdkListener(int initialMaxBytes, FrameSink sink) {
        if (initialMaxBytes < EnvelopeCodec.MIN_MAX_BYTES || initialMaxBytes > EnvelopeCodec.MAX_ENVELOPE_BYTES) {
            throw new IllegalArgumentException("initialMaxBytes out of range");
        }
        this.maxBytes = initialMaxBytes;
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Updates the active negotiated UTF-8 envelope ceiling after {@code Registered} completes.
     *
     * @param negotiatedMaxBytes negotiated maximum UTF-8 message size ({@code 8192..65536})
     */
    public void updateMaxBytes(int negotiatedMaxBytes) {
        if (negotiatedMaxBytes < EnvelopeCodec.MIN_MAX_BYTES || negotiatedMaxBytes > EnvelopeCodec.MAX_ENVELOPE_BYTES) {
            throw new IllegalArgumentException("negotiatedMaxBytes out of range");
        }
        this.maxBytes = negotiatedMaxBytes;
    }

    /**
     * Returns the current enforced UTF-8 message ceiling.
     *
     * @return current max bytes
     */
    public int maxBytes() {
        return maxBytes;
    }

    /**
     * Installs initial single-message demand ({@code request(1)}) and notifies the sink.
     *
     * @param webSocket opened JDK WebSocket
     */
    @Override
    public void onOpen(WebSocket webSocket) {
        sink.onOpen(webSocket);
        if (!terminated.get()) {
            webSocket.request(1);
        }
    }

    /**
     * Incrementally validates UTF-8 byte count and surrogate pairing for a text fragment, copies
     * the text before returning, delivers complete messages, and replenishes one callback credit.
     *
     * @param webSocket active WebSocket
     * @param data borrowed character fragment
     * @param last whether this fragment terminates the text message
     * @return {@code null} because data is copied synchronously before return
     */
    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        if (terminated.get()) {
            return null;
        }
        byte[] completeMessage = null;
        int violationCode = 0;
        String violationReason = null;
        synchronized (assemblyLock) {
            if (textBuffer == null) {
                textBuffer = new StringBuilder(Math.min(data.length() + 64, maxBytes));
                accumulatedUtf8Bytes = 0;
                pendingHighSurrogate = 0;
            }
            int limit = maxBytes;
            int len = data.length();
            for (int i = 0; i < len; i++) {
                char c = data.charAt(i);
                if (pendingHighSurrogate != 0) {
                    if (!Character.isLowSurrogate(c)) {
                        violationCode = CLOSE_BAD_TEXT;
                        violationReason = "Unpaired high surrogate";
                        resetAssembly();
                        break;
                    }
                    accumulatedUtf8Bytes += 4;
                    if (accumulatedUtf8Bytes > limit) {
                        violationCode = CLOSE_MESSAGE_TOO_BIG;
                        violationReason = "Envelope exceeds negotiated maxBytes";
                        resetAssembly();
                        break;
                    }
                    textBuffer.append(pendingHighSurrogate).append(c);
                    pendingHighSurrogate = 0;
                } else if (Character.isHighSurrogate(c)) {
                    pendingHighSurrogate = c;
                } else if (Character.isLowSurrogate(c)) {
                    violationCode = CLOSE_BAD_TEXT;
                    violationReason = "Unpaired low surrogate";
                    resetAssembly();
                    break;
                } else {
                    int charBytes = utf8Length(c);
                    accumulatedUtf8Bytes += charBytes;
                    if (accumulatedUtf8Bytes > limit) {
                        violationCode = CLOSE_MESSAGE_TOO_BIG;
                        violationReason = "Envelope exceeds negotiated maxBytes";
                        resetAssembly();
                        break;
                    }
                    textBuffer.append(c);
                }
            }
            if (violationCode == 0 && last) {
                if (pendingHighSurrogate != 0) {
                    violationCode = CLOSE_BAD_TEXT;
                    violationReason = "Dangling high surrogate";
                    resetAssembly();
                } else {
                    completeMessage = textBuffer.toString().getBytes(StandardCharsets.UTF_8);
                    resetAssembly();
                    if (completeMessage.length > limit) {
                        violationCode = CLOSE_MESSAGE_TOO_BIG;
                        violationReason = "Envelope exceeds negotiated maxBytes";
                        completeMessage = null;
                    }
                }
            }
        }
        if (violationCode != 0) {
            triggerViolation(webSocket, violationCode, violationReason);
            return null;
        }
        if (completeMessage != null) {
            sink.onCompleteText(completeMessage);
        }
        if (!terminated.get()) {
            webSocket.request(1);
        }
        return null;
    }

    /**
     * Rejects binary WebSocket frames as protocol errors under DEV-C01 Wire v1.
     *
     * @param webSocket active WebSocket
     * @param data borrowed binary buffer
     * @param last whether this fragment ends the binary message
     * @return {@code null}
     */
    @Override
    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
        if (!terminated.get()) {
            triggerViolation(webSocket, CLOSE_PROTOCOL_ERROR, "Binary frames are forbidden");
        }
        return null;
    }

    /**
     * Copies Ping payload without disturbing any in-progress text fragment assembly and replenishes
     * one callback credit while allowing JDK automatic Pong emission.
     *
     * @param webSocket active WebSocket
     * @param message borrowed Ping payload
     * @return {@code null}
     */
    @Override
    public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
        if (terminated.get()) {
            return null;
        }
        byte[] copy = copyBuffer(message);
        sink.onControlFrame(false, copy);
        if (!terminated.get()) {
            webSocket.request(1);
        }
        return null;
    }

    /**
     * Copies Pong payload without disturbing any in-progress text fragment assembly and replenishes
     * one callback credit.
     *
     * @param webSocket active WebSocket
     * @param message borrowed Pong payload
     * @return {@code null}
     */
    @Override
    public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
        if (terminated.get()) {
            return null;
        }
        byte[] copy = copyBuffer(message);
        sink.onControlFrame(true, copy);
        if (!terminated.get()) {
            webSocket.request(1);
        }
        return null;
    }

    /**
     * Converges clean close onto a single terminal notification without requesting further demand.
     *
     * @param webSocket active WebSocket
     * @param statusCode RFC 6455 close status
     * @param reason peer close reason (not forwarded verbatim)
     * @return {@code null}
     */
    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        if (terminated.compareAndSet(false, true)) {
            synchronized (assemblyLock) {
                resetAssembly();
            }
            sink.onTerminated(statusCode, null);
        }
        return null;
    }

    /**
     * Converges transport error onto a single terminal notification without requesting further demand.
     *
     * @param webSocket active WebSocket
     * @param error transport error
     */
    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        if (terminated.compareAndSet(false, true)) {
            synchronized (assemblyLock) {
                resetAssembly();
            }
            sink.onTerminated(-1, error);
        }
    }

    /**
     * Terminates reception on framing violation and notifies the sink once.
     *
     * @param webSocket active WebSocket
     * @param closeCode close status code
     * @param reason static sanitized reason
     */
    private void triggerViolation(WebSocket webSocket, int closeCode, String reason) {
        if (terminated.compareAndSet(false, true)) {
            try {
                webSocket.sendClose(closeCode, reason);
            } catch (Throwable ignored) {
                // Socket may already be closing or aborted.
            }
            sink.onFrameViolation(closeCode, reason);
            sink.onTerminated(closeCode, null);
        }
    }

    /** Clears fragment assembly state under {@code assemblyLock}. */
    private void resetAssembly() {
        textBuffer = null;
        accumulatedUtf8Bytes = 0;
        pendingHighSurrogate = 0;
    }

    /** Computes exact UTF-8 byte length of one non-surrogate BMP character. */
    private static int utf8Length(char c) {
        if (c < 0x80) {
            return 1;
        }
        if (c < 0x800) {
            return 2;
        }
        return 3;
    }

    /** Copies remaining bytes out of a borrowed {@link ByteBuffer} without mutating its position. */
    private static byte[] copyBuffer(ByteBuffer buffer) {
        if (buffer == null || !buffer.hasRemaining()) {
            return new byte[0];
        }
        ByteBuffer dup = buffer.duplicate();
        byte[] copy = new byte[dup.remaining()];
        dup.get(copy);
        return copy;
    }
}
