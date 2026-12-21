package io.github.izuloom.korda.signalr.internal.wire.frame;

import io.github.izuloom.korda.signalr.spi.Format;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Stateful sequential per-connection SignalR wire decoder covering handshake admission, single-use protocol switch,
 * incremental text or binary framing, and post-handshake body decoding.
 */
public final class WireDecoder {

    /** Default inbound maximum framed record size in bytes (32 KiB). */
    public static final int DEFAULT_MAX_INBOUND_BYTES = 32_768;

    /** Default monotonic handshake deadline in nanoseconds (15 seconds). */
    public static final long DEFAULT_HANDSHAKE_TIMEOUT_NANOS = 15_000_000_000L;

    /**
     * Internal lifecycle states enforcing strict single-use transitions.
     */
    private enum State {
        /** Awaiting the initial JSON handshake request terminated by {@code 0x1E}. */
        AWAITING_HANDSHAKE,
        /** Handshake admitted; waiting for one call to {@link #switchTo(BodyCodec)}. */
        HANDSHAKE_PARSED,
        /** Actively decoding post-handshake Hub messages through the selected {@link BodyCodec}. */
        ACTIVE,
        /** Peer Close decoded or clean end-of-input reached between frames after handshake admission. */
        ENDED,
        /** Terminal protocol, framing, timeout, or truncation failure reached. */
        FAILED
    }

    private final Set<HubProtocol> enabledProtocols;
    private final Set<Format> supportedFormats;
    private final int maxInboundBytes;
    private final long handshakeTimeoutNanos;
    private final LongSupplier nanoClock;
    private final long handshakeStartNanos;
    private final AtomicBoolean busy = new AtomicBoolean();

    private State state;
    private HubProtocol negotiatedProtocol;
    private BodyCodec bodyCodec;
    private TextFrameParser textParser;
    private BinaryFrameParser binaryParser;

    /**
     * Creates a new wire decoder starting in the handshake phase with default protocols, 32 KiB cap, and 15 s deadline.
     *
     * @param supportedFormats transfer formats supported by the physical transport
     */
    public WireDecoder(Set<Format> supportedFormats) {
        this(
                EnumSet.allOf(HubProtocol.class),
                supportedFormats,
                DEFAULT_MAX_INBOUND_BYTES,
                DEFAULT_HANDSHAKE_TIMEOUT_NANOS,
                System::nanoTime);
    }

    /**
     * Creates a new wire decoder starting in the handshake phase with explicit protocol, transport, and size limits.
     *
     * @param enabledProtocols Hub protocols enabled on the server endpoint
     * @param supportedFormats transfer formats supported by the physical transport
     * @param maxInboundBytes maximum framed record size in bytes
     */
    public WireDecoder(Set<HubProtocol> enabledProtocols, Set<Format> supportedFormats, int maxInboundBytes) {
        this(enabledProtocols, supportedFormats, maxInboundBytes, DEFAULT_HANDSHAKE_TIMEOUT_NANOS, System::nanoTime);
    }

    /**
     * Creates a new wire decoder starting in the handshake phase with an injectable monotonic clock.
     *
     * @param enabledProtocols Hub protocols enabled on the server endpoint
     * @param supportedFormats transfer formats supported by the physical transport
     * @param maxInboundBytes maximum framed record size in bytes
     * @param handshakeTimeoutNanos monotonic handshake timeout in nanoseconds
     * @param nanoClock monotonic nanosecond clock supplier
     */
    public WireDecoder(
            Set<HubProtocol> enabledProtocols,
            Set<Format> supportedFormats,
            int maxInboundBytes,
            long handshakeTimeoutNanos,
            LongSupplier nanoClock) {
        Objects.requireNonNull(enabledProtocols, "enabledProtocols");
        Objects.requireNonNull(supportedFormats, "supportedFormats");
        Objects.requireNonNull(nanoClock, "nanoClock");
        if (maxInboundBytes < 1) {
            throw new IllegalArgumentException("maxInboundBytes must be at least 1");
        }
        if (handshakeTimeoutNanos < 1L) {
            throw new IllegalArgumentException("handshakeTimeoutNanos must be positive");
        }
        this.enabledProtocols = copyEnumSet(enabledProtocols, HubProtocol.class);
        this.supportedFormats = copyEnumSet(supportedFormats, Format.class);
        this.maxInboundBytes = maxInboundBytes;
        this.handshakeTimeoutNanos = handshakeTimeoutNanos;
        this.nanoClock = nanoClock;
        this.handshakeStartNanos = nanoClock.getAsLong();
        this.state = State.AWAITING_HANDSHAKE;
        this.textParser = new TextFrameParser(maxInboundBytes);
    }

