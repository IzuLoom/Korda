package io.github.izuloom.korda.signalr.spi;

/**
 * Runtime exception signalled by {@link Exchange#readBody(int)} when a request body exceeds the configured byte limit.
 */
public final class BodyTooLargeException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Constructs a new exception indicating the HTTP request body exceeded the allowed limit.
     */
    public BodyTooLargeException() {
        super("Request body exceeded configured limit.");
    }
}
