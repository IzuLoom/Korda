package io.github.izuloom.korda.signalr.internal.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.binding.EndpointCatalog;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Initial table-driven contract tests covering Seam A declarations and SR-HTTP status/header rows.
 */
final class TransportStatusTableTest {

    /**
     * Verifies Seam A {@link TransportKind} wire names, supported transfer formats, and inherent keep-alive properties.
     */
    @Test
    void transportKindPropertiesMatchSpec() {
        assertEquals("WebSockets", TransportKind.WEBSOCKETS.wireName());
        assertEquals(Set.of(Format.TEXT, Format.BINARY), TransportKind.WEBSOCKETS.supportedFormats());
        assertFalse(TransportKind.WEBSOCKETS.hasInherentKeepAlive());

        assertEquals("ServerSentEvents", TransportKind.SERVER_SENT_EVENTS.wireName());
        assertEquals(Set.of(Format.TEXT), TransportKind.SERVER_SENT_EVENTS.supportedFormats());
        assertFalse(TransportKind.SERVER_SENT_EVENTS.hasInherentKeepAlive());

        assertEquals("LongPolling", TransportKind.LONG_POLLING.wireName());
        assertEquals(Set.of(Format.TEXT, Format.BINARY), TransportKind.LONG_POLLING.supportedFormats());
        assertTrue(TransportKind.LONG_POLLING.hasInherentKeepAlive());
    }

    /**
     * Verifies baseline HTTP routing, method rejection, missing identifier, and disabled refresh status/body rows.
     *
     * @param method HTTP request method
     * @param path canonical request path
     * @param expectedStatus expected HTTP response status code
     * @param expectedBody expected UTF-8 response body text
     * @throws Exception if awaiting the exchange stage fails
     */
    @ParameterizedTest
    @CsvSource({
        "GET,/unknown,404,''",
        "GET,/chat/negotiate,405,''",
        "PUT,/chat,405,''",
        "GET,/chat,400,Connection ID required",
        "POST,/chat,400,Connection ID required",
        "DELETE,/chat,400,Connection ID required",
        "POST,/chat/refresh,404,'{\"error\":\"refresh_disabled\"}'",
        "GET,/chat/refresh,404,''"
    })
    void routeAndErrorTableMatchesContract(String method, String path, int expectedStatus, String expectedBody)
            throws Exception {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            EndpointDescriptor endpoint = new EndpointDescriptor(
                    "/chat",
                    allowAllAccess(),
                    ValueChecks.noOpLifecycle(),
                    false,
                    false,
                    false,
                    Map.of());
            TransportEngine engine = new TransportEngine(
                    new EndpointCatalog(List.of(endpoint)),
                    ServerOptions.defaults(),
                    unusedSessionFactory(),
                    Runnable::run,
                    scheduler,
                    unusedFailureFactory(),
                    () -> 0L,
                    () -> Instant.parse("2026-01-01T00:00:00Z"),
                    bytes -> {});

            TransportRequest request = new TransportRequest(
                    method, "HTTP/1.1", path, Map.of(), Map.of(), true, false, HubIdentity.anonymous());
            RecordingExchange exchange = new RecordingExchange(request);
            engine.handle(exchange).toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertEquals(expectedStatus, exchange.status());
            assertEquals(expectedBody, exchange.bodyUtf8());
            assertEquals(0, engine.snapshot().permitsInUse());
        } finally {
            scheduler.shutdownNow();
        }
    }

    /**
     * Creates a permissive {@link HubAccess} policy for routing table assertions.
     *
     * @return permissive access policy
     */
    private static HubAccess allowAllAccess() {
        return new HubAccess() {
            /**
             * Allows every connection attempt.
             *
             * @param path registered hub path
             * @param identity verified identity
             * @return {@code true}
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return true;
            }

            /**
             * Allows every invocation attempt.
             *
             * @param call hub call context
             * @param target canonical target name
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }
        };
    }

    /**
     * Returns a session factory that fails if unexpectedly invoked by pre-activation routes.
     *
     * @return strict session factory
     */
    private static SessionFactory unusedSessionFactory() {
        return (endpoint, identity, connectionId, initialEpoch, transportKind, stateful, writer, callbacks) -> {
            throw new AssertionError("SessionFactory must not be called for rejected routes");
        };
    }

    /**
     * Returns a failure factory that throws if unexpectedly called before error construction is needed.
     *
     * @return strict failure factory
     */
    private static FailureFactory unusedFailureFactory() {
        return (code, summary) -> {
            throw new AssertionError("FailureFactory unexpectedly invoked: " + code);
        };
    }

    /**
     * Minimal recording {@link Exchange} capturing response status, headers, and UTF-8 body bytes.
     */
    private static final class RecordingExchange implements Exchange {

        private final TransportRequest request;
        private final CompletableFuture<Void> disconnected = new CompletableFuture<>();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private final AtomicInteger status = new AtomicInteger(-1);
        private final AtomicBoolean aborted = new AtomicBoolean();

        /**
         * Creates a recording exchange for the given request snapshot.
         *
         * @param request immutable transport request
         */
        private RecordingExchange(TransportRequest request) {
            this.request = request;
        }

        /**
         * Returns the immutable request snapshot.
         *
         * @return transport request
         */
        @Override
        public TransportRequest request() {
            return request;
        }

        /**
         * Returns an empty request body buffer.
         *
         * @param limit body octet limit
         * @return completed empty buffer stage
         */
        @Override
        public CompletionStage<ByteBuffer> readBody(int limit) {
            return CompletableFuture.completedStage(ByteBuffer.allocate(0).asReadOnlyBuffer());
        }

        /**
         * Marks input read cancellation without affecting response output.
         */
        @Override
        public void cancelRead() {}

        /**
         * Records the HTTP response status and headers.
         *
         * @param code HTTP status code
         * @param headers immutable response headers
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> start(int code, Map<String, String> headers) {
            status.set(code);
            return CompletableFuture.completedStage(null);
        }

        /**
         * Appends remaining bytes from {@code bytes} without mutating buffer position.
         *
         * @param bytes borrowed buffer slice
         * @param flush flush flag
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
            ByteBuffer dup = bytes.duplicate();
            byte[] copy = new byte[dup.remaining()];
            dup.get(copy);
            body.writeBytes(copy);
            return CompletableFuture.completedStage(null);
        }

        /**
         * Rejects unexpected WebSocket upgrade calls in plain HTTP table rows.
         *
         * @param listener socket listener
         * @return failed stage
         */
        @Override
        public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
            return CompletableFuture.failedStage(new AssertionError("Unexpected WebSocket upgrade"));
        }

        /**
         * Returns the disconnect observation stage.
         *
         * @return disconnect stage
         */
        @Override
        public CompletionStage<Void> disconnected() {
            return disconnected;
        }

        /**
         * Marks this exchange aborted and completes the disconnect stage.
         */
        @Override
        public void abort() {
            aborted.set(true);
            disconnected.complete(null);
        }

        /**
         * Returns the recorded HTTP response status code.
         *
         * @return recorded status code, or {@code -1} if not started
         */
        private int status() {
            return status.get();
        }

        /**
         * Returns the recorded response body decoded as UTF-8.
         *
         * @return UTF-8 response body
         */
        private String bodyUtf8() {
            return body.toString(StandardCharsets.UTF_8);
        }
    }
}
