package io.github.izuloom.korda.signalr.spi;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/**
 * Host-implemented HTTP and WebSocket transport exchange bridge supplied to {@link io.github.izuloom.korda.signalr.SignalRServer#handle(Exchange)}.
 */
public interface Exchange {

    /**
     * Returns the single immutable request snapshot for this exchange.
     *
     * @return non-null request snapshot
     */
    TransportRequest request();

    /**
     * Reads the complete HTTP request body up to {@code limit} octets.
     *
     * @param limit positive maximum number of octets accepted for the complete body
     * @return completion stage yielding a read-only buffer at position zero, failing with {@link BodyTooLargeException}
     *         if over limit or {@link java.util.concurrent.CancellationException} if cancelled
     */
    CompletionStage<ByteBuffer> readBody(int limit);

    /**
     * Thread-safely, idempotently, and synchronously invalidates input reading while leaving output writable.
     */
    void cancelRead();

    /**
     * Starts the HTTP response once with the given status code and headers.
     *
     * @param status HTTP status code
     * @param headers immutable response headers
     * @return completion stage completing once response headers are accepted
     */
    CompletionStage<Void> start(int status, Map<String, String> headers);

    /**
     * Writes an ordered chunk to the HTTP response body, flushing when {@code flush} is {@code true}.
     *
     * @param bytes borrowed buffer range to write without mutating its contents
     * @param flush {@code true} to flush the underlying response stream even when {@code bytes} has zero remaining bytes
     * @return completion stage completing after container acceptance and requested flush
     */
    CompletionStage<Void> write(ByteBuffer bytes, boolean flush);

    /**
     * Synchronously initiates a WebSocket upgrade attaching {@code listener} to the upgraded physical socket.
     *
     * @param listener non-null server socket listener
     * @return completion stage yielding the active {@link SocketWriter} once open
     */
    CompletionStage<SocketWriter> upgrade(SocketListener listener);

    /**
     * Returns a stage completing normally when peer disconnection or abort is detected.
     *
     * @return completion stage observing transport disconnection
     */
    CompletionStage<Void> disconnected();

    /**
     * Idempotently aborts this exchange, failing pending operations and releasing transport resources.
     */
    void abort();
}
