package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.util.Arrays;
import java.util.Objects;

/**
 * Closed result of feeding a byte buffer fragment into {@link TextFrameParser} or {@link BinaryFrameParser}.
 */
public sealed interface FrameParseResult
        permits FrameParseResult.Frame, FrameParseResult.NeedMore, FrameParseResult.Failure {

    /**
     * Completed frame boundary yielding an owned unframed body and total framed byte count.
     *
     * @param body unframed frame body bytes
     * @param framedLength total framed byte length including separator or binary varint prefix
     */
    record Frame(byte[] body, int framedLength) implements FrameParseResult {
        /**
         * Validates and defensively clones the unframed body array.
         *
         * @param body unframed body bytes
         * @param framedLength total framed byte count
         */
        public Frame {
            Objects.requireNonNull(body, "body");
            if (framedLength < 1) {
                throw new IllegalArgumentException("framedLength must be positive");
            }
            body = body.clone();
        }

        /**
         * Returns a defensive copy of the unframed frame body bytes.
         *
         * @return fresh copy of the unframed body bytes
         */
        @Override
        public byte[] body() {
            return body.clone();
        }

        /**
         * Returns the owned internal byte array directly for package-internal read-only wrapping.
         *
         * @return internal unframed body array
         */
        byte[] internalBody() {
            return body;
        }

        /**
         * Compares completed frames by body contents and framed length.
         *
         * @param other candidate object
         * @return {@code true} if both frames have identical bytes and framed length
         */
        @Override
        public boolean equals(Object other) {
            return other instanceof Frame frame
                    && framedLength == frame.framedLength
                    && Arrays.equals(body, frame.body);
        }

        /**
         * Computes a content-based hash code over the body bytes and framed length.
         *
         * @return hash code
         */
        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(body) + framedLength;
        }

        /**
         * Returns a redacted diagnostic description showing only byte counts.
         *
         * @return redacted summary of this parsed frame
         */
        @Override
        public String toString() {
            return "FrameParseResult.Frame[bodyLength=" + body.length + ", framedLength=" + framedLength + "]";
        }
    }

    /**
     * Offered bytes were consumed without yet reaching a complete frame boundary.
     */
    enum NeedMore implements FrameParseResult {
        /** Singleton incomplete-frame marker. */
        INSTANCE
    }

    /**
     * Framing failure detected while scanning the offered bytes.
     *
     * @param code typed wire error code
     * @param detail safe diagnostic detail message
     */
    record Failure(WireErrorCode code, String detail) implements FrameParseResult {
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
