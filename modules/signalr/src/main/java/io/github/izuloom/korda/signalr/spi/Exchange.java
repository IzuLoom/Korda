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
     * Reads the complete HTTP request body once, before output starts. The host checks the entire
     * length before exposing bytes. An empty body returns an empty buffer. I/O errors fail the stage.
     *
     * @param limit positive maximum number of octets accepted for the complete body
     * @return completion stage yielding a read-only buffer at position zero, failing with {@link BodyTooLargeException}
     *         if over limit or {@link java.util.concurrent.CancellationException} if cancelled
     * @throws IllegalArgumentException if the limit is not positive
     * @throws IllegalStateException if a read, response or upgrade has already started
     */
    CompletionStage<ByteBuffer> readBody(int limit);

    /**
     * Retires the input synchronously and leaves output writable. Safe to call repeatedly from any thread.
     * If cancellation wins, fail a pending or later read with {@link java.util.concurrent.CancellationException},
     * release buffered data and ignore late input. A previously delivered result stays terminal.
     * A continuation may run before this method returns.
     */
    void cancelRead();

    /**
     * Starts the HTTP response once with the given status code and headers. For a refused WebSocket
     * upgrade, claim the response on the request thread before the server returns from handle.
     *
     * @param status HTTP status code
     * @param headers immutable response headers
     * @return completion stage completing once response headers are accepted
     */
    CompletionStage<Void> start(int status, Map<String, String> headers);

    /**
     * Writes an ordered chunk after the response starts. The caller chains writes with at most one
     * outstanding operation. The host borrows only the remaining bytes until completion and leaves
     * the position unchanged. A flush applies even to an empty buffer.
     *
     * @param bytes borrowed buffer range to write without mutating its contents
     * @param flush {@code true} to flush the underlying response stream even when {@code bytes} has zero remaining bytes
     * @return completion stage completing after container acceptance and requested flush
     */
    CompletionStage<Void> write(ByteBuffer bytes, boolean flush);

    /**
     * Claims the WebSocket upgrade on the original request thread, excluding further HTTP operations.
     * Call {@link SocketListener#onOpen(SocketWriter)} exactly once on success, possibly reentrantly.
     * Report a failure before opening through the returned stage and a later failure through the listener.
     *
     * @param listener non-null server socket listener
     * @return completion stage yielding the same writer delivered to the listener
     */
    CompletionStage<SocketWriter> upgrade(SocketListener listener);

    /**
     * Returns a stage completing normally when peer disconnection or abort is detected.
     * Unregister observers when the exchange completes cleanly.
     *
     * @return completion stage observing transport disconnection
     */
    CompletionStage<Void> disconnected();

    /**
     * Idempotently aborts this exchange, failing pending operations and releasing transport resources.
     */
    void abort();
}
