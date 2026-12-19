package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;

/**
 * Factory port implemented by the hub runtime to construct one {@link TransportSession} per activated logical
 * connection.
 */
public interface SessionFactory {

    /**
     * Opens a new logical hub session bound to the activated transport connection. No application lifecycle callback
     * is invoked until the wire handshake completes.
     *
     * @param endpoint immutable registered endpoint descriptor
     * @param initialIdentity host-verified initial caller identity
     * @param connectionId server-generated public connection identifier
     * @param initialEpoch initial physical transport epoch
     * @param transportKind permanently bound transport kind
     * @param statefulReconnectNegotiated {@code true} if stateful reconnect was negotiated for this connection
     * @param initialWriter initial outbound transport writer
     * @param callbacks transport callbacks owned by the engine
     * @return newly created logical transport session
     */
    TransportSession open(
            EndpointDescriptor endpoint,
            HubIdentity initialIdentity,
            String connectionId,
            long initialEpoch,
            TransportKind transportKind,
            boolean statefulReconnectNegotiated,
            TransportOutput initialWriter,
            SessionCallbacks callbacks);
}
