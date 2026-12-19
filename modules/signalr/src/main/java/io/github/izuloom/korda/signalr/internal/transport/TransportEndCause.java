package io.github.izuloom.korda.signalr.internal.transport;

/**
 * Categorized terminal reason reported by {@link TransportEngine} when ending a {@link TransportSession}.
 */
public enum TransportEndCause {

    /** Peer or DELETE endpoint initiated an orderly transport termination. */
    ORDERLY_CLOSE,

    /** Underlying physical connection was lost unexpectedly without eligible recovery. */
    PEER_LOST,

    /** An active physical outbound write exceeded the transport send deadline. */
    SEND_TIMEOUT,

    /** An unattached or detached connection exceeded its inactivity grace window. */
    INACTIVE_TIMEOUT,

    /** Inbound transport buffering or fragment framing could not be admitted within bounds. */
    READ_OVERFLOW,

    /** Credential expiration or implicit refresh policy rejection terminated the connection. */
    UNAUTHORIZED,

    /** The server initiated shutdown and terminated the logical connection. */
    SERVER_SHUTDOWN,

    /** An unexpected internal or transport adapter error terminated the connection. */
    INTERNAL_ERROR
}
