package io.github.izuloom.korda.signalr.internal.transport;

/**
 * Point-in-time diagnostic counters exposing {@link TransportEngine} resource ownership without leaking secrets.
 *
 * @param activeReservations number of negotiated connections awaiting initial transport attachment
 * @param attachedConnections number of currently attached logical connections
 * @param detachedConnections number of stateful WebSocket connections awaiting replacement within grace timeout
 * @param drainingPolls number of retired Long Polling connections retaining a final unread response batch
 * @param permitsInUse total server capacity permits currently held across all connection states
 * @param activeBodyReaders number of POST upload exchanges currently reading request bodies
 * @param queuedOutboundBytes total outbound bytes currently buffered or in-flight across connections
 * @param scheduledTimers number of active transport timers scheduled by the engine
 */
public record TransportSnapshot(
        int activeReservations,
        int attachedConnections,
        int detachedConnections,
        int drainingPolls,
        int permitsInUse,
        int activeBodyReaders,
        long queuedOutboundBytes,
        int scheduledTimers) {}
