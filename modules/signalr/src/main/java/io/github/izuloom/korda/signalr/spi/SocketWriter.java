package io.github.izuloom.korda.signalr.spi;

import java.nio.ByteBuffer;
import java.util.concurrent.CompletionStage;

/**
 * Host-implemented serialized outbound WebSocket message writer.
 */
public interface SocketWriter {

    /**
     * Sends one complete WebSocket message using {@code format} and the remaining bytes of {@code bytes}.
     *
     * @param format payload format
     * @param bytes borrowed buffer whose remaining bytes must remain intact until the returned stage settles
     * @return completion stage settling when the message send completes or fails
     */
    CompletionStage<Void> send(Format format, ByteBuffer bytes);

    /**
     * Initiates a serialized WebSocket close handshake with a legal close code and public reason.
     *
     * @param code legal WebSocket close status code
     * @param reason public close reason at most 123 UTF-8 bytes
     * @return completion stage sharing the first close outcome
     */
    CompletionStage<Void> close(int code, String reason);
}