    /**
     * Creates a wire decoder directly in the active post-handshake state for resumed sessions or codec-only tests.
     *
     * @param codec active format-specific body codec
     * @param maxInboundBytes maximum framed record size in bytes
     */
    private WireDecoder(BodyCodec codec, int maxInboundBytes) {
        this.enabledProtocols = Set.of(codec.protocol());
        this.supportedFormats = Set.of(codec.protocol().transferFormat());
        this.maxInboundBytes = maxInboundBytes;
        this.handshakeTimeoutNanos = DEFAULT_HANDSHAKE_TIMEOUT_NANOS;
        this.nanoClock = System::nanoTime;
        this.handshakeStartNanos = 0L;
        this.state = State.ACTIVE;
        this.negotiatedProtocol = codec.protocol();
        this.bodyCodec = codec;
        if (codec.protocol().transferFormat() == Format.TEXT) {
            this.textParser = new TextFrameParser(maxInboundBytes);
        } else {
            this.binaryParser = new BinaryFrameParser(maxInboundBytes);
        }
    }

    /**
     * Creates a wire decoder already switched to an active {@link BodyCodec} for resumed sessions or codec-only tests.
     *
     * @param codec active format-specific body codec
     * @param maxInboundBytes maximum framed record size in bytes
     * @return active wire decoder positioned at a fresh frame boundary
     */
    public static WireDecoder active(BodyCodec codec, int maxInboundBytes) {
        Objects.requireNonNull(codec, "codec");
        if (maxInboundBytes < 1) {
            throw new IllegalArgumentException("maxInboundBytes must be at least 1");
        }
        return new WireDecoder(codec, maxInboundBytes);
    }

    /**
     * Feeds inbound bytes into the decoder, advancing {@code input}'s position only by consumed bytes.
     * A decoded Close is the final result. Any trailing bytes remain unread.
     *
     * @param input caller-owned readable buffer
     * @param endOfInput {@code true} if no more bytes will ever arrive on this stream
     * @return next decode step result
     * @throws NullPointerException if the input buffer is null
     * @throws IllegalStateException if another operation is in progress, the switch is pending or decoding has ended
     */
    public WireDecodeResult feed(ByteBuffer input, boolean endOfInput) {
        Objects.requireNonNull(input, "input");
        beginOperation();
        try {
            return switch (state) {
                case AWAITING_HANDSHAKE -> feedHandshake(input, endOfInput);
                case ACTIVE -> feedActive(input, endOfInput);
                case HANDSHAKE_PARSED -> throw new IllegalStateException(
                        "Must call switchTo(BodyCodec) after handshake admission before feeding further bytes");
                case ENDED, FAILED -> throw new IllegalStateException(
                        "WireDecoder has already terminated in state " + state);
            };
        } finally {
            busy.set(false);
        }
    }

    /**
     * Performs the single allowed transition from {@code HANDSHAKE_PARSED} to active framing with the selected codec.
     *
     * @param codec body codec matching the negotiated {@link HubProtocol}
     * @throws NullPointerException if the codec is null
     * @throws IllegalStateException if the decoder is busy, not awaiting a switch or the codec does not match
     */
    public void switchTo(BodyCodec codec) {
        Objects.requireNonNull(codec, "codec");
        beginOperation();
        try {
            if (state != State.HANDSHAKE_PARSED) {
                throw new IllegalStateException("switchTo(BodyCodec) is only valid in HANDSHAKE_PARSED, got " + state);
            }
            HubProtocol protocol = codec.protocol();
            if (protocol != negotiatedProtocol) {
                throw new IllegalStateException(
                        "BodyCodec protocol " + protocol + " does not match negotiated " + negotiatedProtocol);
            }
            this.bodyCodec = codec;
            if (negotiatedProtocol.transferFormat() == Format.BINARY) {
                textParser = null;
                binaryParser = new BinaryFrameParser(maxInboundBytes);
            }
            state = State.ACTIVE;
        } finally {
            busy.set(false);
        }
    }

