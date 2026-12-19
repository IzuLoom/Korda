package consumer.adapter.maven;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.SignalRMvcConfiguration;
import jakarta.servlet.ServletRegistration;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.websocket.server.WsSci;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * End-to-end plain Spring MVC Maven consumer verification for {@code io.github.izuloom.korda:signalr-spring}
 * on GA JDK 27 and embedded Tomcat 11.0.27 without Spring Boot or Kotlin.
 */
final class AdapterMavenConsumerTest {

    private static final String RS = "\u001e";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Creates the adapter Maven consumer JUnit test instance. */
    AdapterMavenConsumerTest() {}

    /**
     * Verifies GA JDK 27 identity, absence of Spring Boot and Kotlin on the classpath, effective POM direct
     * declarations, transitive POM metadata and resolved dependency graph, and sealed SHA-256 provenance
     * of both {@code signalr-spring} and {@code signalr}.
     *
     * @throws Exception if XML parsing, file reading, or SHA-256 verification fails
     */
    @Test
    void verifiesJdk27TransitivePomProvenanceAndNoBoot() throws Exception {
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

        assertThrows(
                ClassNotFoundException.class,
                () -> Class.forName("org.springframework.boot.SpringApplication"));
        assertThrows(ClassNotFoundException.class, () -> Class.forName("kotlin.Unit"));

        String srVersion = requireProperty("sr.version");
        String expectedCoreSha256 = requireProperty("sr.expectedCoreSha256").toLowerCase(Locale.ROOT);
        String expectedSpringSha256 = requireProperty("sr.expectedSpringSha256").toLowerCase(Locale.ROOT);
        Path localRepo = Path.of(requireProperty("sr.localRepo")).toRealPath();

        // Verify effective-pom.xml declares signalr-spring at sr.version and does NOT directly declare signalr
        List<DeclaredDependency> effectiveDeps = readDirectDependencies(Path.of("target", "effective-pom.xml"));
        assertTrue(
                effectiveDeps.stream()
                        .anyMatch(d -> "io.github.izuloom.korda".equals(d.groupId())
                                && "signalr-spring".equals(d.artifactId())
                                && srVersion.equals(d.version())),
                "effective-pom.xml must declare io.github.izuloom.korda:signalr-spring:" + srVersion);
        assertFalse(
                effectiveDeps.stream()
                        .anyMatch(d -> "io.github.izuloom.korda".equals(d.groupId())
                                && "signalr".equals(d.artifactId())),
                "effective-pom.xml must NOT directly declare io.github.izuloom.korda:signalr");

        // Verify resolved signalr-spring POM in sr.localRepo declares exact compile dependencies
        Path springPom = localRepo.resolve(Path.of(
                "io", "github", "izuloom", "korda", "signalr-spring", srVersion,
                "signalr-spring-" + srVersion + ".pom"));
        assertTrue(Files.isRegularFile(springPom), "Missing resolved signalr-spring POM: " + springPom);
        List<DeclaredDependency> springPomDeps = readDirectDependencies(springPom);
        assertTrue(
                springPomDeps.stream()
                        .anyMatch(d -> "io.github.izuloom.korda".equals(d.groupId())
                                && "signalr".equals(d.artifactId())
                                && srVersion.equals(d.version())
                                && "compile".equals(d.scope())),
                "signalr-spring POM must declare signalr compile dependency at " + srVersion);
        assertTrue(
                springPomDeps.stream()
                        .anyMatch(d -> "org.springframework".equals(d.groupId())
                                && "spring-webmvc".equals(d.artifactId())
                                && "7.1.0".equals(d.version())
                                && "compile".equals(d.scope())),
                "signalr-spring POM must declare spring-webmvc 7.1.0 compile dependency");

        // Verify resolved-dependencies.txt includes all expected transitive coordinates
        String resolved = Files.readString(Path.of("target", "resolved-dependencies.txt"), StandardCharsets.UTF_8);
        assertTrue(
                resolved.contains("io.github.izuloom.korda:signalr-spring:jar:" + srVersion + ":compile"),
                "Missing signalr-spring compile dependency in:\n" + resolved);
        assertTrue(
                resolved.contains("io.github.izuloom.korda:signalr:jar:" + srVersion + ":compile"),
                "Missing transitive signalr compile dependency in:\n" + resolved);
        assertTrue(
                resolved.contains("org.springframework:spring-webmvc:jar:7.1.0:compile"),
                "Missing transitive spring-webmvc 7.1.0 compile dependency in:\n" + resolved);
        assertTrue(
                resolved.contains("tools.jackson.core:jackson-core:jar:3.1.8:runtime"),
                "Missing transitive jackson-core 3.1.8 runtime dependency in:\n" + resolved);
        assertTrue(
                resolved.contains("org.msgpack:msgpack-core:jar:0.9.12:runtime"),
                "Missing transitive msgpack-core 0.9.12 runtime dependency in:\n" + resolved);

        // Verify ProtectionDomain code sources and SHA-256 digests of both sealed JARs inside sr.localRepo
        Path springJar = Path.of(SignalRMvcConfiguration.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI())
                .toRealPath();
        assertTrue(springJar.startsWith(localRepo), "signalr-spring JAR must resolve inside sr.localRepo: " + springJar);
        assertEquals("signalr-spring-" + srVersion + ".jar", springJar.getFileName().toString());
        assertEquals(expectedSpringSha256, sha256Hex(springJar), "signalr-spring JAR SHA-256 mismatch");

        Path coreJar = Path.of(SignalRServer.class
                        .getProtectionDomain()
                        .getCodeSource()
                        .getLocation()
                        .toURI())
                .toRealPath();
        assertTrue(coreJar.startsWith(localRepo), "signalr JAR must resolve inside sr.localRepo: " + coreJar);
        assertEquals("signalr-" + srVersion + ".jar", coreJar.getFileName().toString());
        assertEquals(expectedCoreSha256, sha256Hex(coreJar), "signalr JAR SHA-256 mismatch");
    }

