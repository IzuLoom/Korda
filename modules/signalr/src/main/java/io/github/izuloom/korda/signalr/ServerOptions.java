package io.github.izuloom.korda.signalr;

import java.time.Duration;

/**
 * Immutable validated timing and capacity options for a {@link SignalRServer}.
 *
 * @param handshakeTimeout maximum time to complete the Hub handshake, integral 1 to 86,400,000 ms
 * @param keepAliveInterval interval between idle Hub pings, integral 1 to 86,400,000 ms
 * @param clientTimeout idle client timeout after initial ping, integral 1 to 86,400,000 ms and at least twice {@code keepAliveInterval}
 * @param maximumReceiveMessageBytes maximum inbound framed message size, 1 to 1,048,576 bytes
 * @param maximumParallelInvocationsPerClient maximum concurrent ordinary calls per connection, 1 to 64
 * @param streamBufferCapacity maximum buffered items per client upload stream, 1 to 1,024
 * @param statefulReconnectBufferBytes maximum retained bytes for negotiated stateful reconnect, 1 to 16,777,216 bytes
 */
public record ServerOptions(
        Duration handshakeTimeout,
        Duration keepAliveInterval,
        Duration clientTimeout,
        int maximumReceiveMessageBytes,
        int maximumParallelInvocationsPerClient,
        int streamBufferCapacity,
        int statefulReconnectBufferBytes) {

    /**
     * Returns the default ASP.NET Core compatible server options.
     *
     * @return default server options
     */
    public static ServerOptions defaults() {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
