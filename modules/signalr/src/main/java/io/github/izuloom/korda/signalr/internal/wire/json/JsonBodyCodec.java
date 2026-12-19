package io.github.izuloom.korda.signalr.internal.wire.json;

import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireErrorCode;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Stateless, thread-safe SignalR JSON Hub protocol {@link BodyCodec} backed by Jackson Core 3 streaming tokens.
 */
public final class JsonBodyCodec implements BodyCodec {

    /** Maximum permitted JSON container nesting depth including the root envelope object at depth 1. */
    public static final int MAX_DEPTH = 64;

    /** Maximum permitted ASCII character length of any JSON numeric token including sign, point, and exponent. */
    public static final int MAX_NUMBER_CHARS = 1_000;

    /** Maximum permitted absolute decimal scale of any JSON floating-point number. */
    public static final int MAX_DECIMAL_SCALE = 10_000;

    /** Shared stateless singleton instance of {@link JsonBodyCodec}. */
    public static final JsonBodyCodec INSTANCE = new JsonBodyCodec();

    /**
     * Constructs a stateless {@link JsonBodyCodec}.
     */
    public JsonBodyCodec() {}

    /**
     * Returns the shared stateless {@link JsonBodyCodec} singleton.
     *
     * @return shared JSON body codec instance
     */
    public static JsonBodyCodec instance() {
        return INSTANCE;
    }

    /**
     * Returns {@link HubProtocol#JSON}.
     *
     * @return JSON Hub protocol identifier
     */
    @Override
    public HubProtocol protocol() {
        return HubProtocol.JSON;
    }

    /**
     * Decodes a single complete, unframed UTF-8 JSON Hub message body without mutating or retaining {@code unframedBody}.
     *
     * @param unframedBody readable buffer containing exactly one unframed JSON body
     * @return decoded Hub message, skipped unknown message type, or typed wire failure
     */
    @Override
    public BodyReadResult read(ByteBuffer unframedBody) {
        Objects.requireNonNull(unframedBody, "unframedBody");
        return new BodyReadResult.Failure(WireErrorCode.MALFORMED_FRAME, "JsonBodyCodec.read not implemented");
    }

    /**
     * Serializes an immutable {@link WireMessage} into unframed UTF-8 JSON bytes within {@code maxBodyBytes}.
     *
     * @param message immutable Hub message to serialize
     * @param maxBodyBytes maximum allowed unframed body size in bytes
     * @return encoded unframed UTF-8 JSON bytes or a typed failure with zero bytes published
     */
    @Override
    public BodyWriteResult write(WireMessage message, int maxBodyBytes) {
        Objects.requireNonNull(message, "message");
        if (maxBodyBytes < 0) {
            throw new IllegalArgumentException("maxBodyBytes must not be negative");
        }
        return new BodyWriteResult.Failure(WireErrorCode.SERIALIZATION_FAILED, "JsonBodyCodec.write not implemented");
    }
}