    /**
     * Starts embedded Tomcat 11.0.27 with {@link WsSci} and async {@link DispatcherServlet} backed by
     * {@link PlainMvcAppConfig}, verifying unauthenticated negotiate {@code 401}, authenticated negotiate
     * {@code 200}, JSON WebSocket {@code Echo("mvc-maven-json")} with clean close {@code 1000}, and binary
     * MessagePack WebSocket {@code Echo("mvc-maven-pack")} with clean close {@code 1000}.
     *
     * @throws Exception if Tomcat startup, socket I/O, or protocol checks fail
     */
    @Test
    void runsPlainSpringMvcOnEmbeddedTomcat11OverJsonAndMessagePackWebSockets() throws Exception {
        try (EmbeddedHost host = EmbeddedHost.start()) {
            // 1. Unauthenticated POST /chat/negotiate?negotiateVersion=1 -> 401
            RawHttpResponse unauth = postNegotiate(host, null);
            assertEquals(401, unauth.status(), "Unauthenticated negotiate must return HTTP 401");

            // 2. Authenticated POST /chat/negotiate?negotiateVersion=1 -> 200 + JSON WS Echo + clean close 1000
            RawHttpResponse jsonNeg = postNegotiate(host, "Bearer chat-ok");
            assertEquals(200, jsonNeg.status(), "Authenticated negotiate must return HTTP 200");
            String jsonToken = extractJsonString(jsonNeg.bodyText(), "connectionToken");
            assertNotNull(jsonToken, "Missing connectionToken in negotiate response: " + jsonNeg.bodyText());

            try (Socket ws = host.openSocket(5_000)) {
                OutputStream out = ws.getOutputStream();
                out.write(wsUpgradeRequest("/chat?id=" + jsonToken, "Bearer chat-ok")
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                BufferedInputStream in = new BufferedInputStream(ws.getInputStream());
                RawHttpResponse upgrade = readHttpResponse(in, false);
                assertEquals(101, upgrade.status(), "Expected HTTP 101 WebSocket upgrade");

                writeWsClientFrame(
                        out, 1, ("{\"protocol\":\"json\",\"version\":1}" + RS).getBytes(StandardCharsets.UTF_8));
                WsFrame hs = readWsServerFrame(in);
                assertEquals(1, hs.opcode(), "Expected text handshake response");
                assertEquals("{}" + RS, hs.payloadText());

                writeWsClientFrame(
                        out,
                        1,
                        ("{\"type\":1,\"invocationId\":\"j1\",\"target\":\"Echo\",\"arguments\":[\"mvc-maven-json\"]}"
                                        + RS)
                                .getBytes(StandardCharsets.UTF_8));
                WsFrame reply = readWsServerFrame(in);
                assertEquals(1, reply.opcode());
                String replyText = reply.payloadText();
                assertTrue(replyText.contains("\"invocationId\":\"j1\""), "Unexpected JSON reply: " + replyText);
                assertTrue(replyText.contains("\"result\":\"mvc-maven-json\""), "Unexpected JSON reply: " + replyText);

                writeWsClientFrame(out, 8, new byte[] {0x03, (byte) 0xe8});
                WsFrame closeFrame = readWsServerFrame(in);
                assertEquals(8, closeFrame.opcode(), "Expected WebSocket Close frame");
                assertEquals(1000, closeFrame.closeCode(), "Expected clean WebSocket close status 1000");
            }

            // 3. Authenticated real WebSocket binary MessagePack Echo("mvc-maven-pack") + clean close 1000
            RawHttpResponse mpNeg = postNegotiate(host, "Bearer chat-ok");
            assertEquals(200, mpNeg.status(), "Authenticated negotiate for MessagePack must return HTTP 200");
            String mpToken = extractJsonString(mpNeg.bodyText(), "connectionToken");
            assertNotNull(mpToken, "Missing connectionToken for MessagePack session");

            try (Socket ws = host.openSocket(5_000)) {
                OutputStream out = ws.getOutputStream();
                out.write(wsUpgradeRequest("/chat?id=" + mpToken, "Bearer chat-ok")
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                BufferedInputStream in = new BufferedInputStream(ws.getInputStream());
                RawHttpResponse upgrade = readHttpResponse(in, false);
                assertEquals(101, upgrade.status(), "Expected HTTP 101 WebSocket upgrade for MessagePack");

                writeWsClientFrame(
                        out,
                        2,
                        ("{\"protocol\":\"messagepack\",\"version\":1}" + RS).getBytes(StandardCharsets.UTF_8));
                WsFrame hs = readWsServerFrame(in);
                assertArrayEquals("{}\u001e".getBytes(StandardCharsets.UTF_8), hs.payload());

                writeWsClientFrame(out, 2, encodeMessagePackEcho("1", "mvc-maven-pack"));
                WsFrame reply = readWsServerFrame(in);
                assertEquals(2, reply.opcode(), "MessagePack reply must use binary WebSocket frame");
                assertTrue(
                        new String(reply.payload(), StandardCharsets.ISO_8859_1).contains("mvc-maven-pack"),
                        "Expected MessagePack Echo reply containing mvc-maven-pack");

                writeWsClientFrame(out, 8, new byte[] {0x03, (byte) 0xe8});
                WsFrame closeFrame = readWsServerFrame(in);
                assertEquals(8, closeFrame.opcode(), "Expected WebSocket Close frame");
                assertEquals(1000, closeFrame.closeCode(), "Expected clean WebSocket close status 1000");
            }
        }
    }

    /**
     * Sends an HTTP/1.1 {@code POST /chat/negotiate?negotiateVersion=1} request to the embedded host.
     *
     * @param host running embedded Tomcat host
     * @param authorization optional {@code Authorization} header value
     * @return parsed raw HTTP response
     * @throws IOException if socket I/O fails
     */
    private static RawHttpResponse postNegotiate(EmbeddedHost host, String authorization) throws IOException {
        try (Socket socket = host.openSocket(5_000)) {
            StringBuilder req = new StringBuilder();
            req.append("POST /chat/negotiate?negotiateVersion=1 HTTP/1.1\r\n");
            req.append("Host: 127.0.0.1:").append(host.port).append("\r\n");
            if (authorization != null) {
                req.append("Authorization: ").append(authorization).append("\r\n");
            }
            req.append("Content-Length: 0\r\n");
            req.append("Connection: close\r\n\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return readHttpResponse(new BufferedInputStream(socket.getInputStream()), true);
        }
    }

    /**
     * Builds an RFC 6455 HTTP/1.1 WebSocket upgrade request header block.
     *
     * @param target request path and query string
     * @param authorization {@code Authorization} header value
     * @return formatted HTTP/1.1 upgrade request
     */
    private static String wsUpgradeRequest(String target, String authorization) {
        byte[] keyBytes = new byte[16];
        RANDOM.nextBytes(keyBytes);
        String key = Base64.getEncoder().encodeToString(keyBytes);
        return "GET " + target + " HTTP/1.1\r\n"
                + "Host: localhost\r\n"
                + "Authorization: " + authorization + "\r\n"
                + "Connection: Upgrade\r\n"
                + "Upgrade: websocket\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n\r\n";
    }

    /**
     * Encodes a VarInt length-prefixed MessagePack SignalR Invocation {@code [1, {}, invId, "Echo", [arg]]}.
     *
     * @param invId short ASCII invocation identifier
     * @param arg short ASCII argument string (at most 31 UTF-8 bytes)
     * @return length-prefixed MessagePack binary frame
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
     * Writes one client-masked final RFC 6455 WebSocket frame to {@code out}.
     *
     * @param out socket output stream
     * @param opcode RFC 6455 opcode (1=text, 2=binary, 8=close)
     * @param payload unmasked payload bytes
     * @throws IOException if writing fails
     */
    private static void writeWsClientFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        out.write(0x80 | (opcode & 0x0F));
        int len = payload.length;
        if (len <= 125) {
            out.write(0x80 | len);
        } else if (len <= 65_535) {
            out.write(0x80 | 126);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            throw new IllegalArgumentException("Payload too large for test frame: " + len);
        }
        byte[] mask = new byte[] {0x21, 0x43, 0x65, (byte) 0x87};
        out.write(mask);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) {
            masked[i] = (byte) (payload[i] ^ mask[i & 3]);
        }
        out.write(masked);
        out.flush();
    }

    /**
     * Reads one unmasked RFC 6455 server WebSocket frame from {@code in}.
     *
     * @param in buffered socket input stream
     * @return decoded WebSocket frame
     * @throws IOException on EOF or truncated frame
     */
    private static WsFrame readWsServerFrame(InputStream in) throws IOException {
        int b0 = in.read();
        int b1 = in.read();
        if (b0 < 0 || b1 < 0) {
            throw new IOException("Unexpected EOF reading WebSocket frame");
        }
        int opcode = b0 & 0x0F;
        long len = b1 & 0x7F;
        if (len == 126) {
            int hi = in.read();
            int lo = in.read();
            len = ((hi & 0xFF) << 8) | (lo & 0xFF);
        } else if (len == 127) {
            byte[] eight = in.readNBytes(8);
            len = 0;
            for (int i = 0; i < 8; i++) {
                len = (len << 8) | (eight[i] & 0xFF);
            }
        }
        byte[] payload = in.readNBytes((int) len);
        if (payload.length != len) {
            throw new IOException("Truncated WebSocket frame payload");
        }
        return new WsFrame(opcode, payload);
    }

    /**
     * Reads an HTTP/1.1 status line, headers, and optional entity body from {@code in}.
     *
     * @param in buffered input stream
     * @param readBody whether to read the HTTP entity body
     * @return parsed raw HTTP response
     * @throws IOException if parsing or reading fails
     */
    private static RawHttpResponse readHttpResponse(BufferedInputStream in, boolean readBody) throws IOException {
        String statusLine = readCrlfLine(in);
        if (statusLine == null) {
            throw new IOException("Unexpected EOF reading HTTP status line");
        }
        String[] parts = statusLine.split(" ", 3);
        int status = Integer.parseInt(parts[1]);

        Map<String, List<String>> headers = new LinkedHashMap<>();
        while (true) {
            String line = readCrlfLine(in);
            if (line == null || line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String val = line.substring(colon + 1).trim();
                headers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(val);
            }
        }

        byte[] body = new byte[0];
        if (readBody && status != 101 && status != 204 && status != 304) {
            List<String> te = headers.get("transfer-encoding");
            List<String> cl = headers.get("content-length");
            if (te != null && te.stream().anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("chunked"))) {
                body = readChunkedBody(in);
            } else if (cl != null && !cl.isEmpty()) {
                int len = Integer.parseInt(cl.getFirst().trim());
                body = in.readNBytes(len);
            } else {
                body = in.readAllBytes();
            }
        }
        return new RawHttpResponse(status, body);
    }

