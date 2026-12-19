package consumer.adapter.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.SignalRAutoConfiguration;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Standalone Gradle Spring Boot 4.2.0 consumer verification suite for
 * {@code io.github.izuloom.korda:signalr-spring} confirming transitive {@code signalr} resolution,
 * GA JDK 27 identity, sealed JAR provenance, Boot auto-configuration activation, live JSON and
 * MessagePack WebSocket invocations, authorization/origin denials, and clean port shutdown.
 */
public final class AdapterGradleConsumerTest {
    /** Pattern extracting {@code connectionToken} from a SignalR negotiate JSON payload. */
    private static final Pattern CONNECTION_TOKEN_PATTERN = Pattern.compile("\"connectionToken\":\"([^\"]+)\"");
    /** Allowed browser origin configured in {@link BootConsumerApp}. */
    private static final String ALLOWED_ORIGIN = "https://allowed.example";
    /** ASCII record separator byte terminating SignalR JSON handshake and hub frames. */
    private static final byte RECORD_SEPARATOR = 0x1E;

    /** Creates the standalone adapter Gradle consumer test instance. */
    public AdapterGradleConsumerTest() {}

    /**
     * Verifies GA JDK 27 identity, sealed JAR origins and SHA-256 digests for both
     * {@link SignalRAutoConfiguration} and {@link SignalRServer}, and absence of {@code kotlin.Unit}.
     *
     * @throws Exception if JAR provenance inspection fails
     */
    @Test
    void verifiesGaJdk27SealedAdapterAndCoreOriginsAndKotlinAbsence() throws Exception {
        Runtime.Version version = Runtime.version();
        assertEquals(27, version.feature(), "Consumer tests must run on JDK 27");
        assertTrue(version.pre().isEmpty(), "Early-access JDK builds are forbidden: " + version);
        String runtimeVer = System.getProperty("java.runtime.version", version.toString());
        String lower = runtimeVer.toLowerCase(Locale.ROOT);
        assertFalse(lower.contains("-ea") || lower.contains("+ea") || lower.endsWith("ea"),
            "Rejected EA runtime version: " + runtimeVer);
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            assertFalse(arg.contains("--enable-preview"), "--enable-preview is forbidden");
        }
        String expectedJava = System.getProperty("sr.expectedJava");
        if (expectedJava != null && !expectedJava.isBlank()) {
            String actualJava = System.getProperty("java.vendor", "") + " " + runtimeVer;
            assertEquals(expectedJava, actualJava, "Runtime JDK identity must match sealed manifest");
        }

        Path coreJar = resolveSealedJar(SignalRServer.class, "signalr");
        Path springJar = resolveSealedJar(SignalRAutoConfiguration.class, "signalr-spring");
        assertNotEquals(coreJar, springJar, "signalr and signalr-spring must load from distinct JARs");

        String expectedVersion = System.getProperty("sr.version");
        if (expectedVersion != null && !expectedVersion.isBlank()) {
            assertEquals("signalr-" + expectedVersion + ".jar", coreJar.getFileName().toString());
            assertEquals("signalr-spring-" + expectedVersion + ".jar", springJar.getFileName().toString());
        }

        String repoProp = System.getProperty("sr.repo");
        Path repoReal = (repoProp != null && !repoProp.isBlank()) ? Path.of(repoProp).toRealPath() : null;
        String gradleHome = System.getProperty("sr.gradleHome");
        Path homeReal = (gradleHome != null && !gradleHome.isBlank()) ? Path.of(gradleHome).toRealPath() : null;
        if (repoReal != null || homeReal != null) {
            boolean coreOk = (repoReal != null && coreJar.startsWith(repoReal))
                || (homeReal != null && coreJar.startsWith(homeReal));
            boolean springOk = (repoReal != null && springJar.startsWith(repoReal))
                || (homeReal != null && springJar.startsWith(homeReal));
            assertTrue(coreOk, "Expected signalr JAR under sealed repo (" + repoReal + ") or Gradle home ("
                + homeReal + "), got " + coreJar);
            assertTrue(springOk, "Expected signalr-spring JAR under sealed repo (" + repoReal + ") or Gradle home ("
                + homeReal + "), got " + springJar);
        }
        if (homeReal != null) {
            Path bootJar = resolveSealedJar(SpringApplication.class, "spring-boot");
            assertTrue(bootJar.startsWith(homeReal),
                "Expected Spring Boot JAR under Gradle home " + homeReal + ", got " + bootJar);
        }

