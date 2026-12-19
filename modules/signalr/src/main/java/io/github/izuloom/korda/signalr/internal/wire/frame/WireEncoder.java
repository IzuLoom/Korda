package io.github.izuloom.korda.signalr.internal.wire.frame;

import io.github.izuloom.korda.signalr.spi.Format;
import java.util.Objects;
import java.util.Optional;

/**
 * Stateless encoder producing complete immutable framed SignalR handshake replies and Hub messages.
 */
public final class WireEncoder {

    /** Fixed outbound framed byte ceiling enforced by SR-WIRE (64 KiB). */
    public static final int MAX_OUTBOUND_FRAMED_BYTES = 65_536;

    /**
     * Prevents instantiation of this stateless encoder utility.
     */
    private WireEncoder() {}

    /**
     * Encodes a SignalR handshake response terminated by {@code 0x1E}.
     *
     * @param error empty for success ({@code 7B 7D 1E}), or present for an error response
     * @return immutable framed handshake reply or a local failure
     */
    public static WireEncodeResult handshake(Optional<String> error) {
        return HandshakeCodec.encodeResponse(error);
    }

    /**
     * Encodes an immutable Hub message through the supplied {@link BodyCodec} within the 64 KiB outbound ceiling.
     *
     * @param codec format-specific body codec
     * @param message immutable Hub message to encode
     * @return immutable framed payload or a local failure publishing zero bytes
     */
    public static WireEncodeResult encode(BodyCodec codec, WireMessage message) {
        return encode(codec, message, MAX_OUTBOUND_FRAMED_BYTES);
    }

    /**
     * Encodes an immutable Hub message through the supplied {@link BodyCodec} within an explicit framed byte ceiling.
     *
     * @param codec format-specific body codec
     * @param message immutable Hub message to encode
     * @param maxFramedBytes maximum permitted framed output length in bytes
     * @return immutable framed payload or a local failure publishing zero bytes
     * @throws NullPointerException if the codec or message is null
     * @throws IllegalArgumentException if the byte ceiling is not positive
     */
    static WireEncodeResult encode(BodyCodec codec, WireMessage message, int maxFramedBytes) {
        Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(message, "message");
        if (maxFramedBytes < 1) {
            throw new IllegalArgumentException("maxFramedBytes must be at least 1");
        }

        Format format = codec.protocol().transferFormat();
        int maxBodyBytes = maxBodyBytesFor(format, maxFramedBytes);
        if (maxBodyBytes <= 0) {
            return new WireEncodeResult.Failure(
                    WireErrorCode.FRAME_TOO_LARGE,
                    "Outbound framed ceiling " + maxFramedBytes + " cannot accommodate a non-empty frame");
        }

        BodyWriteResult writeResult = codec.write(message, maxBodyBytes);
        if (writeResult == null) {
            return new WireEncodeResult.Failure(
                    WireErrorCode.SERIALIZATION_FAILED, "BodyCodec returned null write result");
        }
        if (writeResult instanceof BodyWriteResult.Failure failure) {
            return new WireEncodeResult.Failure(failure.code(), failure.detail());
        }

        byte[] body = ((BodyWriteResult.Encoded) writeResult).internalBytes();
        if (body.length == 0) {
            return new WireEncodeResult.Failure(
                    WireErrorCode.SERIALIZATION_FAILED, "BodyCodec produced an empty unframed body");
        }

        if (format == Format.TEXT) {
            if ((long) body.length + 1L > maxFramedBytes) {
                return new WireEncodeResult.Failure(
                        WireErrorCode.FRAME_TOO_LARGE,
                        "Framed text message length " + ((long) body.length + 1L)
                                + " exceeds ceiling of " + maxFramedBytes + " bytes");
            }
            if (!Utf8Validator.hasValidTextContent(body) || !Utf8Validator.isValidBomFreeUtf8(body)) {
                return new WireEncodeResult.Failure(
                        WireErrorCode.SERIALIZATION_FAILED,
                        "BodyCodec produced blank or invalid UTF-8 JSON text");
            }
            byte[] framed = new byte[body.length + 1];
            System.arraycopy(body, 0, framed, 0, body.length);
            framed[body.length] = TextFrameParser.RECORD_SEPARATOR;
            return new WireEncodeResult.Encoded(FramedPayload.wrapOwned(framed));
        }

        int prefixLen = BinaryVarint.encodedLength(body.length);
        long totalFramed = (long) prefixLen + body.length;
        if (totalFramed > maxFramedBytes) {
            return new WireEncodeResult.Failure(
                    WireErrorCode.FRAME_TOO_LARGE,
                    "Framed binary message length " + totalFramed
                            + " exceeds ceiling of " + maxFramedBytes + " bytes");
        }
        byte[] framed = new byte[(int) totalFramed];
        BinaryVarint.encode(body.length, framed, 0);
        System.arraycopy(body, 0, framed, prefixLen, body.length);
        return new WireEncodeResult.Encoded(FramedPayload.wrapOwned(framed));
    }

    /**
     * Computes the maximum unframed body size that fits inside {@code maxFramedBytes} once framing overhead is added.
     *
     * @param format transfer format (text adds 1 byte for {@code 0x1E}; binary adds 1..5 varint prefix bytes)
     * @param maxFramedBytes maximum total framed byte count
     * @return maximum allowable unframed body size in bytes, or {@code 0} if no non-empty body fits
     */
    private static int maxBodyBytesFor(Format format, int maxFramedBytes) {
        if (maxFramedBytes <= 1) {
            return 0;
        }
        if (format == Format.TEXT) {
            return maxFramedBytes - 1;
        }
        int candidate = maxFramedBytes - 1;
        while (candidate > 0 && (long) BinaryVarint.encodedLength(candidate) + candidate > maxFramedBytes) {
            candidate--;
        }
        return candidate;
    }
}
