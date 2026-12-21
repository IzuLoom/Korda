package io.github.izuloom.korda.signalr.spi;

/**
 * WebSocket message payload transfer format across the host transport SPI.
 */
public enum Format {
    /** UTF-8 encoded text frame payload. */
    TEXT,
    /** Raw binary frame payload. */
    BINARY
}
