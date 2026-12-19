package io.github.izuloom.korda.signalr;

import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import java.time.Duration;
import java.util.Objects;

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

    private static final ServerOptions DEFAULTS = new ServerOptions(
            Duration.ofSeconds(15),
            Duration.ofSeconds(15),
            Duration.ofSeconds(30),
            32_768,
            1,
            10,
            100_000);

    /**
     * Validates nullability of all durations first, then enforces exact SR-API timing and capacity bounds.
     *
     * @throws NullPointerException if any duration component is null
     * @throws IllegalArgumentException if any duration or integer option is outside its permitted range
     */
    public ServerOptions {
        Objects.requireNonNull(handshakeTimeout, "handshakeTimeout");
        Objects.requireNonNull(keepAliveInterval, "keepAliveInterval");
        Objects.requireNonNull(clientTimeout, "clientTimeout");

        ValueChecks.requireIntegralMillis(handshakeTimeout, "handshakeTimeout");
        long keepAliveMs = ValueChecks.requireIntegralMillis(keepAliveInterval, "keepAliveInterval");
        long clientTimeoutMs = ValueChecks.requireIntegralMillis(clientTimeout, "clientTimeout");
        if (clientTimeoutMs < 2L * keepAliveMs) {
            throw new IllegalArgumentException("clientTimeout must be at least twice keepAliveInterval");
        }
        ValueChecks.requireRange(maximumReceiveMessageBytes, 1, 1_048_576, "maximumReceiveMessageBytes");
        ValueChecks.requireRange(maximumParallelInvocationsPerClient, 1, 64, "maximumParallelInvocationsPerClient");
        ValueChecks.requireRange(streamBufferCapacity, 1, 1_024, "streamBufferCapacity");
        ValueChecks.requireRange(statefulReconnectBufferBytes, 1, 16_777_216, "statefulReconnectBufferBytes");
    }

    /**
     * Returns a reusable immutable configuration with a 15-second handshake timeout, a 15-second keep-alive
     * interval and a 30-second client timeout. Defaults allow 32,768 bytes per received frame, one ordinary
     * invocation per client, ten items per upload and 100,000 bytes for stateful reconnect.
     *
     * @return default server options
     */
    public static ServerOptions defaults() {
        return DEFAULTS;
    }
}
