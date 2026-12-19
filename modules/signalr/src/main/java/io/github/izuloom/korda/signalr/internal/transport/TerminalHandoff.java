package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import java.util.Objects;
import java.util.Optional;

/**
 * Terminal handoff directive issued by a hub session to the transport layer when closing a logical connection.
 */
public sealed interface TerminalHandoff
        permits TerminalHandoff.HandshakeError, TerminalHandoff.ServerClose, TerminalHandoff.SilentClose {

    /**
     * Terminal handoff for a failed hub handshake carrying the single handshake error frame to flush before closing.
     *
     * @param errorFrame non-null framed handshake error response
     */
    record HandshakeError(FramedPayload errorFrame) implements TerminalHandoff {

        /**
         * Validates that the handshake error frame is non-null.
         *
         * @throws NullPointerException if {@code errorFrame} is null
         */
        public HandshakeError {
            Objects.requireNonNull(errorFrame, "errorFrame");
        }
    }

    /**
     * Terminal handoff for a server-initiated close optionally carrying one hub Close frame and drain policy.
     *
     * @param closeFrame optional framed hub Close message to flush before transport close
     * @param orderly {@code true} for normal closure (WebSocket 1000), {@code false} for abnormal/internal closure (1011)
     * @param allowFinalPollDrain {@code true} when Long Polling may retain the final sealed batch for one final GET
     */
    record ServerClose(Optional<FramedPayload> closeFrame, boolean orderly, boolean allowFinalPollDrain)
            implements TerminalHandoff {

        /**
         * Validates that the optional close frame wrapper is non-null.
         *
         * @throws NullPointerException if {@code closeFrame} is null
         */
        public ServerClose {
            Objects.requireNonNull(closeFrame, "closeFrame");
        }
    }

    /**
     * Terminal handoff that closes the transport without emitting an additional hub frame or arming a poll drain.
     *
     * @param orderly {@code true} for normal closure (WebSocket 1000), {@code false} for error closure (1011)
     */
    record SilentClose(boolean orderly) implements TerminalHandoff {}
}
