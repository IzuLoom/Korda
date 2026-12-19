package io.github.izuloom.korda.signalr;

/**
 * Server-created runtime exception categorizing asynchronous SignalR operation failures without leaking sensitive details.
 */
public final class HubFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Stable server-side failure categories surfaced through {@link HubFailure#code()}.
     */
    public enum Code {
        /** Invalid input, unknown target, invocation mode mismatch, or duplicate identifier. */
        INVALID_ARGUMENT,
        /** Connection, invocation, or refresh authorization was denied. */
        UNAUTHORIZED,
        /** Target connection was absent or not yet eligible for reverse invocation. */
        NOT_CONNECTED,
        /** Session or server terminated before the operation completed. */
        DISCONNECTED,
        /** Operation or connection idle deadline elapsed. */
        TIMEOUT,
        /** Operation was explicitly cancelled. */
        CANCELLED,
        /** Capacity bound or executor admission limit was exceeded. */
        OVERLOADED,
        /** Fatal wire framing or protocol invariant violation occurred. */
        PROTOCOL,
        /** Peer reported a sanitized client-side error. */
        CLIENT_ERROR,
        /** Argument, upload item, or result codec binding failed. */
        BINDING,
        /** Unexpected internal server or application failure occurred. */
        INTERNAL
    }

    private final Code code;

    /**
     * Creates a server-owned failure instance with the specified category and sanitized summary.
     *
     * @param code non-null failure code
     * @param safeSummary non-null safe single-line diagnostic summary
     */
    private HubFailure(Code code, String safeSummary) {
        super(safeSummary);
        this.code = code;
    }

    /**
     * Package-private factory supplied to internal runtime components via a method reference.
     *
     * @param code non-null failure code
     * @param safeSummary non-null safe single-line diagnostic summary
     * @return new hub failure instance
     */
    static HubFailure create(Code code, String safeSummary) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns the categorized failure code for this exception.
     *
     * @return non-null failure code
     */
    public Code code() {
        return code;
    }
}
