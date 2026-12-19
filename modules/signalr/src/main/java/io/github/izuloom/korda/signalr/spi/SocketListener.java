package io.github.izuloom.korda.signalr.spi;

import java.nio.ByteBuffer;

/**
 * Server-supplied callback receiver for serialized WebSocket lifecycle and fragment events.
 */
public interface SocketListener {

    /**
     * Invoked once when the upgraded WebSocket opens and {@code writer} becomes usable.
     *
     * @param writer active socket writer
     */
    void onOpen(SocketWriter writer);

    /**
     * Invoked in order for each inbound WebSocket frame fragment.
     *
     * @param format payload format of the enclosing WebSocket message
     * @param bytes borrowed buffer slice valid only for the duration of this callback
     * @param last {@code true} if this fragment terminates the current WebSocket message
     */
    void onFragment(Format format, ByteBuffer bytes, boolean last);

    /**
     * Invoked once when a normal WebSocket close frame is received from the peer.
     *
     * @param code WebSocket close status code
     * @param reason peer close reason text, never logged verbatim
     */
    void onClose(int code, String reason);

    /**
     * Invoked once when a post-open transport error terminates the socket.
     *
     * @param failure transport failure cause
     */
    void onError(Throwable failure);
}
