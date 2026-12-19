package io.github.izuloom.korda.signalr.spring;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterRegistration;
import jakarta.servlet.ServletContext;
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
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.apache.tomcat.websocket.server.WsSci;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;

/**
 * Shared embedded Tomcat 11.0.27 lifecycle, TLS keystore, raw HTTP/1.1 socket, and RFC 6455 WebSocket frame test
 * utilities.
 */
final class TomcatTestSupport {

    private static final SecureRandom RANDOM = new SecureRandom();

    /** Prevents instantiation of this static utility class. */
    private TomcatTestSupport() {
    }

    /**
     * Running embedded Tomcat 11.0.27 host with an async {@link DispatcherServlet} mapped to {@code /} and optional
     * TLS loopback connector.
     */
    static final class RunningHost implements AutoCloseable {

        final Tomcat tomcat;
        final AnnotationConfigWebApplicationContext context;
        final Path baseDir;
        final int httpPort;
        final int httpsPort;
        final SSLContext clientSslContext;

        /**
         * Stores handles for a running embedded Tomcat test host.
         *
         * @param tomcat Tomcat instance
         * @param context Spring web application context
         * @param baseDir temporary Tomcat base directory
         * @param httpPort ephemeral loopback HTTP port
         * @param httpsPort ephemeral loopback HTTPS port, or {@code -1} if TLS disabled
         * @param clientSslContext trusting client SSL context, or {@code null} if TLS disabled
         */
        private RunningHost(
                Tomcat tomcat,
                AnnotationConfigWebApplicationContext context,
                Path baseDir,
                int httpPort,
                int httpsPort,
                SSLContext clientSslContext) {
            this.tomcat = tomcat;
            this.context = context;
            this.baseDir = baseDir;
            this.httpPort = httpPort;
            this.httpsPort = httpsPort;
            this.clientSslContext = clientSslContext;
        }

        /**
         * Opens a raw TCP socket connected to the host's loopback HTTP connector.
         *
         * @param timeoutMillis read timeout in milliseconds
         * @return connected socket
         * @throws IOException if connection fails
         */
        Socket openHttpSocket(int timeoutMillis) throws IOException {
            Socket socket = new Socket("127.0.0.1", httpPort);
            socket.setSoTimeout(timeoutMillis);
            socket.setTcpNoDelay(true);
            return socket;
        }

        /**
         * Opens a raw TLS socket connected to the host's loopback HTTPS connector.
         *
         * @param timeoutMillis read timeout in milliseconds
         * @return connected TLS socket
         * @throws IOException if connection or TLS handshake fails
         */
        SSLSocket openHttpsSocket(int timeoutMillis) throws IOException {
            SSLSocket socket = (SSLSocket) clientSslContext.getSocketFactory().createSocket("127.0.0.1", httpsPort);
            socket.setSoTimeout(timeoutMillis);
            socket.setTcpNoDelay(true);
            socket.startHandshake();
            return socket;
        }

        /**
         * Stops the Spring context, shuts down Tomcat, and deletes the temporary base directory.
         */
        @Override
        public void close() {
            try {
                context.close();
            } catch (Throwable ignored) {
                // Best-effort close
            }
            try {
                tomcat.stop();
            } catch (LifecycleException ignored) {
                // Best-effort stop
            }
            try {
                tomcat.destroy();
            } catch (LifecycleException ignored) {
                // Best-effort destroy
            }
            deleteRecursively(baseDir);
        }
    }

