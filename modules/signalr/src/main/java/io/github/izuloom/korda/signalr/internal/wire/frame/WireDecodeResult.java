package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.util.Objects;
import java.util.Optional;

/**
 * Closed outcome returned by each incremental step of {@link WireDecoder#feed(java.nio.ByteBuffer, boolean)}.
 */
public sealed interface WireDecodeResult
        permits WireDecodeResult.Handshake,
                WireDecodeResult.Message,
                WireDecodeResult.Skipped,
                WireDecodeResult.NeedMore,
                WireDecodeResult.End,
                WireDecodeResult.Failure {

    /**
     * Successfully admitted client handshake awaiting a single {@link WireDecoder#switchTo(BodyCodec)} transition.
     *
     * @param protocol negotiated canonical Hub protocol
     * @param version negotiated Hub protocol version (1 or 2)
     */
    record Handshake(HubProtocol protocol, int version) implements WireDecodeResult {
        /**
         * Validates that the negotiated protocol is non-null and version is 1 or 2.
         *
         * @param protocol negotiated Hub protocol
         * @param version negotiated protocol version
         */
        public Handshake {
            Objects.requireNonNull(protocol, "protocol");
            if (version != 1 && version != 2) {
                throw new IllegalArgumentException("version must be 1 or 2");
            }
        }
    }

    /**
     * Decoded Hub protocol message (types 1 through 9).
     *
     * @param message decoded immutable wire message
     */
    record Message(WireMessage message) implements WireDecodeResult {
        /**
         * Validates that the decoded message is non-null.
         *
         * @param message decoded wire message
         */
        public Message {
            Objects.requireNonNull(message, "message");
        }
    }

    /**
     * Validated frame carrying an unrecognized future integer message type that was consumed without dispatch.
     *
     * @param type unrecognized integer message type
     */
    record Skipped(int type) implements WireDecodeResult {}

    /**
     * All offered bytes were consumed while the stream remains open and no complete record is ready yet.
     */
    enum NeedMore implements WireDecodeResult {
        /** Singleton need-more-bytes marker. */
        INSTANCE
    }

    /**
     * Clean end-of-input reached on a frame boundary after handshake admission.
     */
    enum End implements WireDecodeResult {
        /** Singleton clean end-of-stream marker. */
        INSTANCE
    }

    /**
     * Terminal protocol or framing failure closing the decoder and releasing internal byte storage.
     *
     * @param code typed wire error classification
     * @param detail safe internal diagnostic detail
     * @param handshakeError exact handshake error response text when a writable handshake reply should be sent
     */
    record Failure(WireErrorCode code, String detail, Optional<String> handshakeError) implements WireDecodeResult {
        /**
         * Validates that all failure fields are non-null.
         *
         * @param code typed error code
         * @param detail safe diagnostic detail
         * @param handshakeError optional wire handshake error message
         */
        public Failure {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(detail, "detail");
            Objects.requireNonNull(handshakeError, "handshakeError");
        }

        /**
         * Omits wire error text that may include the protocol token submitted by the peer.
         *
         * @return terminal failure category
         */
        @Override
        public String toString() {
            return "Failure[code=" + code + "]";
        }
    }
}