        String coreSha256 = sha256Hex(coreJar);
        String springSha256 = sha256Hex(springJar);
        String expectedCoreSha256 = System.getProperty("sr.expectedCoreSha256");
        if (expectedCoreSha256 != null && !expectedCoreSha256.isBlank()) {
            assertEquals(expectedCoreSha256, coreSha256, "Sealed signalr JAR SHA-256 mismatch");
        }
        String expectedSpringSha256 = System.getProperty("sr.expectedSpringSha256");
        if (expectedSpringSha256 != null && !expectedSpringSha256.isBlank()) {
            assertEquals(expectedSpringSha256, springSha256, "Sealed signalr-spring JAR SHA-256 mismatch");
        }

        ClassLoader cl = AdapterGradleConsumerTest.class.getClassLoader();
        assertThrows(ClassNotFoundException.class, () -> Class.forName("kotlin.Unit", false, cl),
            "Adapter consumer classpath must not contain kotlin.Unit");
    }

    /**
     * Boots {@link BootConsumerApp} via Spring Boot 4.2.0 auto-configuration, asserts singleton SignalR beans,
     * executes live JSON and MessagePack {@code Echo} WebSocket round-trips, verifies 401/403/invocation
     * denials, and confirms the loopback port closes cleanly when the context shuts down.
     *
     * @throws Exception if startup, HTTP/WebSocket traffic, or shutdown verification fails
     */
    @Test
    void runsBootAutoConfiguredJsonMessagePackDenialsAndCleanShutdown() throws Exception {
        assertFalse(BootConsumerApp.class.isAnnotationPresent(Import.class),
            "BootConsumerApp must rely on AutoConfiguration.imports rather than @Import");

        SpringApplication app = new SpringApplication(BootConsumerApp.class);
        app.setBannerMode(Banner.Mode.OFF);
        app.setWebApplicationType(WebApplicationType.SERVLET);
        app.setAllowBeanDefinitionOverriding(false);
        app.setRegisterShutdownHook(false);
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("logging.level.root", "WARN");
        props.put("spring.main.log-startup-info", "false");
        app.setDefaultProperties(props);

        int boundPort;
        ConfigurableApplicationContext ctx = app.run();
        try {
            assertEquals(1, ctx.getBeansOfType(SignalRAutoConfiguration.class).size(),
                "SignalRAutoConfiguration must activate automatically");
            assertEquals(1, ctx.getBeansOfType(SignalRServer.class).size(),
                "Expected strictly one SignalRServer bean");
            assertTrue(ctx.containsBean("signalRHandlerMapping"),
                "Expected signalRHandlerMapping bean registered by auto-configuration");
            assertNotNull(ctx.getBean("signalRHandlerMapping", HandlerMapping.class));
            long matchingMappings = ctx.getBeansOfType(HandlerMapping.class).keySet().stream()
                .filter("signalRHandlerMapping"::equals)
                .count();
            assertEquals(1L, matchingMappings, "Expected strictly one signalRHandlerMapping bean");

            WebServerApplicationContext webCtx = (WebServerApplicationContext) ctx;
            boundPort = webCtx.getWebServer().getPort();
            assertTrue(boundPort > 0, "Expected ephemeral loopback Tomcat port > 0");

            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            String baseHttp = "http://127.0.0.1:" + boundPort;
            String baseWs = "ws://127.0.0.1:" + boundPort;

            // 1. Live negotiate + WebSocket JSON Echo("boot-gradle-json")
            String jsonToken = negotiateToken(http, baseHttp, "Bearer chat-ok", ALLOWED_ORIGIN);
            try (LiveWsClient jsonWs = LiveWsClient.connect(
                    http, baseWs + "/chat?id=" + urlEncode(jsonToken), "Bearer chat-ok", ALLOWED_ORIGIN, "json")) {
                jsonWs.sendText(
                    "{\"type\":1,\"invocationId\":\"b-json\",\"target\":\"Echo\",\"arguments\":[\"boot-gradle-json\"]}\u001E");
                String reply = jsonWs.awaitJsonFrame(5000);
                assertTrue(reply.contains("\"type\":3")
                    && reply.contains("\"invocationId\":\"b-json\"")
                    && reply.contains("\"result\":\"boot-gradle-json\""),
                    "Unexpected JSON Echo response: " + reply);
            }

            // 2. Live negotiate + WebSocket MessagePack Echo("boot-gradle-pack")
            String packToken = negotiateToken(http, baseHttp, "Bearer chat-ok", ALLOWED_ORIGIN);
            try (LiveWsClient packWs = LiveWsClient.connect(
                    http, baseWs + "/chat?id=" + urlEncode(packToken), "Bearer chat-ok", ALLOWED_ORIGIN, "messagepack")) {
                packWs.sendBinary(MsgPackCodec.frame(
                    MsgPackCodec.invocation("b-pack", "Echo", List.of("boot-gradle-pack"))));
                List<Object> comp = packWs.awaitMsgPackFrame(5000);
                assertEquals(3, comp.get(0));
                assertEquals("b-pack", comp.get(2));
                assertEquals(3, comp.get(3));
                assertEquals("boot-gradle-pack", comp.get(4));
            }

            // 3. Denial: missing Authorization -> HTTP 401
            HttpResponse<String> unauth = http.send(
                HttpRequest.newBuilder(URI.create(baseHttp + "/chat/negotiate?negotiateVersion=1"))
                    .header("Origin", ALLOWED_ORIGIN)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauth.statusCode(), "Missing auth must return HTTP 401");

            // 4. Denial: disallowed Origin -> HTTP 403
            HttpResponse<String> evilOrigin = http.send(
                HttpRequest.newBuilder(URI.create(baseHttp + "/chat/negotiate?negotiateVersion=1"))
                    .header("Authorization", "Bearer chat-ok")
                    .header("Origin", "https://evil.example")
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(403, evilOrigin.statusCode(), "Disallowed Origin must return HTTP 403");

            // 5. Denial: authenticated Bearer no-scope invoking Echo -> Hub completion error "Invocation denied."
            String noScopeToken = negotiateToken(http, baseHttp, "Bearer no-scope", ALLOWED_ORIGIN);
            try (LiveWsClient deniedWs = LiveWsClient.connect(
                    http, baseWs + "/chat?id=" + urlEncode(noScopeToken), "Bearer no-scope", ALLOWED_ORIGIN, "json")) {
                deniedWs.sendText(
                    "{\"type\":1,\"invocationId\":\"b-denied\",\"target\":\"Echo\",\"arguments\":[\"blocked\"]}\u001E");
                String deniedReply = deniedWs.awaitJsonFrame(5000);
                assertTrue(deniedReply.contains("\"type\":3")
                    && deniedReply.contains("\"invocationId\":\"b-denied\"")
                    && deniedReply.contains("\"error\":\"Invocation denied.\""),
                    "Expected Invocation denied. completion error, got: " + deniedReply);
            }
        } finally {
            ctx.close();
        }

        // 6. Verify loopback port is closed after context shutdown
        assertThrows(IOException.class, () -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", boundPort), 1000);
            }
        }, "Loopback port " + boundPort + " must be closed after Boot context shutdown");
    }

    /**
     * Executes an HTTP POST SignalR negotiate request and extracts {@code connectionToken}.
     *
     * @param http JDK HTTP client
     * @param baseHttp loopback server base URI
     * @param authorization {@code Authorization} header value
     * @param origin {@code Origin} header value
     * @return negotiated connection token
     * @throws Exception if the HTTP request fails
     */
    private static String negotiateToken(HttpClient http, String baseHttp, String authorization, String origin)
            throws Exception {
        HttpResponse<String> resp = http.send(
            HttpRequest.newBuilder(URI.create(baseHttp + "/chat/negotiate?negotiateVersion=1"))
                .header("Authorization", authorization)
                .header("Origin", origin)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode(), "Expected HTTP 200 negotiate response, got " + resp.statusCode());
        Matcher m = CONNECTION_TOKEN_PATTERN.matcher(resp.body());
        assertTrue(m.find(), "Missing connectionToken in negotiate response: " + resp.body());
        return m.group(1);
    }

    /**
     * URL-encodes a query parameter value using UTF-8.
     *
     * @param value raw parameter value
     * @return percent-encoded query value
     */
    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * Resolves the real JAR path backing {@code type} via its {@link CodeSource}.
     *
     * @param type loaded library class
     * @param label library name for diagnostics
     * @return canonical real path to the backing JAR
     * @throws Exception if code source is missing or not a JAR file
     */
    private static Path resolveSealedJar(Class<?> type, String label) throws Exception {
        CodeSource cs = type.getProtectionDomain().getCodeSource();
        assertNotNull(cs, "Missing ProtectionDomain CodeSource for " + label);
        assertNotNull(cs.getLocation(), "Missing CodeSource location for " + label);
        URI uri = cs.getLocation().toURI();
        assertEquals("file", uri.getScheme(), "Expected file:// JAR origin for " + label);
        Path path = Path.of(uri).toRealPath();
        assertTrue(Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar"),
            "Expected sealed JAR file for " + label + ", got: " + path);
        return path;
    }

    /**
     * Computes lowercase SHA-256 hex digest of a regular file.
     *
     * @param file target file path
     * @return 64-character lowercase SHA-256 hex digest
     * @throws Exception if reading or hashing fails
     */
    private static String sha256Hex(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[8192];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    md.update(buf, 0, n);
                }
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /** Live JDK {@link WebSocket} client supporting SignalR JSON and MessagePack framing. */
    private static final class LiveWsClient implements AutoCloseable {
        /** Underlying connected WebSocket. */
        private final WebSocket webSocket;
        /** Handshake reply future completed on the first {@code 0x1E}. */
        private final CompletableFuture<String> handshakeReply = new CompletableFuture<>();
        /** Received non-Ping JSON hub frames. */
        private final BlockingQueue<String> jsonFrames = new LinkedBlockingQueue<>();
        /** Received non-Ping MessagePack hub frames. */
        private final BlockingQueue<List<Object>> msgPackFrames = new LinkedBlockingQueue<>();
        /** UTF-8 accumulator for text frames and handshake bytes. */
        private final ByteArrayOutputStream textAcc = new ByteArrayOutputStream();
        /** Binary accumulator for length-prefixed MessagePack frames. */
        private final ByteArrayOutputStream binAcc = new ByteArrayOutputStream();
        /** Whether the JSON handshake reply has already been parsed. */
        private volatile boolean handshakeDone;

        /**
         * Creates a client wrapper bound to an opened {@link WebSocket}.
         *
         * @param http JDK HTTP client
         * @param wsUri target WebSocket URI
         * @param authorization {@code Authorization} header
         * @param origin {@code Origin} header
         * @throws Exception if WebSocket connection fails
         */
        private LiveWsClient(HttpClient http, String wsUri, String authorization, String origin) throws Exception {
            WebSocket.Listener listener = new WebSocket.Listener() {
                /**
                 * Requests initial delivery upon open.
                 *
                 * @param ws opened WebSocket
                 */
                @Override
                public void onOpen(WebSocket ws) {
                    ws.request(1);
                }

                /**
                 * Consumes inbound UTF-8 text fragments and requests the next fragment.
                 *
                 * @param ws active WebSocket
                 * @param data text fragment
                 * @param last whether this fragment ends the message
                 * @return completed stage
                 */
                @Override
                public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                    onServerBytes(true, data.toString().getBytes(StandardCharsets.UTF_8));
                    ws.request(1);
                    return CompletableFuture.completedStage(null);
                }

                /**
                 * Consumes inbound binary fragments and requests the next fragment.
                 *
                 * @param ws active WebSocket
                 * @param data binary fragment
                 * @param last whether this fragment ends the message
                 * @return completed stage
                 */
                @Override
                public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
                    ByteBuffer view = data.duplicate();
                    byte[] copy = new byte[view.remaining()];
                    view.get(copy);
                    onServerBytes(false, copy);
                    ws.request(1);
                    return CompletableFuture.completedStage(null);
                }

                /**
                 * Fails a pending handshake if an unexpected WebSocket error occurs.
                 *
                 * @param ws active WebSocket
                 * @param error transport error
                 */
                @Override
                public void onError(WebSocket ws, Throwable error) {
                    handshakeReply.completeExceptionally(error);
                }
            };

            this.webSocket = http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .header("Authorization", authorization)
                .header("Origin", origin)
                .buildAsync(URI.create(wsUri), listener)
                .get(5, TimeUnit.SECONDS);
        }

        /**
         * Connects to a SignalR WebSocket endpoint and completes the opening protocol handshake.
         *
         * @param http JDK HTTP client
         * @param wsUri target WebSocket URI
         * @param authorization {@code Authorization} header
         * @param origin {@code Origin} header
         * @param protocol negotiated hub protocol ({@code json} or {@code messagepack})
         * @return connected client ready for hub messages
         * @throws Exception if connect or handshake fails
         */
        private static LiveWsClient connect(
                HttpClient http, String wsUri, String authorization, String origin, String protocol) throws Exception {
            LiveWsClient client = new LiveWsClient(http, wsUri, authorization, origin);
            client.sendText("{\"protocol\":\"" + protocol + "\",\"version\":1}\u001E");
            String reply = client.handshakeReply.get(5, TimeUnit.SECONDS);
            assertEquals("{}\u001E", reply, "Expected clean SignalR handshake reply");
            return client;
        }

        /**
         * Processes inbound bytes from text or binary WebSocket frames.
         *
         * @param isText {@code true} for text frames, {@code false} for binary frames
         * @param data received bytes
         */
        private synchronized void onServerBytes(boolean isText, byte[] data) {
            int offset = 0;
            if (!handshakeDone) {
                for (int i = 0; i < data.length; i++) {
                    textAcc.write(data[i]);
                    if (data[i] == RECORD_SEPARATOR) {
                        handshakeDone = true;
                        handshakeReply.complete(textAcc.toString(StandardCharsets.UTF_8));
                        textAcc.reset();
                        offset = i + 1;
                        break;
                    }
                }
                if (!handshakeDone || offset >= data.length) {
                    return;
                }
            }
            if (isText) {
                for (int i = offset; i < data.length; i++) {
                    if (data[i] == RECORD_SEPARATOR) {
                        String frame = textAcc.toString(StandardCharsets.UTF_8);
                        textAcc.reset();
                        if (!frame.equals("{\"type\":6}")) {
                            jsonFrames.add(frame);
                        }
                    } else {
                        textAcc.write(data[i]);
                    }
                }
            } else {
                binAcc.write(data, offset, data.length - offset);
                drainMsgPackFrames();
            }
        }

        /** Decodes complete length-prefixed MessagePack frames currently buffered in {@link #binAcc}. */
        private void drainMsgPackFrames() {
            byte[] buf = binAcc.toByteArray();
            int pos = 0;
            while (pos < buf.length) {
                int[] varInt = MsgPackCodec.tryReadVarInt(buf, pos);
                if (varInt == null) {
                    break;
                }
                int frameLen = varInt[0];
                int bodyStart = varInt[1];
                if (bodyStart + frameLen > buf.length) {
                    break;
                }
                List<Object> decoded = MsgPackCodec.decodeArray(buf, bodyStart, frameLen);
                pos = bodyStart + frameLen;
                if (!(decoded.size() == 1 && Integer.valueOf(6).equals(decoded.get(0)))) {
                    msgPackFrames.add(decoded);
                }
            }
            if (pos > 0) {
                binAcc.reset();
                binAcc.write(buf, pos, buf.length - pos);
            }
        }

        /**
         * Sends a complete text WebSocket message.
         *
         * @param text UTF-8 text payload
         * @throws Exception if sending fails or times out
         */
        private void sendText(String text) throws Exception {
            webSocket.sendText(text, true).get(5, TimeUnit.SECONDS);
        }

        /**
         * Sends a complete binary WebSocket message.
         *
         * @param bytes binary payload
         * @throws Exception if sending fails or times out
         */
        private void sendBinary(byte[] bytes) throws Exception {
            webSocket.sendBinary(ByteBuffer.wrap(bytes), true).get(5, TimeUnit.SECONDS);
        }

        /**
         * Awaits the next non-Ping JSON hub message from the server.
         *
         * @param timeoutMs timeout in milliseconds
         * @return JSON frame text without trailing {@code 0x1E}
         * @throws InterruptedException if interrupted while waiting
         */
        private String awaitJsonFrame(long timeoutMs) throws InterruptedException {
            String frame = jsonFrames.poll(timeoutMs, TimeUnit.MILLISECONDS);
            assertNotNull(frame, "Timed out waiting for JSON hub frame");
            return frame;
        }

        /**
         * Awaits the next non-Ping MessagePack hub message from the server.
         *
         * @param timeoutMs timeout in milliseconds
         * @return decoded MessagePack array elements
         * @throws InterruptedException if interrupted while waiting
         */
        private List<Object> awaitMsgPackFrame(long timeoutMs) throws InterruptedException {
            List<Object> frame = msgPackFrames.poll(timeoutMs, TimeUnit.MILLISECONDS);
            assertNotNull(frame, "Timed out waiting for MessagePack hub frame");
            return frame;
        }

        /** Closes the underlying WebSocket cleanly. */
        @Override
        public void close() {
            try {
                webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                webSocket.abort();
            }
        }
    }

    /** Self-contained minimal SignalR MessagePack encoder and decoder using only JDK types. */
    private static final class MsgPackCodec {
        /** Prevents instantiation of this helper class. */
        private MsgPackCodec() {}

        /**
         * Prepends a SignalR unsigned LEB128 VarInt length prefix to a MessagePack body.
         *
         * @param body unframed MessagePack body bytes
         * @return length-prefixed SignalR frame
         */
        private static byte[] frame(byte[] body) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(body.length + 5);
            int len = body.length;
            do {
                int b = len & 0x7F;
                len >>>= 7;
                if (len != 0) {
                    b |= 0x80;
                }
                out.write(b);
            } while (len != 0);
            out.writeBytes(body);
            return out.toByteArray();
        }

        /**
         * Encodes a type 1 MessagePack Invocation array {@code [1, {}, invocationId, target, args]}.
         *
         * @param invocationId non-null invocation identifier
         * @param target hub target name
         * @param stringArgs string arguments
         * @return unframed MessagePack bytes
         */
        private static byte[] invocation(String invocationId, String target, List<String> stringArgs) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(0x95);
            out.write(0x01);
            out.write(0x80);
            writeString(out, invocationId);
            writeString(out, target);
            out.write(0x90 | stringArgs.size());
            for (String arg : stringArgs) {
                writeString(out, arg);
            }
            return out.toByteArray();
        }

        /**
         * Writes a UTF-8 MessagePack string using fixstr or str8 encoding.
         *
         * @param out output buffer
         * @param value string value
         */
        private static void writeString(ByteArrayOutputStream out, String value) {
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            if (utf8.length <= 31) {
                out.write(0xA0 | utf8.length);
            } else if (utf8.length <= 255) {
                out.write(0xD9);
                out.write(utf8.length);
            } else {
                throw new IllegalArgumentException("String too large for minimal test encoder: " + utf8.length);
            }
            out.writeBytes(utf8);
        }

        /**
         * Attempts to parse an unsigned LEB128 VarInt starting at {@code pos}.
         *
         * @param buf byte array
         * @param pos start offset
         * @return {@code [length, nextOffset]} or {@code null} if more bytes are needed
         */
        private static int[] tryReadVarInt(byte[] buf, int pos) {
            int value = 0;
            int shift = 0;
            int cursor = pos;
            while (cursor < buf.length) {
                int b = buf[cursor++] & 0xFF;
                value |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return new int[] {value, cursor};
                }
                shift += 7;
                if (shift > 28) {
                    throw new IllegalStateException("Malformed MessagePack frame length VarInt");
                }
            }
            return null;
        }

        /**
         * Decodes a root MessagePack array from {@code buf[offset .. offset + len)}.
         *
         * @param buf source byte array
         * @param offset start offset
         * @param len body length in bytes
         * @return decoded element list
         */
        private static List<Object> decodeArray(byte[] buf, int offset, int len) {
            Cursor cursor = new Cursor(buf, offset, offset + len);
            Object root = readValue(cursor);
            if (!(root instanceof List<?> list)) {
                throw new IllegalStateException("Expected root MessagePack array, got: " + root);
            }
            return new ArrayList<>(list);
        }

        /**
         * Reads a single MessagePack value from {@code cursor}.
         *
         * @param cursor mutable buffer cursor
         * @return decoded Java value
         */
        private static Object readValue(Cursor cursor) {
            int b = cursor.nextByte();
            if ((b & 0x80) == 0) {
                return b;
            }
            if ((b & 0xE0) == 0xA0) {
                return cursor.readString(b & 0x1F);
            }
            if ((b & 0xF0) == 0x90) {
                return readArrayElements(cursor, b & 0x0F);
            }
            if ((b & 0xF0) == 0x80) {
                return readMapEntries(cursor, b & 0x0F);
            }
            return switch (b) {
                case 0xC0 -> null;
                case 0xC2 -> Boolean.FALSE;
                case 0xC3 -> Boolean.TRUE;
                case 0xCC -> cursor.nextByte();
                case 0xD9 -> cursor.readString(cursor.nextByte());
                case 0xDA -> cursor.readString((cursor.nextByte() << 8) | cursor.nextByte());
                case 0xDC -> readArrayElements(cursor, (cursor.nextByte() << 8) | cursor.nextByte());
                case 0xDE -> readMapEntries(cursor, (cursor.nextByte() << 8) | cursor.nextByte());
                default -> throw new IllegalStateException("Unsupported MessagePack marker: 0x" + Integer.toHexString(b));
            };
        }

        /**
         * Reads {@code count} MessagePack array elements.
         *
         * @param cursor mutable cursor
         * @param count number of elements
         * @return decoded list
         */
        private static List<Object> readArrayElements(Cursor cursor, int count) {
            List<Object> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                list.add(readValue(cursor));
            }
            return list;
        }

        /**
         * Reads {@code count} MessagePack map entries.
         *
         * @param cursor mutable cursor
         * @param count number of entries
         * @return decoded map
         */
        private static Map<Object, Object> readMapEntries(Cursor cursor, int count) {
            Map<Object, Object> map = new LinkedHashMap<>(count);
            for (int i = 0; i < count; i++) {
                Object key = readValue(cursor);
                Object val = readValue(cursor);
                map.put(key, val);
            }
            return map;
        }

        /** Bounds-checked cursor over a byte array slice. */
        private static final class Cursor {
            /** Backing byte array. */
            private final byte[] data;
            /** Exclusive end index. */
            private final int end;
            /** Current read offset. */
            private int pos;

            /**
             * Creates a cursor over {@code data[start .. end)}.
             *
             * @param data backing byte array
             * @param start start offset
             * @param end exclusive end offset
             */
            private Cursor(byte[] data, int start, int end) {
                this.data = data;
                this.pos = start;
                this.end = end;
            }

            /**
             * Reads one unsigned byte.
             *
             * @return unsigned byte value in {@code 0..255}
             */
            private int nextByte() {
                if (pos >= end) {
                    throw new IllegalStateException("Unexpected end of MessagePack frame");
                }
                return data[pos++] & 0xFF;
            }

            /**
             * Reads a UTF-8 string of {@code len} bytes.
             *
             * @param len byte count
             * @return decoded string
             */
            private String readString(int len) {
                if (pos + len > end) {
                    throw new IllegalStateException("Truncated MessagePack string");
                }
                String s = new String(data, pos, len, StandardCharsets.UTF_8);
                pos += len;
                return s;
            }
        }
    }
}