    /**
     * Starts embedded Tomcat 11.0.27 with optional {@link WsSci}, optional TLS connector, optional async filters,
     * and an async {@link DispatcherServlet} mapped to {@code /} under {@code contextPath}.
     *
     * @param contextPath Servlet context path ({@code ""} for root or {@code "/app"})
     * @param enableWebSocket whether to register Tomcat's {@link WsSci}
     * @param enableTls whether to also bind a loopback TLS connector
     * @param filters ordered map of filter name to filter instance (async-supported, mapped to {@code /*})
     * @param configClasses Spring configuration classes to register
     * @return running embedded host
     * @throws Exception if Tomcat or Spring startup fails
     */
    static RunningHost startHost(
            String contextPath,
            boolean enableWebSocket,
            boolean enableTls,
            Map<String, Filter> filters,
            Class<?>... configClasses) throws Exception {
        Path baseDir = Files.createTempDirectory("korda-signalr-tomcat-");
        Path docBase = Files.createDirectories(baseDir.resolve("docbase"));

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(baseDir.toString());
        Connector httpConnector = new Connector("org.apache.coyote.http11.Http11NioProtocol");
        httpConnector.setPort(0);
        httpConnector.setProperty("address", "127.0.0.1");
        tomcat.setConnector(httpConnector);

        Connector httpsConnector = null;
        SSLContext clientSsl = null;
        if (enableTls) {
            Path keystorePath = baseDir.resolve("localhost.p12");
            char[] password = "changeit".toCharArray();
            generateSelfSignedPkcs12(keystorePath, password);
            httpsConnector = new Connector("org.apache.coyote.http11.Http11NioProtocol");
            httpsConnector.setPort(0);
            httpsConnector.setScheme("https");
            httpsConnector.setSecure(true);
            httpsConnector.setProperty("address", "127.0.0.1");
            httpsConnector.setProperty("SSLEnabled", "true");
            SSLHostConfig sslHostConfig = new SSLHostConfig();
            SSLHostConfigCertificate cert = new SSLHostConfigCertificate(
                    sslHostConfig, SSLHostConfigCertificate.Type.RSA);
            cert.setCertificateKeystoreFile(keystorePath.toAbsolutePath().toString());
            cert.setCertificateKeystorePassword(new String(password));
            cert.setCertificateKeystoreType("PKCS12");
            sslHostConfig.addCertificate(cert);
            httpsConnector.addSslHostConfig(sslHostConfig);
            tomcat.getService().addConnector(httpsConnector);
            clientSsl = buildTrustingSslContext(keystorePath, password);
        }

        Context ctx = tomcat.addContext(contextPath, docBase.toString());
        if (enableWebSocket) {
            ctx.addServletContainerInitializer(new WsSci(), null);
        }

        AnnotationConfigWebApplicationContext springCtx = new AnnotationConfigWebApplicationContext();
        springCtx.setAllowBeanDefinitionOverriding(false);
        springCtx.register(configClasses);

        ctx.addServletContainerInitializer((classes, servletContext) -> {
            springCtx.setServletContext(servletContext);
            springCtx.refresh();
            servletContext.setAttribute(
                    org.springframework.web.context.WebApplicationContext.ROOT_WEB_APPLICATION_CONTEXT_ATTRIBUTE,
                    springCtx);

            if (filters != null) {
                for (Map.Entry<String, Filter> entry : filters.entrySet()) {
                    FilterRegistration.Dynamic reg = servletContext.addFilter(entry.getKey(), entry.getValue());
                    reg.setAsyncSupported(true);
                    reg.addMappingForUrlPatterns(
                            EnumSet.of(
                                    jakarta.servlet.DispatcherType.REQUEST,
                                    jakarta.servlet.DispatcherType.ASYNC),
                            false,
                            "/*");
                }
            }

            DispatcherServlet dispatcher = new DispatcherServlet(springCtx);
            ServletRegistration.Dynamic servlet = servletContext.addServlet("dispatcher", dispatcher);
            servlet.setLoadOnStartup(1);
            servlet.setAsyncSupported(true);
            servlet.addMapping("/");
        }, null);

        tomcat.start();
        int httpPort = httpConnector.getLocalPort();
        int httpsPort = httpsConnector != null ? httpsConnector.getLocalPort() : -1;
        return new RunningHost(tomcat, springCtx, baseDir, httpPort, httpsPort, clientSsl);
    }

    /**
     * Generates a temporary self-signed PKCS12 keystore using the active JDK 27 {@code keytool}.
     *
     * @param keystorePath destination keystore path
     * @param password keystore password
     * @throws Exception if {@code keytool} fails
     */
    private static void generateSelfSignedPkcs12(Path keystorePath, char[] password) throws Exception {
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        ProcessBuilder pb = new ProcessBuilder(
                keytool.toString(),
                "-genkeypair",
                "-alias", "localhost",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "2",
                "-storetype", "PKCS12",
                "-keystore", keystorePath.toAbsolutePath().toString(),
                "-storepass", new String(password),
                "-keypass", new String(password),
                "-dname", "CN=localhost",
                "-ext", "SAN=IP:127.0.0.1,DNS:localhost");
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = process.waitFor();
        if (code != 0) {
            throw new IllegalStateException("keytool failed with exit " + code + ": " + output);
        }
    }

