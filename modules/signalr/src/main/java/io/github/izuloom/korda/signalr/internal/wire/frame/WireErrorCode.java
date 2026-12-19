package io.github.izuloom.korda.signalr.internal.wire.frame;

/**
 * Typed protocol and framing error classifications produced by the SignalR wire layer.
 */
public enum WireErrorCode {
    /** Handshake JSON payload was structurally malformed, missing required members, or ambiguous. */
    MALFORMED_HANDSHAKE,
    /** Requested Hub protocol name was unknown or disabled on the endpoint. */
    UNSUPPORTED_PROTOCOL,
    /** Requested Hub protocol version was outside the supported range of 1 and 2. */
    UNSUPPORTED_VERSION,
    /** Negotiated protocol transfer format is not supported by the active transport. */
    TRANSFER_FORMAT_MISMATCH,
    /** Handshake did not complete before the monotonic connection handshake deadline expired. */
    HANDSHAKE_TIMEOUT,
    /** Framed handshake, inbound message, or outbound message exceeded the configured byte ceiling. */
    FRAME_TOO_LARGE,
    /** Input ended before a handshake or framed Hub record completed. */
    TRUNCATED,
    /** Text payload contained invalid UTF-8 byte sequences or a prohibited byte order mark. */
    INVALID_UTF8,
    /** Binary length prefix used redundant groups, overflowed 31 bits, or exceeded five bytes. */
    INVALID_VARINT,
    /** Frame body violated envelope or structural framing rules. */
    MALFORMED_FRAME,
    /** Container nesting exceeded the maximum permitted depth of 64. */
    DEPTH_EXCEEDED,
    /** Numeric token length, decimal scale, or value budget exceeded configured limits. */
    VALUE_LIMIT_EXCEEDED,
    /** Outbound payload could not be serialized into a valid bounded wire frame. */
    SERIALIZATION_FAILED
}
