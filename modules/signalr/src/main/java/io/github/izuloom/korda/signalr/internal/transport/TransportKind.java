package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.spi.Format;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * SignalR HTTP transport kinds negotiated or directly upgraded by {@link TransportEngine}.
 */
public enum TransportKind {

    /** Full-duplex WebSockets transport supporting text and binary transfer formats. */
    WEBSOCKETS("WebSockets", EnumSet.of(Format.TEXT, Format.BINARY), false),

    /** Half-duplex Server-Sent Events transport supporting text transfer format only. */
    SERVER_SENT_EVENTS("ServerSentEvents", EnumSet.of(Format.TEXT), false),

    /** Half-duplex Long Polling transport with inherent keep-alive supporting text and binary formats. */
    LONG_POLLING("LongPolling", EnumSet.of(Format.TEXT, Format.BINARY), true);

    private final String wireName;
    private final Set<Format> supportedFormats;
    private final boolean inherentKeepAlive;

    /**
     * Constructs a transport kind descriptor with its wire protocol name, supported formats, and keep-alive property.
     *
     * @param wireName exact ASP.NET Core SignalR negotiation transport name
     * @param supportedFormats non-empty set of transfer formats accepted by this transport
     * @param inherentKeepAlive {@code true} if the transport provides inherent keep-alive and suppresses hub pings
     */
    TransportKind(String wireName, EnumSet<Format> supportedFormats, boolean inherentKeepAlive) {
        this.wireName = wireName;
        this.supportedFormats = Collections.unmodifiableSet(supportedFormats);
        this.inherentKeepAlive = inherentKeepAlive;
    }

    /**
     * Returns the immutable set of transfer formats supported by this transport.
     *
     * @return immutable set of supported {@link Format} values
     */
    public Set<Format> supportedFormats() {
        return supportedFormats;
    }

    /**
     * Returns whether this transport provides inherent keep-alive semantics.
     *
     * @return {@code true} for {@link #LONG_POLLING}, {@code false} otherwise
     */
    public boolean hasInherentKeepAlive() {
        return inherentKeepAlive;
    }

    /**
     * Returns the exact SignalR wire negotiation name for this transport.
     *
     * @return wire name ({@code "WebSockets"}, {@code "ServerSentEvents"}, or {@code "LongPolling"})
     */
    public String wireName() {
        return wireName;
    }
}