    /**
     * Decodes a chunked HTTP/1.1 entity body.
     *
     * @param in input stream positioned at the first chunk header
     * @return decoded entity bytes
     * @throws IOException on malformed chunking or EOF
     */
    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readCrlfLine(in);
            if (sizeLine == null) {
                throw new IOException("Unexpected EOF in chunked body");
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int size = Integer.parseInt(hex, 16);
            if (size == 0) {
                while (true) {
                    String trailer = readCrlfLine(in);
                    if (trailer == null || trailer.isEmpty()) {
                        break;
                    }
                }
                return out.toByteArray();
            }
            out.writeBytes(in.readNBytes(size));
            readCrlfLine(in);
        }
    }

    /**
     * Reads one CRLF-terminated ISO-8859-1 line from {@code in}.
     *
     * @param in input stream
     * @return line text without CRLF, or {@code null} on EOF
     * @throws IOException on I/O failure
     */
    private static String readCrlfLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) {
                return buf.size() == 0 ? null : buf.toString(StandardCharsets.ISO_8859_1);
            }
            if (b == '\n') {
                byte[] arr = buf.toByteArray();
                int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
            }
            buf.write(b);
            prev = b;
        }
    }

    /**
     * Parses direct {@code <project><dependencies><dependency>} elements from a Maven POM XML file.
     *
     * @param pomFile path to a POM or effective POM XML file
     * @return list of declared direct dependencies
     * @throws Exception if XML parsing fails
     */
    private static List<DeclaredDependency> readDirectDependencies(Path pomFile) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        Document doc = factory.newDocumentBuilder().parse(pomFile.toFile());
        Element root = doc.getDocumentElement();
        List<DeclaredDependency> result = new ArrayList<>();
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element el && "dependencies".equals(el.getTagName())) {
                NodeList depNodes = el.getChildNodes();
                for (int j = 0; j < depNodes.getLength(); j++) {
                    if (depNodes.item(j) instanceof Element dep && "dependency".equals(dep.getTagName())) {
                        result.add(new DeclaredDependency(
                                childText(dep, "groupId"),
                                childText(dep, "artifactId"),
                                childText(dep, "version"),
                                childText(dep, "scope")));
                    }
                }
            }
        }
        return result;
    }

    /**
     * Returns trimmed text content of the first direct child element with {@code tagName}, or empty string.
     *
     * @param parent parent XML element
     * @param tagName child tag name
     * @return trimmed child text or {@code ""}
     */
    private static String childText(Element parent, String tagName) {
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i) instanceof Element el && tagName.equals(el.getTagName())) {
                return el.getTextContent().trim();
            }
        }
        return "";
    }

    /**
     * Reads a required non-blank system property forwarded by Maven Surefire.
     *
     * @param name property name
     * @return trimmed non-empty value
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
     * Extracts a JSON string property value from a compact SignalR negotiate JSON object.
     *
     * @param json compact JSON payload
     * @param key property key
     * @return extracted value or {@code null}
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
     * Direct dependency coordinates parsed from a Maven POM file.
     *
     * @param groupId dependency groupId
     * @param artifactId dependency artifactId
     * @param version dependency version
     * @param scope dependency scope
     */
    private record DeclaredDependency(String groupId, String artifactId, String version, String scope) {}

    /**
     * Parsed raw HTTP/1.1 response from the embedded loopback host.
     *
     * @param status HTTP status code
     * @param body response entity bytes
     */
    private record RawHttpResponse(int status, byte[] body) {

        /**
         * Decodes the response entity body as UTF-8 text.
         *
         * @return UTF-8 body string
         */
        private String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /**
     * Decoded RFC 6455 server WebSocket frame.
     *
     * @param opcode RFC 6455 opcode
     * @param payload unmasked payload bytes
     */
    private record WsFrame(int opcode, byte[] payload) {

        /**
         * Decodes the frame payload as UTF-8 text.
         *
         * @return UTF-8 payload string
         */
        private String payloadText() {
            return new String(payload, StandardCharsets.UTF_8);
        }

        /**
         * Extracts the two-byte big-endian close status code from a Close frame payload.
         *
         * @return RFC 6455 close code
         */
        private int closeCode() {
            assertTrue(payload.length >= 2, "Close frame payload must include 2-byte status code");
            return ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
        }
    }

    /**
     * Running embedded Tomcat 11.0.27 loopback host with {@link WsSci} and async {@link DispatcherServlet}.
     */
    private static final class EmbeddedHost implements AutoCloseable {

        private final Tomcat tomcat;
        private final AnnotationConfigWebApplicationContext context;
        private final Path baseDir;
        private final int port;

        /**
         * Stores lifecycle handles for a started embedded Tomcat host.
         *
         * @param tomcat Tomcat server instance
         * @param context Spring web application context
         * @param baseDir temporary Tomcat base directory
         * @param port ephemeral loopback HTTP port
         */
        private EmbeddedHost(
                Tomcat tomcat, AnnotationConfigWebApplicationContext context, Path baseDir, int port) {
            this.tomcat = tomcat;
            this.context = context;
            this.baseDir = baseDir;
            this.port = port;
        }

        /**
         * Starts embedded Tomcat 11.0.27 on {@code 127.0.0.1:0} with {@link PlainMvcAppConfig}.
         *
         * @return started embedded host
         * @throws Exception if Tomcat or Spring initialization fails
         */
        private static EmbeddedHost start() throws Exception {
            Path baseDir = Files.createTempDirectory("korda-adapter-maven-tomcat-");
            Path docBase = Files.createDirectories(baseDir.resolve("docbase"));

            Tomcat tomcat = new Tomcat();
            tomcat.setBaseDir(baseDir.toString());
            Connector connector = new Connector("org.apache.coyote.http11.Http11NioProtocol");
            connector.setPort(0);
            connector.setProperty("address", "127.0.0.1");
            tomcat.setConnector(connector);

            Context ctx = tomcat.addContext("", docBase.toString());
            ctx.addServletContainerInitializer(new WsSci(), null);

            AnnotationConfigWebApplicationContext springCtx = new AnnotationConfigWebApplicationContext();
            springCtx.setAllowBeanDefinitionOverriding(false);
            springCtx.register(PlainMvcAppConfig.class);

            ctx.addServletContainerInitializer((classes, servletContext) -> {
                springCtx.setServletContext(servletContext);
                springCtx.refresh();
                servletContext.setAttribute(
                        WebApplicationContext.ROOT_WEB_APPLICATION_CONTEXT_ATTRIBUTE, springCtx);
                DispatcherServlet dispatcher = new DispatcherServlet(springCtx);
                ServletRegistration.Dynamic servlet = servletContext.addServlet("dispatcher", dispatcher);
                servlet.setLoadOnStartup(1);
                servlet.setAsyncSupported(true);
                servlet.addMapping("/");
            }, null);

            tomcat.start();
            return new EmbeddedHost(tomcat, springCtx, baseDir, connector.getLocalPort());
        }

        /**
         * Opens a loopback TCP socket to this embedded Tomcat instance.
         *
         * @param timeoutMillis socket read timeout in milliseconds
         * @return connected socket
         * @throws IOException if connection fails
         */
        private Socket openSocket(int timeoutMillis) throws IOException {
            Socket socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout(timeoutMillis);
            socket.setTcpNoDelay(true);
            return socket;
        }

        /** Closes the Spring context, stops and destroys Tomcat, and removes the temporary base directory. */
        @Override
        public void close() {
            try {
                context.close();
            } catch (Throwable ignored) {
                // Best-effort Spring context shutdown
            }
            try {
                tomcat.stop();
            } catch (LifecycleException ignored) {
                // Best-effort Tomcat stop
            }
            try {
                tomcat.destroy();
            } catch (LifecycleException ignored) {
                // Best-effort Tomcat destroy
            }
            deleteRecursively(baseDir);
        }

        /**
         * Recursively deletes the temporary Tomcat base directory tree.
         *
         * @param root temporary directory root
         */
        private static void deleteRecursively(Path root) {
            if (root == null || !Files.exists(root)) {
                return;
            }
            try (var walk = Files.walk(root)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        // Best-effort temp cleanup
                    }
                });
            } catch (IOException ignored) {
                // Best-effort temp cleanup
            }
        }
    }
}