    /**
     * Builds a client {@link SSLContext} trusting the generated temporary PKCS12 keystore.
     *
     * @param keystorePath keystore path
     * @param password keystore password
     * @return initialized client SSL context
     * @throws Exception if keystore loading fails
     */
    private static SSLContext buildTrustingSslContext(Path keystorePath, char[] password) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystorePath)) {
            ks.load(in, password);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, tmf.getTrustManagers(), RANDOM);
        return ssl;
    }

    /**
     * Generates a fresh valid canonical RFC 6455 16-byte Base64 {@code Sec-WebSocket-Key}.
     *
     * @return 24-character Base64 key
     */
    static String randomWebSocketKey() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * Parsed raw HTTP/1.1 response from a loopback socket.
     *
     * @param status HTTP status code
     * @param headers lowercased header names mapped to ordered header values
     * @param body exact response body bytes
     */
    record RawHttpResponse(int status, Map<String, List<String>> headers, byte[] body) {

        /**
         * Returns the first value for a case-insensitive header name, or {@code null} if absent.
         *
         * @param name header name
         * @return first value or {@code null}
         */
        String firstHeader(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
            return (values == null || values.isEmpty()) ? null : values.getFirst();
        }

        /**
         * Returns the response body decoded as UTF-8.
         *
         * @return UTF-8 body text
         */
        String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /**
     * Sends a raw HTTP/1.1 request over a fresh socket (HTTP or HTTPS) and reads the complete HTTP/1.1 response.
     *
     * @param socket open socket
     * @param rawHeaders raw request line and headers terminated by {@code \r\n\r\n}
     * @param body optional request body bytes
     * @return parsed raw HTTP response
     * @throws IOException if socket I/O fails
     */
    static RawHttpResponse sendRawHttp(Socket socket, String rawHeaders, byte[] body) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(rawHeaders.getBytes(StandardCharsets.ISO_8859_1));
        if (body != null && body.length > 0) {
            out.write(body);
        }
        out.flush();
        BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
        return readHttpResponse(in, true);
    }

    /**
     * Reads HTTP/1.1 status line, headers, and optionally the entity body from {@code in}.
     *
     * @param in buffered input stream
     * @param readBody whether to read the response body (false for 101 WebSocket or streaming SSE)
     * @return parsed HTTP response
     * @throws IOException if EOF or malformed HTTP occurs
     */
    static RawHttpResponse readHttpResponse(BufferedInputStream in, boolean readBody) throws IOException {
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
                headers.computeIfAbsent(name, k -> new ArrayList<>()).add(val);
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
        return new RawHttpResponse(status, headers, body);
    }

    /**
     * Reads one CRLF-terminated ASCII line from {@code in}.
     *
     * @param in input stream
     * @return line without trailing CRLF, or {@code null} on immediate EOF
     * @throws IOException on I/O failure
     */
    static String readCrlfLine(InputStream in) throws IOException {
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
     * Decodes an HTTP/1.1 chunked transfer-encoded response body.
     *
     * @param in input stream positioned at the first chunk header
     * @return reassembled body bytes
     * @throws IOException on EOF or malformed chunk framing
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
                // Consume trailing headers until blank line
                while (true) {
                    String trailer = readCrlfLine(in);
                    if (trailer == null || trailer.isEmpty()) {
                        break;
                    }
                }
                return out.toByteArray();
            }
            byte[] chunk = in.readNBytes(size);
            if (chunk.length != size) {
                throw new IOException("Truncated chunk payload");
            }
            out.writeBytes(chunk);
            readCrlfLine(in); // trailing CRLF after chunk payload
        }
    }

    /**
     * Writes one client-masked RFC 6455 WebSocket frame (supporting arbitrary fragmentation opcodes).
     *
     * @param out socket output stream
     * @param fin FIN bit
     * @param opcode RFC 6455 opcode (0=continuation, 1=text, 2=binary, 8=close, 9=ping, 10=pong)
     * @param payload unmasked payload bytes
     * @throws IOException on write error
     */
    static void writeWsClientFrame(OutputStream out, boolean fin, int opcode, byte[] payload) throws IOException {
        int b0 = (fin ? 0x80 : 0x00) | (opcode & 0x0F);
        out.write(b0);
        int len = payload.length;
        if (len <= 125) {
            out.write(0x80 | len);
        } else if (len <= 65_535) {
            out.write(0x80 | 126);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(0x80 | 127);
            long longLen = len;
            for (int shift = 56; shift >= 0; shift -= 8) {
                out.write((int) ((longLen >>> shift) & 0xFFL));
            }
        }
        byte[] mask = new byte[] {0x12, 0x34, 0x56, 0x78};
        out.write(mask);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) {
            masked[i] = (byte) (payload[i] ^ mask[i & 3]);
        }
        out.write(masked);
        out.flush();
    }

    /**
     * Decoded RFC 6455 server WebSocket frame.
     *
     * @param fin FIN bit
     * @param opcode frame opcode
     * @param payload frame payload bytes
     */
    record WsFrame(boolean fin, int opcode, byte[] payload) {

        /**
         * Returns the payload decoded as UTF-8.
         *
         * @return UTF-8 string
         */
        String payloadText() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    /**
     * Reads one unmasked RFC 6455 server WebSocket frame from {@code in}.
     *
     * @param in buffered socket input stream
     * @return decoded frame
     * @throws IOException on EOF or protocol error
     */
    static WsFrame readWsServerFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) {
            throw new IOException("EOF reading WebSocket frame");
        }
        int b1 = in.read();
        if (b1 < 0) {
            throw new IOException("EOF reading WebSocket frame length");
        }
        boolean fin = (b0 & 0x80) != 0;
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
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
        byte[] mask = masked ? in.readNBytes(4) : null;
        byte[] payload = in.readNBytes((int) len);
        if (payload.length != len) {
            throw new IOException("Truncated WebSocket frame payload");
        }
        if (mask != null) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i & 3];
            }
        }
        return new WsFrame(fin, opcode, payload);
    }

    /**
     * Extracts a JSON string property value from a compact SignalR negotiate or refresh JSON object.
     *
     * @param json compact JSON response body
     * @param key JSON property name
     * @return string value, or {@code null} if absent
     */
    static String extractJsonString(String json, String key) {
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
     * Recursively deletes a temporary directory tree on cleanup.
     *
     * @param root directory to remove
     */
    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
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