    /**
     * Discards any incomplete buffered frame bytes on a recoverable transport detach while retaining the active codec.
     *
     * @throws IllegalStateException if the decoder is busy or not currently in the active post-handshake state
     */
    public void discardPartialOnDetach() {
        beginOperation();
        try {
            if (state != State.ACTIVE) {
                throw new IllegalStateException(
                        "discardPartialOnDetach() is only valid while ACTIVE, got " + state);
            }
            releaseParsers();
        } finally {
            busy.set(false);
        }
    }

    /**
     * Claims exclusive access to the decoder until the caller clears the flag in a finally block.
     *
     * @throws IllegalStateException if a concurrent or reentrant operation already owns the decoder
     */
    private void beginOperation() {
        if (!busy.compareAndSet(false, true)) {
            throw new IllegalStateException("WireDecoder operation already in progress");
        }
    }

    /**
     * Returns the current private framing buffer capacity in bytes for cleanup verification.
     *
     * @return retained buffer capacity in bytes, or {@code 0} when released
     */
    int retainedBufferCapacity() {
        int cap = 0;
        if (textParser != null) {
            cap += textParser.retainedBufferCapacity();
        }
        if (binaryParser != null) {
            cap += binaryParser.retainedBufferCapacity();
        }
        return cap;
    }

    /**
     * Processes inbound bytes during the initial handshake phase, enforcing the monotonic deadline and frame cap.
     *
     * @param input caller-owned readable buffer
     * @param endOfInput {@code true} if the transport reached EOF
     * @return handshake admission, {@link WireDecodeResult.NeedMore#INSTANCE}, or a terminal failure
     */
    private WireDecodeResult feedHandshake(ByteBuffer input, boolean endOfInput) {
        long elapsedNanos = nanoClock.getAsLong() - handshakeStartNanos;
        if (elapsedNanos >= handshakeTimeoutNanos) {
            return fail(
                    WireErrorCode.HANDSHAKE_TIMEOUT,
                    "Handshake deadline exceeded",
                    Optional.of(HandshakeCodec.HANDSHAKE_CANCELED_ERROR));
        }

        FrameParseResult frameResult = textParser.feed(input);
        if (frameResult instanceof FrameParseResult.Frame frame) {
            HandshakeCodec.AdmissionResult admission = HandshakeCodec.admit(
                    frame.internalBody(), enabledProtocols, supportedFormats);
            if (admission instanceof HandshakeCodec.AdmissionResult.Accepted accepted) {
                textParser.release();
                negotiatedProtocol = accepted.protocol();
                state = State.HANDSHAKE_PARSED;
                return new WireDecodeResult.Handshake(accepted.protocol(), accepted.version());
            }
            HandshakeCodec.AdmissionResult.Rejected rejected = (HandshakeCodec.AdmissionResult.Rejected) admission;
            return fail(rejected.code(), rejected.detail(), Optional.of(rejected.handshakeError()));
        }
        if (frameResult instanceof FrameParseResult.Failure failure) {
            return fail(
                    failure.code(),
                    failure.detail(),
                    Optional.of(HandshakeCodec.HANDSHAKE_CANCELED_ERROR));
        }
        if (endOfInput) {
            return fail(
                    WireErrorCode.TRUNCATED,
                    "Stream ended before SignalR handshake completed",
                    Optional.empty());
        }
        return WireDecodeResult.NeedMore.INSTANCE;
    }

