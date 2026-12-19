package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.nio.ByteBuffer;

/**
 * Internal integration seam between the framing layer and format-specific Hub body codecs (JSON and MessagePack).
 */
public interface BodyCodec {

    /**
     * Returns the Hub protocol implemented by this body codec.
     *
     * @return supported Hub protocol
     */
    HubProtocol protocol();

    /**
     * Decodes a single complete, unframed Hub message body from a bounded read-only buffer positioned at 0.
     *
     * @param unframedBody read-only buffer whose remaining bytes contain exactly one unframed body
     * @return decoded message, skipped future message type, or typed wire failure
     */
    BodyReadResult read(ByteBuffer unframedBody);

    /**
     * Serializes an immutable Hub message into unframed bytes within the provided body byte budget.
     *
     * @param message immutable Hub message to encode
     * @param maxBodyBytes maximum permitted unframed body length in bytes
     * @return owned unframed bytes or a typed wire failure
     */
    BodyWriteResult write(WireMessage message, int maxBodyBytes);
}
