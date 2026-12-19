package io.github.izuloom.korda.signalr.internal.wire.pack;

import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import java.nio.ByteBuffer;

/**
 * Stateless, thread-safe MessagePack SignalR Hub body codec implementing {@link BodyCodec} over {@code msgpack-core}.
 */
public final class MessagePackBodyCodec implements BodyCodec {

    /** Shared stateless singleton instance of the MessagePack Hub body codec. */
    public static final MessagePackBodyCodec INSTANCE = new MessagePackBodyCodec();

    /**
     * Creates a stateless MessagePack Hub body codec instance.
     */
    public MessagePackBodyCodec() {}

    /**
     * Returns the shared stateless singleton instance of {@link MessagePackBodyCodec}.
     *
     * @return shared codec instance
     */
    public static MessagePackBodyCodec instance() {
        return INSTANCE;
    }

    /**
     * Returns {@link HubProtocol#MESSAGEPACK}.
     *
     * @return MessagePack Hub protocol identifier
     */
    @Override
    public HubProtocol protocol() {
        return HubProtocol.MESSAGEPACK;
    }

    /**
     * Decodes a single complete, unframed MessagePack Hub message body without mutating or retaining the caller buffer.
     *
     * @param unframedBody read-only or caller-owned buffer containing one unframed MessagePack body
     * @return decoded Hub message, skipped unrecognized message type, or typed wire failure
     */
    @Override
    public BodyReadResult read(ByteBuffer unframedBody) {
        throw new UnsupportedOperationException("SR-PACK MessagePackBodyCodec.read not yet implemented");
    }

    /**
     * Serializes an immutable Hub message into bounded unframed MessagePack bytes without publishing partial output.
     *
     * @param message immutable Hub message to serialize
     * @param maxBodyBytes maximum permitted unframed body length in bytes
     * @return encoded unframed bytes or a typed local failure publishing zero bytes
     */
    @Override
    public BodyWriteResult write(WireMessage message, int maxBodyBytes) {
        throw new UnsupportedOperationException("SR-PACK MessagePackBodyCodec.write not yet implemented");
    }
}