    /**
     * Processes inbound bytes after handshake admission using either text or binary framing and the bound
     * {@link BodyCodec}.
     *
     * @param input caller-owned readable buffer
     * @param endOfInput {@code true} if the transport reached EOF
     * @return decoded message, skipped type, {@link WireDecodeResult.NeedMore#INSTANCE}, {@link WireDecodeResult.End#INSTANCE},
     *     or a terminal failure
     */
    private WireDecodeResult feedActive(ByteBuffer input, boolean endOfInput) {
        if (textParser != null) {
            FrameParseResult frameResult = textParser.feed(input);
            if (frameResult instanceof FrameParseResult.Frame frame) {
                byte[] body = frame.internalBody();
                if (!Utf8Validator.hasValidTextContent(body)) {
                    return fail(
                            WireErrorCode.MALFORMED_FRAME,
                            "Text Hub frame is blank or contains a prohibited control byte",
                            Optional.empty());
                }
                if (!Utf8Validator.isValidBomFreeUtf8(body)) {
                    return fail(
                            WireErrorCode.INVALID_UTF8,
                            "Text Hub frame contained invalid UTF-8 or a prohibited BOM",
                            Optional.empty());
                }
                return decodeBody(body);
            }
            if (frameResult instanceof FrameParseResult.Failure failure) {
                return fail(failure.code(), failure.detail(), Optional.empty());
            }
            if (endOfInput) {
                if (textParser.hasPartialData()) {
                    return fail(
                            WireErrorCode.TRUNCATED,
                            "Truncated text frame at end of input",
                            Optional.empty());
                }
                return end();
            }
            return WireDecodeResult.NeedMore.INSTANCE;
        }

        FrameParseResult frameResult = binaryParser.feed(input);
        if (frameResult instanceof FrameParseResult.Frame frame) {
            byte[] body = frame.internalBody();
            if (body.length == 0) {
                return fail(
                        WireErrorCode.MALFORMED_FRAME,
                        "Binary Hub frame body must not be empty",
                        Optional.empty());
            }
            return decodeBody(body);
        }
        if (frameResult instanceof FrameParseResult.Failure failure) {
            return fail(failure.code(), failure.detail(), Optional.empty());
        }
        if (endOfInput) {
            if (binaryParser.hasPartialData()) {
                return fail(
                        WireErrorCode.TRUNCATED,
                        "Truncated binary frame at end of input",
                        Optional.empty());
            }
            return end();
        }
        return WireDecodeResult.NeedMore.INSTANCE;
    }

    /**
     * Wraps a validated unframed body in a bounded read-only {@link ByteBuffer} and delegates decoding to the active
     * {@link BodyCodec}.
     *
     * @param body validated unframed body bytes
     * @return decoded message, skipped future type, or terminal wire failure
     */
    private WireDecodeResult decodeBody(byte[] body) {
        ByteBuffer view = ByteBuffer.wrap(body).asReadOnlyBuffer();
        BodyReadResult readResult = bodyCodec.read(view);
        if (readResult == null) {
            return fail(WireErrorCode.MALFORMED_FRAME, "BodyCodec returned null result", Optional.empty());
        }
        if (readResult instanceof BodyReadResult.Decoded decoded) {
            if (decoded.message() instanceof WireMessage.Close) {
                end();
            }
            return new WireDecodeResult.Message(decoded.message());
        }
        if (readResult instanceof BodyReadResult.Skipped skipped) {
            return new WireDecodeResult.Skipped(skipped.type());
        }
        BodyReadResult.Failure failure = (BodyReadResult.Failure) readResult;
        return fail(failure.code(), failure.detail(), Optional.empty());
    }

    /**
     * Transitions the decoder into the terminal {@link State#ENDED} state and releases held buffers.
     *
     * @return {@link WireDecodeResult.End#INSTANCE}
     */
    private WireDecodeResult.End end() {
        state = State.ENDED;
        releaseParsers();
        return WireDecodeResult.End.INSTANCE;
    }

    /**
     * Transitions the decoder into the terminal {@link State#FAILED} state, releases held buffers, and returns a
     * {@link WireDecodeResult.Failure}.
     *
     * @param code typed wire error code
     * @param detail safe diagnostic detail
     * @param handshakeError optional wire handshake error message
     * @return terminal failure result
     */
    private WireDecodeResult.Failure fail(WireErrorCode code, String detail, Optional<String> handshakeError) {
        state = State.FAILED;
        releaseParsers();
        return new WireDecodeResult.Failure(code, detail, handshakeError);
    }

    /**
     * Releases all private framing storage held by either text or binary frame parsers.
     */
    private void releaseParsers() {
        if (textParser != null) {
            textParser.release();
        }
        if (binaryParser != null) {
            binaryParser.release();
        }
    }

    /**
     * Defensively copies an enum set into an unmodifiable set without requiring the input to be non-empty.
     *
     * @param source input set
     * @param enumClass enum element class
     * @param <E> enum type
     * @return unmodifiable defensive copy
     */
    private static <E extends Enum<E>> Set<E> copyEnumSet(Set<E> source, Class<E> enumClass) {
        EnumSet<E> copy = EnumSet.noneOf(enumClass);
        for (E element : source) {
            copy.add(Objects.requireNonNull(element, "set element"));
        }
        return Collections.unmodifiableSet(copy);
    }
}
