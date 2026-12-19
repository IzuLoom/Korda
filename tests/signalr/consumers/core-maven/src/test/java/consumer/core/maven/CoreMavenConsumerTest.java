package consumer.core.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * End-to-end Maven consumer verification for the packaged {@code io.github.izuloom.korda:signalr} artifact
 * on GA JDK 27 without Spring, Servlet, or Kotlin dependencies.
 */
final class CoreMavenConsumerTest {

    private static final String RS = "\u001e";

    /** Creates the core Maven consumer JUnit test instance. */
    CoreMavenConsumerTest() {}

    /**
     * Verifies GA JDK 27 identity, sealed artifact provenance and SHA-256 inside the run-private local
     * repository, classpath isolation from Spring/Servlet/Kotlin, and resolved dependency coordinates.
     *
     * @throws Exception if reading dependency reports or hashing the resolved JAR fails
     */
    @Test
    void verifiesJdk27ArtifactProvenanceIsolationAndDependencies() throws Exception {
        Runtime.Version version = Runtime.version();
        assertEquals(27, version.feature(), "Expected JDK feature 27");
        assertTrue(version.pre().isEmpty(), "Expected GA JDK 27 without pre-release tag");

        String expectedJava = System.getProperty("sr.expectedJava", "").trim();
        if (!expectedJava.isEmpty()) {
            String actualFull = System.getProperty("java.vendor") + " " + version;
            if (expectedJava.contains(" ")) {
                assertEquals(expectedJava, actualFull, "JDK vendor/version mismatch");
            } else {
                assertEquals(expectedJava, version.toString(), "JDK version mismatch");
            }
        }

        String srVersion = requireProperty("sr.version");
        String expectedCoreSha256 = requireProperty("sr.expectedCoreSha256").toLowerCase(Locale.ROOT);
        Path localRepo = Path.of(requireProperty("sr.localRepo")).toRealPath();

        Path coreJar = Path.of(SignalRServer.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toRealPath();
        assertTrue(coreJar.startsWith(localRepo), "Core JAR must resolve inside sr.localRepo: " + coreJar);
        assertEquals("signalr-" + srVersion + ".jar", coreJar.getFileName().toString());
        assertEquals(expectedCoreSha256, sha256Hex(coreJar), "Core JAR SHA-256 mismatch");

        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("org.springframework.web.servlet.DispatcherServlet"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("jakarta.servlet.Servlet"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("kotlin.Unit"));
        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("io.github.izuloom.korda.signalr.spring.SignalRMvcConfiguration"));

        String resolved = Files.readString(Path.of("target", "resolved-dependencies.txt"), StandardCharsets.UTF_8);
        assertTrue(
                resolved.contains("io.github.izuloom.korda:signalr:jar:" + srVersion + ":compile"),
                "Missing signalr compile dependency in:\n" + resolved);
        assertTrue(
                resolved.contains("tools.jackson.core:jackson-core:jar:3.1.8:runtime"),
                "Missing jackson-core 3.1.8 runtime dependency in:\n" + resolved);
        assertTrue(
                resolved.contains("org.msgpack:msgpack-core:jar:0.9.12:runtime"),
                "Missing msgpack-core 0.9.12 runtime dependency in:\n" + resolved);
        assertFalse(
                resolved.toLowerCase(Locale.ROOT).contains("spring-"),
                "Core consumer must not resolve any spring-* artifact:\n" + resolved);
        assertFalse(
                resolved.contains("org.springframework:"),
                "Core consumer must not resolve org.springframework:\n" + resolved);
    }

    /**
     * Drives a real {@link SignalRServer} using {@link CoreApiExamples} over an in-memory SPI bridge,
     * covering JSON Echo, Mirror duplex upload plus cancel, group announce, reverse client invocation,
     * unauthenticated/expired negotiate rejections, missing-scope invocation denial, cancellation callbacks,
     * MessagePack binary Echo, and clean server shutdown.
     *
     * @throws Exception if any protocol exchange or timeout fails
     */
    @Test
    void exercisesCoreApiExamplesOverJsonAndMessagePackSpiBridge() throws Exception {
        HubEndpoint rpcEndpoint = HubEndpoint.builder(
                        "/rpc",
                        new HubAccess() {
                            /**
                             * Admits only authenticated callers to the reverse-invocation test endpoint.
                             *
                             * @param path endpoint path
                             * @param id verified identity
                             * @return {@code true} when authenticated
                             */
                            @Override
                            public boolean allowConnection(String path, HubIdentity id) {
                                return id.authenticated();
                            }

                            /**
                             * Permits invocations only for callers carrying {@code scope=chat}.
                             *
                             * @param call active hub call
                             * @param target canonical target name
                             * @return {@code true} when scope includes {@code chat}
                             */
                            @Override
                            public boolean allowInvocation(HubCall call, String target) {
                                return call.identity().claims().getOrDefault("scope", List.of()).contains("chat");
                            }
                        })
                .method(
                        "RequestName",
                        args -> Boolean.TRUE,
                        HubCodecs.text(),
                        (call, ignored) -> CoreApiExamples.requestName(call))
                .build();

        ExecutorService appExecutor = new ThreadPoolExecutor(
                2,
                2,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "core-maven-app");
                    t.setDaemon(true);
                    return t;
                });
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "core-maven-sched");
            t.setDaemon(true);
            return t;
        });

        SignalRServer server = SignalRServer.create(
                List.of(CoreApiExamples.chat(), rpcEndpoint), ServerOptions.defaults(), appExecutor, scheduler);
        try {
            // 1. Denied unauthenticated negotiate (anonymous -> 403) and expired credential (401)
            MemoryHttpExchange anonNeg = negotiate(server, "/chat/negotiate", HubIdentity.anonymous());
            assertEquals(403, anonNeg.status(), "Anonymous caller must be denied admission");

            HubIdentity expiredId = new HubIdentity(
                    true,
                    "https://issuer.example",
                    "tenant-a",
                    "expired-user",
                    Optional.of("expired-user"),
                    Map.of("scope", List.of("chat")),
                    Optional.of(Instant.now().minusSeconds(60)));
            MemoryHttpExchange expiredNeg = negotiate(server, "/chat/negotiate", expiredId);
            assertEquals(401, expiredNeg.status(), "Expired credential must be rejected with 401");

            // 2. JSON WebSocket session on /chat: Echo, Mirror duplex stream + cancel, announce("ready")
            HubIdentity chatUser = new HubIdentity(
                    true,
                    "https://issuer.example",
                    "tenant-a",
                    "alice",
                    Optional.of("alice"),
                    Map.of("scope", List.of("chat")),
                    Optional.empty());
            MemoryHttpExchange okNeg = negotiate(server, "/chat/negotiate", chatUser);
            assertEquals(200, okNeg.status());
            String negBody = okNeg.bodyText();
            String connId = extractJsonString(negBody, "connectionId");
            String connToken = extractJsonString(negBody, "connectionToken");
            assertNotNull(connId, "Missing connectionId in negotiate response: " + negBody);
            assertNotNull(connToken, "Missing connectionToken in negotiate response: " + negBody);

            MemoryWsExchange chatWs = openWebSocket(server, "/chat", Map.of("id", List.of(connToken)), chatUser);
            chatWs.sendText("{\"protocol\":\"json\",\"version\":1}" + RS);
            assertEquals("{}" + RS, chatWs.awaitTextFrame());

            chatWs.sendText("{\"type\":1,\"invocationId\":\"e1\",\"target\":\"Echo\",\"arguments\":[\"hello-maven\"]}" + RS);
            String echoReply = chatWs.awaitTextFrame();
            assertTrue(echoReply.contains("\"type\":3"), "Expected Completion: " + echoReply);
            assertTrue(echoReply.contains("\"invocationId\":\"e1\""), "Expected invocationId e1: " + echoReply);
            assertTrue(echoReply.contains("\"result\":\"hello-maven\""), "Expected hello-maven result: " + echoReply);

            // Mirror duplex stream: send "a", "b", observe streamed items, then cancel
            chatWs.sendText(
                    "{\"type\":4,\"invocationId\":\"m1\",\"target\":\"Mirror\",\"arguments\":[],\"streamIds\":[\"u1\"]}"
                            + RS);
            chatWs.sendText("{\"type\":2,\"invocationId\":\"u1\",\"item\":\"a\"}" + RS);
            chatWs.sendText("{\"type\":2,\"invocationId\":\"u1\",\"item\":\"b\"}" + RS);

            List<String> mirrorItems = new ArrayList<>();
            while (mirrorItems.size() < 2) {
                String frame = chatWs.awaitTextFrame();
                if (frame.contains("\"type\":2") && frame.contains("\"invocationId\":\"m1\"")) {
                    mirrorItems.add(frame);
                }
            }
            assertTrue(mirrorItems.get(0).contains("\"item\":\"a\""), "First mirror item: " + mirrorItems.get(0));
            assertTrue(mirrorItems.get(1).contains("\"item\":\"b\""), "Second mirror item: " + mirrorItems.get(1));

            chatWs.sendText("{\"type\":5,\"invocationId\":\"m1\"}" + RS);
            String mirrorDone = chatWs.awaitTextFrame();
            assertTrue(
                    mirrorDone.contains("\"type\":3") && mirrorDone.contains("\"invocationId\":\"m1\""),
                    "Expected Mirror completion after cancel: " + mirrorDone);

            // CoreApiExamples.announce(server, connId) -> receives "Notice" with "ready"
            CoreApiExamples.announce(server, connId).toCompletableFuture().get(5, TimeUnit.SECONDS);
            String notice = chatWs.awaitTextFrame();
            assertTrue(notice.contains("\"target\":\"Notice\""), "Expected Notice target: " + notice);
            assertTrue(notice.contains("\"ready\""), "Expected ready payload: " + notice);
            chatWs.peerClose(1000, "done");

            // 3. RequestName reverse invocation -> answers "Name" with "Ada"
            MemoryWsExchange rpcWs = openWebSocket(server, "/rpc", Map.of(), chatUser);
            rpcWs.sendText("{\"protocol\":\"json\",\"version\":1}" + RS);
            assertEquals("{}" + RS, rpcWs.awaitTextFrame());

            rpcWs.sendText("{\"type\":1,\"invocationId\":\"r1\",\"target\":\"RequestName\",\"arguments\":[]}" + RS);
            String reverseInvoke = rpcWs.awaitTextFrame();
            assertTrue(reverseInvoke.contains("\"target\":\"Name\""), "Expected reverse Name call: " + reverseInvoke);
            String serverInvId = extractJsonString(reverseInvoke, "invocationId");
            assertNotNull(serverInvId, "Expected server invocationId in: " + reverseInvoke);

            rpcWs.sendText("{\"type\":3,\"invocationId\":\"" + serverInvId + "\",\"result\":\"Ada\"}" + RS);
            String rpcResult = rpcWs.awaitTextFrame();
            assertTrue(
                    rpcResult.contains("\"invocationId\":\"r1\"") && rpcResult.contains("\"result\":\"Ada\""),
                    "Expected RequestName result Ada: " + rpcResult);
            rpcWs.peerClose(1000, "done");

            // 4. Missing-scope "chat" invocation -> "Invocation denied."
            HubIdentity noScopeUser = new HubIdentity(
                    true,
                    "https://issuer.example",
                    "tenant-a",
                    "bob",
                    Optional.of("bob"),
                    Map.of("scope", List.of("read-only")),
                    Optional.empty());
            MemoryWsExchange deniedWs = openWebSocket(server, "/chat", Map.of(), noScopeUser);
            deniedWs.sendText("{\"protocol\":\"json\",\"version\":1}" + RS);
            assertEquals("{}" + RS, deniedWs.awaitTextFrame());

            deniedWs.sendText("{\"type\":1,\"invocationId\":\"d1\",\"target\":\"Echo\",\"arguments\":[\"nope\"]}" + RS);
            String deniedReply = deniedWs.awaitTextFrame();
            assertTrue(
                    deniedReply.contains("\"invocationId\":\"d1\"")
                            && deniedReply.contains("\"error\":\"Invocation denied.\""),
                    "Expected Invocation denied completion: " + deniedReply);
            deniedWs.peerClose(1000, "done");

            // 5. CancellationSource cancel callback verification
            AtomicInteger cancelCallbacks = new AtomicInteger();
            try (CancellationSource source = new CancellationSource()) {
                CancellationToken token = source.token();
                assertFalse(token.isCancelled());
                try (CancellationToken.Registration reg = token.onCancel(cancelCallbacks::incrementAndGet)) {
                    assertNotNull(reg);
                    assertTrue(source.cancel());
                    assertFalse(source.cancel());
                    assertTrue(token.isCancelled());
                    assertEquals(1, cancelCallbacks.get());
                }
            }

            // 6. MessagePack WebSocket handshake + binary Echo("pack-maven") proving transitive msgpack-core
            MemoryWsExchange mpWs = openWebSocket(server, "/chat", Map.of(), chatUser);
            mpWs.sendBinary(("{\"protocol\":\"messagepack\",\"version\":1}" + RS).getBytes(StandardCharsets.UTF_8));
            OutboundFrame hsFrame = mpWs.awaitFrame();
            assertEquals("{}" + RS, new String(hsFrame.payload(), StandardCharsets.UTF_8));

            mpWs.sendBinary(encodeMessagePackEcho("1", "pack-maven"));
            OutboundFrame mpReply = mpWs.awaitFrame();
            assertEquals(Format.BINARY, mpReply.format(), "MessagePack reply must use Format.BINARY");
            assertTrue(
                    new String(mpReply.payload(), StandardCharsets.ISO_8859_1).contains("pack-maven"),
                    "Expected MessagePack Echo result containing pack-maven");
            mpWs.peerClose(1000, "done");

            // 7. Clean server shutdown
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } finally {
            server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS);
            appExecutor.shutdownNow();
            scheduler.shutdownNow();
        }
    }

    /**
     * Executes an HTTP {@code POST} negotiation exchange against {@code server} and awaits completion.
     *
     * @param server active SignalR server
     * @param path negotiation path
     * @param identity verified caller identity
     * @return completed in-memory HTTP exchange
     * @throws Exception if the exchange fails or times out
     */
    private static MemoryHttpExchange negotiate(SignalRServer server, String path, HubIdentity identity)
            throws Exception {
        TransportRequest req = new TransportRequest(
                "POST",
                "HTTP/1.1",
                path,
                Map.of("negotiateversion", List.of("1")),
                Map.of(),
                true,
                false,
                identity);
        MemoryHttpExchange ex = new MemoryHttpExchange(req);
        server.handle(ex).toCompletableFuture().get(5, TimeUnit.SECONDS);
        return ex;
    }

    /**
     * Opens an upgraded in-memory WebSocket SPI exchange on {@code server} and asserts upgrade succeeded.
     *
     * @param server active SignalR server
     * @param path hub endpoint path
     * @param query request query map
     * @param identity verified caller identity
     * @return active in-memory WebSocket exchange
     */
    private static MemoryWsExchange openWebSocket(
            SignalRServer server, String path, Map<String, List<String>> query, HubIdentity identity) {
        TransportRequest req = new TransportRequest("GET", "HTTP/1.1", path, query, Map.of(), true, true, identity);
        MemoryWsExchange ws = new MemoryWsExchange(req);
        server.handle(ws);
        assertTrue(ws.upgraded(), "Expected WebSocket upgrade to be claimed synchronously");
        return ws;
    }

    /**
     * Encodes a length-prefixed SignalR MessagePack Invocation frame {@code [1, {}, invId, "Echo", [arg]]}
     * for short ASCII strings without compiling against {@code msgpack-core}.
     *
     * @param invId short ASCII invocation identifier
     * @param arg short ASCII string argument (at most 31 UTF-8 bytes)
     * @return VarInt length-prefixed MessagePack binary frame
     */
    private static byte[] encodeMessagePackEcho(String invId, String arg) {
        byte[] idBytes = invId.getBytes(StandardCharsets.UTF_8);
        byte[] argBytes = arg.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x95); // fixarray(5)
        body.write(0x01); // Invocation type = 1
        body.write(0x80); // empty headers map
        body.write(0xa0 | idBytes.length);
        body.writeBytes(idBytes);
        body.write(0xa4); // fixstr("Echo")
        body.writeBytes("Echo".getBytes(StandardCharsets.UTF_8));
        body.write(0x91); // fixarray(1)
        body.write(0xa0 | argBytes.length);
        body.writeBytes(argBytes);

        byte[] payload = body.toByteArray();
        byte[] framed = new byte[payload.length + 1];
        framed[0] = (byte) payload.length;
        System.arraycopy(payload, 0, framed, 1, payload.length);
        return framed;
    }

    /**
     * Reads a required non-blank system property forwarded by Maven Surefire.
     *
     * @param name property name
     * @return trimmed non-empty property value
     */
    private static String requireProperty(String name) {
        String value = System.getProperty(name, "").trim();
        assertFalse(value.isEmpty(), "Missing required system property: " + name);
        return value;
    }

    /**
     * Computes the lowercase hexadecimal SHA-256 digest of a file.
     *
     * @param file file path to hash
     * @return 64-character lowercase hex digest
     * @throws Exception if reading or hashing fails
     */
    private static String sha256Hex(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(Files.readAllBytes(file));
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Extracts a JSON string property value from a compact SignalR JSON object.
     *
     * @param json compact JSON payload
     * @param key property key
     * @return extracted value, or {@code null} when absent
     */
    private static String extractJsonString(String json, String key) {
        String marker = "\"" + key + "\":\"";
        int idx = json.indexOf(marker);
        if (idx < 0) {
            return null;
        }
        int start = idx + marker.length();
        int end = json.indexOf('"', start);
        return end < 0 ? null : json.substring(start, end);
    }

    /**
     * Captured outbound WebSocket message emitted by {@link SignalRServer} through {@link SocketWriter}.
     *
     * @param format WebSocket message format
     * @param payload copied message payload bytes
     */
    private record OutboundFrame(Format format, byte[] payload) {}

    /**
     * Minimal in-memory HTTP {@link Exchange} implementation for negotiation requests.
     */
    private static final class MemoryHttpExchange implements Exchange {

        private final TransportRequest request;
        private final CompletableFuture<Void> disconnected = new CompletableFuture<>();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private volatile int status;

        /**
         * Creates an in-memory HTTP exchange for the given snapshot.
         *
         * @param request immutable transport request snapshot
         */
        private MemoryHttpExchange(TransportRequest request) {
            this.request = request;
        }

        /**
         * Returns the captured HTTP status code.
         *
         * @return HTTP status code
         */
        private int status() {
            return status;
        }

        /**
         * Returns the captured UTF-8 HTTP response body.
         *
         * @return response body text
         */
        private String bodyText() {
            return body.toString(StandardCharsets.UTF_8);
        }

        /**
         * Returns the immutable request snapshot.
         *
         * @return request snapshot
         */
        @Override
        public TransportRequest request() {
            return request;
        }

        /**
         * Returns an empty read-only request body buffer.
         *
         * @param limit maximum permitted body size
         * @return completed stage holding an empty buffer
         */
        @Override
        public CompletionStage<ByteBuffer> readBody(int limit) {
            return CompletableFuture.completedFuture(ByteBuffer.allocate(0).asReadOnlyBuffer());
        }

        /** No-op read cancellation for empty in-memory requests. */
        @Override
        public void cancelRead() {}

        /**
         * Records the response status code.
         *
         * @param status HTTP status code
         * @param headers response headers
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> start(int status, Map<String, String> headers) {
            this.status = status;
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Copies remaining bytes into the in-memory response buffer without mutating {@code bytes}.
         *
         * @param bytes borrowed buffer slice
         * @param flush flush flag
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
            ByteBuffer view = bytes.asReadOnlyBuffer();
            byte[] chunk = new byte[view.remaining()];
            view.get(chunk);
            body.writeBytes(chunk);
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Rejects WebSocket upgrades on an HTTP-only test exchange.
         *
         * @param listener unused socket listener
         * @return failed completion stage
         */
        @Override
        public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException("HTTP-only exchange"));
        }

        /**
         * Returns the disconnection observation stage.
         *
         * @return disconnection stage
         */
        @Override
        public CompletionStage<Void> disconnected() {
            return disconnected;
        }

        /** Completes the disconnection stage to signal abort. */
        @Override
        public void abort() {
            disconnected.complete(null);
        }
    }

    /**
     * Minimal in-memory WebSocket {@link Exchange} and {@link SocketWriter} bridge for SPI testing.
     */
    private static final class MemoryWsExchange implements Exchange, SocketWriter {

        private final TransportRequest request;
        private final CompletableFuture<Void> disconnected = new CompletableFuture<>();
        private final LinkedBlockingQueue<OutboundFrame> outbound = new LinkedBlockingQueue<>();
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile SocketListener listener;

        /**
         * Creates an in-memory WebSocket exchange for {@code request}.
         *
         * @param request immutable WebSocket upgrade request snapshot
         */
        private MemoryWsExchange(TransportRequest request) {
            this.request = request;
        }

        /**
         * Reports whether {@link #upgrade(SocketListener)} was invoked.
         *
         * @return {@code true} after upgrade is claimed
         */
        private boolean upgraded() {
            return listener != null;
        }

        /**
         * Delivers a complete inbound UTF-8 text WebSocket message to the server listener.
         *
         * @param payload UTF-8 text message
         */
        private void sendText(String payload) {
            ByteBuffer buf = ByteBuffer.wrap(payload.getBytes(StandardCharsets.UTF_8)).asReadOnlyBuffer();
            listener.onFragment(Format.TEXT, buf, true);
        }

        /**
         * Delivers a complete inbound binary WebSocket message to the server listener.
         *
         * @param payload binary message bytes
         */
        private void sendBinary(byte[] payload) {
            ByteBuffer buf = ByteBuffer.wrap(payload.clone()).asReadOnlyBuffer();
            listener.onFragment(Format.BINARY, buf, true);
        }

        /**
         * Signals a peer-initiated normal WebSocket close to the server listener.
         *
         * @param code WebSocket close status code
         * @param reason public close reason
         */
        private void peerClose(int code, String reason) {
            if (closed.compareAndSet(false, true)) {
                listener.onClose(code, reason);
                disconnected.complete(null);
            }
        }

        /**
         * Awaits the next outbound server WebSocket frame within five seconds.
         *
         * @return captured outbound frame
         * @throws InterruptedException if interrupted while waiting
         */
        private OutboundFrame awaitFrame() throws InterruptedException {
            OutboundFrame frame = outbound.poll(5, TimeUnit.SECONDS);
            assertNotNull(frame, "Timed out waiting for outbound WebSocket frame");
            return frame;
        }

        /**
         * Awaits the next outbound server text frame and returns its UTF-8 string content.
         *
         * @return UTF-8 payload of the outbound text frame
         * @throws InterruptedException if interrupted while waiting
         */
        private String awaitTextFrame() throws InterruptedException {
            OutboundFrame frame = awaitFrame();
            assertEquals(Format.TEXT, frame.format(), "Expected TEXT WebSocket frame");
            return new String(frame.payload(), StandardCharsets.UTF_8);
        }

        /**
         * Returns the immutable WebSocket upgrade request snapshot.
         *
         * @return request snapshot
         */
        @Override
        public TransportRequest request() {
            return request;
        }

        /**
         * Fails body reads on a WebSocket upgrade exchange.
         *
         * @param limit ignored body limit
         * @return failed stage
         */
        @Override
        public CompletionStage<ByteBuffer> readBody(int limit) {
            return CompletableFuture.failedFuture(new IllegalStateException("WebSocket exchange has no HTTP body"));
        }

        /** No-op read cancellation on a WebSocket exchange. */
        @Override
        public void cancelRead() {}

        /**
         * Records a pre-upgrade HTTP refusal if the server rejects the WebSocket upgrade.
         *
         * @param status HTTP status code
         * @param headers response headers
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> start(int status, Map<String, String> headers) {
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Accepts pre-upgrade HTTP refusal body writes as a no-op.
         *
         * @param bytes borrowed buffer
         * @param flush flush flag
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Claims the WebSocket upgrade synchronously and delivers {@link SocketListener#onOpen(SocketWriter)}.
         *
         * @param listener non-null server listener
         * @return completed stage yielding this writer
         */
        @Override
        public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
            this.listener = listener;
            listener.onOpen(this);
            return CompletableFuture.completedFuture(this);
        }

        /**
         * Returns the disconnection observation stage.
         *
         * @return disconnection stage
         */
        @Override
        public CompletionStage<Void> disconnected() {
            return disconnected;
        }

        /** Aborts this WebSocket exchange and marks it closed. */
        @Override
        public void abort() {
            closed.set(true);
            disconnected.complete(null);
        }

        /**
         * Copies and enqueues one outbound server WebSocket message without mutating {@code bytes}.
         *
         * @param format payload format
         * @param bytes borrowed buffer slice
         * @return completed stage, or failed stage after closure
         */
        @Override
        public CompletionStage<Void> send(Format format, ByteBuffer bytes) {
            if (closed.get()) {
                return CompletableFuture.failedFuture(new IOException("Socket closed"));
            }
            ByteBuffer view = bytes.asReadOnlyBuffer();
            byte[] copy = new byte[view.remaining()];
            view.get(copy);
            outbound.add(new OutboundFrame(format, copy));
            return CompletableFuture.completedFuture(null);
        }

        /**
         * Closes the outbound writer idempotently and completes the disconnection stage.
         *
         * @param code WebSocket close status code
         * @param reason public close reason
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> close(int code, String reason) {
            closed.set(true);
            disconnected.complete(null);
            return CompletableFuture.completedFuture(null);
        }
    }
}
