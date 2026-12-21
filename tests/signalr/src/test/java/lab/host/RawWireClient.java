package lab.host;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/**
 * Raw HTTP/1.1, WebSocket, and chunked-stream TCP/TLS wire probe client for SR-S02 boundary,
 * CORS/Origin, WebSocket refusal, body-size 413, stalled-chunk 408, and LP drain assertions.
 */
public final class RawWireClient {
    /** Secure random source for WebSocket masking keys and handshake keys. */
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Prevents instantiation of this utility class. */
    private RawWireClient() {}

    /**
     * Raw HTTP/1.1 response captured directly from a TCP or verified TLS socket.
     *
     * @param status HTTP status code
     * @param headers lowercased header name to list of values
     * @param body raw response entity bytes
     */
    public record RawHttpResponse(int status, Map<String, List<String>> headers, byte[] body) {
        /**
         * Returns the body decoded as UTF-8 text.
         *
         * @return UTF-8 body text
         */
        public String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }

        /**
         * Returns the first header value for a case-insensitive header name, or null if absent.
         *
         * @param name header name
         * @return first value or null
         */
        public String firstHeader(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
            return (values == null || values.isEmpty()) ? null : values.getFirst();
        }
    }

    /**
     * Opens a loopback TCP or verified private-CA TLS socket to the target URI.
     *
     * @param baseUri target loopback URI
     * @param sslContext optional client TLS context for {@code https}
     * @param timeoutMs socket read timeout in milliseconds
     * @return connected socket
     * @throws IOException if connecting or TLS handshake fails
     */
    public static Socket openSocket(URI baseUri, SSLContext sslContext, int timeoutMs) throws IOException {
        boolean tls = "https".equalsIgnoreCase(baseUri.getScheme());
        Socket socket;
        if (tls) {
            if (sslContext == null) {
                throw new IllegalArgumentException("HTTPS requires a verified SSLContext");
            }
            SSLSocket ssl = (SSLSocket) sslContext.getSocketFactory().createSocket();
            SSLParameters params = ssl.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(params);
            ssl.connect(new InetSocketAddress(baseUri.getHost(), baseUri.getPort()), 5_000);
            ssl.setSoTimeout(timeoutMs);
            ssl.startHandshake();
            socket = ssl;
        } else {
            socket = new Socket();
            socket.connect(new InetSocketAddress(baseUri.getHost(), baseUri.getPort()), 5_000);
            socket.setSoTimeout(timeoutMs);
        }
        return socket;
    }

    /**
     * Sends a raw HTTP/1.1 request (preserving exact request-target without URI normalization) and reads the response.
     *
     * @param baseUri target host base URI
     * @param sslContext optional TLS context for HTTPS
     * @param method HTTP method
     * @param rawTarget exact raw request target (path + optional query)
     * @param rawHeaders ordered list of exact header lines ({@code Name: value})
     * @param body optional fixed-length body bytes
     * @param timeoutMs socket read timeout in milliseconds
     * @return parsed raw HTTP response
     * @throws IOException if socket I/O fails
     */
    public static RawHttpResponse sendRawHttp(
            URI baseUri,
            SSLContext sslContext,
            String method,
            String rawTarget,
            List<String> rawHeaders,
            byte[] body,
            int timeoutMs) throws IOException {
        try (Socket socket = openSocket(baseUri, sslContext, timeoutMs)) {
            OutputStream out = socket.getOutputStream();
            StringBuilder head = new StringBuilder();
            head.append(method).append(' ').append(rawTarget).append(" HTTP/1.1\r\n");
            head.append("Host: ").append(baseUri.getHost()).append(':').append(baseUri.getPort()).append("\r\n");
            head.append("Connection: close\r\n");
            boolean hasContentLength = false;
            for (String h : rawHeaders) {
                head.append(h).append("\r\n");
                if (h.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    hasContentLength = true;
                }
            }
            if (body != null && body.length > 0 && !hasContentLength) {
                head.append("Content-Length: ").append(body.length).append("\r\n");
            } else if (!hasContentLength && ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method))) {
                head.append("Content-Length: 0\r\n");
            }
            head.append("\r\n");
            out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (body != null && body.length > 0) {
                out.write(body);
            }
            out.flush();
            return readHttpResponse(new BufferedInputStream(socket.getInputStream()), "HEAD".equalsIgnoreCase(method));
        }
    }

    /**
     * Sends a chunked POST request with an initial partial frame chunk and holds the connection open until
     * the server responds (exercising SR-S02 10-second active read timeout -> empty 408).
     *
     * @param baseUri target host base URI
     * @param sslContext optional TLS context for HTTPS
     * @param rawTarget exact raw request target
     * @param rawHeaders ordered request header lines
     * @param firstChunk initial chunk bytes written immediately
     * @param timeoutMs read timeout (must exceed 10 seconds, e.g., 16,000 ms)
     * @return raw HTTP response received on timeout
     * @throws IOException if socket I/O fails
     */
    public static RawHttpResponse sendStalledChunkedPost(
            URI baseUri,
            SSLContext sslContext,
            String rawTarget,
            List<String> rawHeaders,
            byte[] firstChunk,
            int timeoutMs) throws IOException {
        try (Socket socket = openSocket(baseUri, sslContext, timeoutMs)) {
            OutputStream out = socket.getOutputStream();
            StringBuilder head = new StringBuilder();
            head.append("POST ").append(rawTarget).append(" HTTP/1.1\r\n");
            head.append("Host: ").append(baseUri.getHost()).append(':').append(baseUri.getPort()).append("\r\n");
            head.append("Transfer-Encoding: chunked\r\n");
            for (String h : rawHeaders) {
                head.append(h).append("\r\n");
            }
            head.append("\r\n");
            out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            String sizeHex = Integer.toHexString(firstChunk.length) + "\r\n";
            out.write(sizeHex.getBytes(StandardCharsets.ISO_8859_1));
            out.write(firstChunk);
            out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return readHttpResponse(new BufferedInputStream(socket.getInputStream()), false);
        }
    }

    /**
     * Generates a fresh RFC 6455 16-byte Base64 {@code Sec-WebSocket-Key}.
     *
     * @return fresh Base64-encoded 16-byte WebSocket key
     */
    public static String freshWebSocketKey() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * Minimal raw RFC 6455 WebSocket session over a loopback TCP or verified TLS socket for direct SignalR frame probes.
     */
    public static final class RawWsClient implements AutoCloseable {
        /** Underlying socket. */
        private final Socket socket;
        /** Buffered input stream. */
        private final BufferedInputStream in;
        /** Raw output stream. */
        private final OutputStream out;
        /** HTTP 101 upgrade response headers. */
        private final RawHttpResponse upgradeResponse;

        /**
         * Wraps an already-upgraded WebSocket socket.
         *
         * @param socket connected socket
         * @param in buffered input stream
         * @param out output stream
         * @param upgradeResponse HTTP 101 response
         */
        private RawWsClient(Socket socket, BufferedInputStream in, OutputStream out, RawHttpResponse upgradeResponse) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.upgradeResponse = upgradeResponse;
        }

        /**
         * Attempts a WebSocket HTTP/1.1 upgrade and returns a live {@link RawWsClient} if status 101 succeeded.
         *
         * @param baseUri target host URI
         * @param sslContext optional verified TLS context
         * @param rawTarget exact raw request target
         * @param extraHeaders extra header lines (such as Authorization or Origin)
         * @param timeoutMs socket read timeout
         * @return upgraded WebSocket client
         * @throws IOException if upgrade fails or does not return HTTP 101
         */
        public static RawWsClient connect(
                URI baseUri,
                SSLContext sslContext,
                String rawTarget,
                List<String> extraHeaders,
                int timeoutMs) throws IOException {
            Socket sock = openSocket(baseUri, sslContext, timeoutMs);
            try {
                OutputStream out = sock.getOutputStream();
                StringBuilder req = new StringBuilder();
                req.append("GET ").append(rawTarget).append(" HTTP/1.1\r\n");
                req.append("Host: ").append(baseUri.getHost()).append(':').append(baseUri.getPort()).append("\r\n");
                req.append("Upgrade: websocket\r\n");
                req.append("Connection: Upgrade\r\n");
                req.append("Sec-WebSocket-Version: 13\r\n");
                req.append("Sec-WebSocket-Key: ").append(freshWebSocketKey()).append("\r\n");
                for (String h : extraHeaders) {
                    req.append(h).append("\r\n");
                }
                req.append("\r\n");
                out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
                RawHttpResponse resp = readHttpResponse(in, true);
                if (resp.status() != 101) {
                    sock.close();
                    throw new IOException("Expected WebSocket 101, got HTTP " + resp.status() + ": " + resp.bodyText());
                }
                return new RawWsClient(sock, in, out, resp);
            } catch (IOException ex) {
                sock.close();
                throw ex;
            }
        }

        /**
         * Returns the HTTP 101 upgrade response headers.
         *
         * @return upgrade response
         */
        public RawHttpResponse upgradeResponse() {
            return upgradeResponse;
        }

        /**
         * Sends one masked client-to-server UTF-8 text WebSocket frame.
         *
         * @param payload UTF-8 text payload
         * @throws IOException if writing fails
         */
        public void sendText(String payload) throws IOException {
            byte[] data = payload.getBytes(StandardCharsets.UTF_8);
            byte[] mask = new byte[4];
            RANDOM.nextBytes(mask);
            out.write(0x81);
            if (data.length <= 125) {
                out.write(0x80 | data.length);
            } else if (data.length <= 65535) {
                out.write(0x80 | 126);
                out.write((data.length >>> 8) & 0xFF);
                out.write(data.length & 0xFF);
            } else {
                throw new IllegalArgumentException("Payload too large for test frame");
            }
            out.write(mask);
            byte[] masked = new byte[data.length];
            for (int i = 0; i < data.length; i++) {
                masked[i] = (byte) (data[i] ^ mask[i & 3]);
            }
            out.write(masked);
            out.flush();
        }

        /**
         * Reads the next server-to-client UTF-8 text WebSocket message, responding to Ping frames automatically.
         *
         * @return decoded UTF-8 text message, or null on Close/EOF
         * @throws IOException if reading fails
         */
        public String readTextMessage() throws IOException {
            ByteArrayOutputStream assembled = new ByteArrayOutputStream();
            while (true) {
                int b0 = in.read();
                if (b0 < 0) {
                    return null;
                }
                int b1 = in.read();
                if (b1 < 0) {
                    return null;
                }
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                long len = b1 & 0x7F;
                if (len == 126) {
                    int h = in.read();
                    int l = in.read();
                    len = ((h & 0xFF) << 8) | (l & 0xFF);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        len = (len << 8) | (in.read() & 0xFF);
                    }
                }
                byte[] payload = in.readNBytes((int) len);
                if (opcode == 0x8) {
                    return null;
                }
                if (opcode == 0x9) {
                    // Reply with masked Pong.
                    byte[] mask = new byte[4];
                    RANDOM.nextBytes(mask);
                    out.write(0x8A);
                    out.write(0x80 | payload.length);
                    out.write(mask);
                    for (int i = 0; i < payload.length; i++) {
                        out.write(payload[i] ^ mask[i & 3]);
                    }
                    out.flush();
                    continue;
                }
                assembled.write(payload);
                if (fin) {
                    return assembled.toString(StandardCharsets.UTF_8);
                }
            }
        }

        /** Closes the underlying WebSocket TCP/TLS socket. */
        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    /**
     * Reads one HTTP/1.1 response (status line, headers, and entity body when applicable) from {@code in}.
     *
     * @param in buffered socket input stream
     * @param noBody true for HEAD or 101 Upgrade where no HTTP entity follows headers
     * @return parsed raw HTTP response
     * @throws IOException if parsing or reading fails
     */
    private static RawHttpResponse readHttpResponse(BufferedInputStream in, boolean noBody) throws IOException {
        String statusLine = readLine(in);
        if (statusLine == null || !statusLine.startsWith("HTTP/")) {
            throw new IOException("Malformed HTTP status line: " + statusLine);
        }
        String[] parts = statusLine.split(" ", 3);
        int status = Integer.parseInt(parts[1]);

        Map<String, List<String>> headers = new LinkedHashMap<>();
        while (true) {
            String line = readLine(in);
            if (line == null || line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String val = line.substring(colon + 1).trim();
                headers.computeIfAbsent(name, ignored -> new java.util.ArrayList<>()).add(val);
            }
        }

        if (noBody || status == 101 || status == 204 || status == 304) {
            return new RawHttpResponse(status, headers, new byte[0]);
        }

        List<String> te = headers.get("transfer-encoding");
        if (te != null && te.stream().anyMatch(v -> v.toLowerCase(Locale.ROOT).contains("chunked"))) {
            return new RawHttpResponse(status, headers, readChunkedBody(in));
        }

        List<String> cl = headers.get("content-length");
        if (cl != null && !cl.isEmpty()) {
            int length = Integer.parseInt(cl.getFirst().trim());
            byte[] body = in.readNBytes(length);
            return new RawHttpResponse(status, headers, body);
        }

        byte[] body = in.readAllBytes();
        return new RawHttpResponse(status, headers, body);
    }

    /**
     * Decodes an HTTP/1.1 chunked transfer-encoded response body.
     *
     * @param in buffered input stream
     * @return decoded entity bytes
     * @throws IOException if chunk decoding fails
     */
    private static byte[] readChunkedBody(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) {
                break;
            }
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int size = Integer.parseInt(hex, 16);
            if (size == 0) {
                while (true) {
                    String trailer = readLine(in);
                    if (trailer == null || trailer.isEmpty()) {
                        break;
                    }
                }
                break;
            }
            out.write(in.readNBytes(size));
            readLine(in);
        }
        return out.toByteArray();
    }

    /**
     * Reads one CRLF-terminated ASCII header line from an input stream.
     *
     * @param in input stream
     * @return line text without CRLF, or null on EOF
     * @throws IOException if reading fails
     */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                byte[] arr = buf.toByteArray();
                int len = arr.length;
                if (len > 0 && arr[len - 1] == '\r') {
                    len--;
                }
                return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
            }
            buf.write(b);
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.ISO_8859_1);
    }
}
