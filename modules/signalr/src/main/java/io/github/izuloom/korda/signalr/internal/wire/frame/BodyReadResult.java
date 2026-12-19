package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.util.Objects;

/**
 * Closed outcome of decoding a single unframed Hub message body through a {@link BodyCodec}.
 */
public sealed interface BodyReadResult
        permits BodyReadResult.Decoded, BodyReadResult.Skipped, BodyReadResult.Failure {

    /**
     * Successfully decoded Hub message.
     *
     * @param message decoded immutable wire message
     */
    record Decoded(WireMessage message) implements BodyReadResult {
        /**
         * Validates that the decoded message is non-null.
         *
         * @param message decoded wire message
         */
        public Decoded {
            Objects.requireNonNull(message, "message");
        }
    }

    /**
     * Validated envelope with an unrecognized future integer message type that must be skipped without dispatch.
     *
     * @param type unrecognized integer message type
     */
    record Skipped(int type) implements BodyReadResult {}

    /**
     * Terminal wire error encountered while decoding the unframed body.
     *
     * @param code typed wire error classification
     * @param detail safe diagnostic detail message
     */
    record Failure(WireErrorCode code, String detail) implements BodyReadResult {
        /**
         * Validates that the error code and detail string are non-null.
         *
         * @param code typed error code
         * @param detail safe diagnostic message
         */
        public Failure {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(detail, "detail");
        }
    }
}
