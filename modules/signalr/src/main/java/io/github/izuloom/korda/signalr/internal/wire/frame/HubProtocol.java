package io.github.izuloom.korda.signalr.internal.wire.frame;

import io.github.izuloom.korda.signalr.spi.Format;
import java.util.Optional;

/**
 * Supported SignalR Hub wire protocols and their canonical metadata.
 */
public enum HubProtocol {
    /** UTF-8 JSON Hub protocol carried over the text transfer format. */
    JSON("json", Format.TEXT),
    /** Length-prefixed MessagePack Hub protocol carried over the binary transfer format. */
    MESSAGEPACK("messagepack", Format.BINARY);

    private final String wireName;
    private final Format transferFormat;

    /**
     * Creates a Hub protocol descriptor with its canonical wire name and required transfer format.
     *
     * @param wireName lowercase canonical protocol name advertised during handshake
     * @param transferFormat transport transfer format required for this protocol
     */
    HubProtocol(String wireName, Format transferFormat) {
        this.wireName = wireName;
        this.transferFormat = transferFormat;
    }

    /**
     * Returns the canonical lowercase wire name for this protocol.
     *
     * @return canonical lowercase protocol name
     */
    public String wireName() {
        return wireName;
    }

    /**
     * Returns the transport transfer format required by this protocol.
     *
     * @return required transfer format
     */
    public Format transferFormat() {
        return transferFormat;
    }

    /**
     * Resolves a submitted protocol name using ASCII case-insensitive comparison.
     *
     * @param name submitted protocol name from a handshake request
     * @return matching protocol if recognized, or empty otherwise
     */
    public static Optional<HubProtocol> resolve(String name) {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
