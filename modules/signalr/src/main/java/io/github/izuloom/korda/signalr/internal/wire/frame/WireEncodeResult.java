package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.util.Objects;

/**
 * Closed outcome of encoding a SignalR handshake response or framed Hub message via {@link WireEncoder}.
 */
public sealed interface WireEncodeResult permits WireEncodeResult.Encoded, WireEncodeResult.Failure {

    /**
     * Successfully framed immutable outbound payload.
     *
     * @param payload immutable framed payload ready for transport writing
     */
    record Encoded(FramedPayload payload) implements WireEncodeResult {
        /**
         * Validates that the encoded payload is non-null.
         *
         * @param payload immutable framed payload
         */
        public Encoded {
            Objects.requireNonNull(payload, "payload");
        }
    }

    /**
     * Local encoding failure publishing zero bytes.
     *
     * @param code typed wire error classification
     * @param detail safe diagnostic detail message
     */
    record Failure(WireErrorCode code, String detail) implements WireEncodeResult {
        /**
         * Validates that the error code and detail message are non-null.
         *
         * @param code typed error code
         * @param detail safe diagnostic detail
         */
        public Failure {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(detail, "detail");
        }
    }
}
