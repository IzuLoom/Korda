package io.github.izuloom.korda.signalr.internal.wire.frame;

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
        Objects.requireNonNull(error, "error");
        throw new UnsupportedOperationException("Not yet implemented");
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
     */
    static WireEncodeResult encode(BodyCodec codec, WireMessage message, int maxFramedBytes) {
        Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(message, "message");
        if (maxFramedBytes < 1) {
            throw new IllegalArgumentException("maxFramedBytes must be at least 1");
        }
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
