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
        if (name == null) {
            return Optional.empty();
        }
        if (equalsAsciiIgnoreCase(name, JSON.wireName)) {
            return Optional.of(JSON);
        }
        if (equalsAsciiIgnoreCase(name, MESSAGEPACK.wireName)) {
            return Optional.of(MESSAGEPACK);
        }
        return Optional.empty();
    }

    /**
     * Compares a candidate string against a lowercase ASCII literal without locale-dependent case folding.
     *
     * @param candidate submitted string to compare
     * @param lowerAscii lowercase ASCII canonical target
     * @return {@code true} if {@code candidate} matches {@code lowerAscii} under ASCII case folding
     */
    private static boolean equalsAsciiIgnoreCase(String candidate, String lowerAscii) {
        int len = lowerAscii.length();
        if (candidate.length() != len) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char c = candidate.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + ('a' - 'A'));
            }
            if (c != lowerAscii.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
