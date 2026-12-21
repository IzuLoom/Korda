package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.util.Arrays;
import java.util.Objects;

/**
 * Closed outcome of encoding a single unframed Hub message body through a {@link BodyCodec}.
 */
public sealed interface BodyWriteResult permits BodyWriteResult.Encoded, BodyWriteResult.Failure {

    /**
     * Successfully encoded unframed body bytes stored with defensive cloning.
     *
     * @param unframedBytes encoded unframed bytes
     */
    record Encoded(byte[] unframedBytes) implements BodyWriteResult {
        /**
         * Validates and defensively clones the unframed byte array.
         *
         * @param unframedBytes encoded unframed bytes
         */
        public Encoded {
            Objects.requireNonNull(unframedBytes, "unframedBytes");
            unframedBytes = unframedBytes.clone();
        }

        /**
         * Returns a defensive clone of the encoded unframed bytes.
         *
         * @return fresh copy of the unframed bytes
         */
        @Override
        public byte[] unframedBytes() {
            return unframedBytes.clone();
        }

        /**
         * Returns the internal byte array directly for package-internal framing without extra copying.
         *
         * @return internal unframed byte array
         */
        byte[] internalBytes() {
            return unframedBytes;
        }

        /**
         * Compares encoded results by byte array contents.
         *
         * @param other candidate object
         * @return {@code true} if the other object is an {@code Encoded} with identical bytes
         */
        @Override
        public boolean equals(Object other) {
            return other instanceof Encoded encoded && Arrays.equals(unframedBytes, encoded.unframedBytes);
        }

        /**
         * Computes a content-based hash code over the unframed bytes.
         *
         * @return byte array hash code
         */
        @Override
        public int hashCode() {
            return Arrays.hashCode(unframedBytes);
        }

        /**
         * Returns a redacted diagnostic description showing only the byte length.
         *
         * @return redacted summary of this encoded body
         */
        @Override
        public String toString() {
            return "BodyWriteResult.Encoded[length=" + unframedBytes.length + "]";
        }
    }

    /**
     * Local serialization failure producing zero outbound bytes.
     *
     * @param code typed wire error classification
     * @param detail safe diagnostic detail message
     */
    record Failure(WireErrorCode code, String detail) implements BodyWriteResult {
        /**
         * Validates that the error code and detail message are non-null.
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
