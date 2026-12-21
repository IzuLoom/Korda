package lab.raw;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Standalone Java 27 raw SignalR protocol peer operating directly over loopback TCP/TLS sockets
 * for HTTP, Server-Sent Events, Long Polling, and WebSocket without using any official SignalR client.
 * Supports byte-level fragmentation, coalescing, malformed framing injection, raw protocol handshakes,
 * and ungraceful socket aborts while strictly enforcing loopback targets and TLS certificate validation.
 */
public final class RawPeer {
    /** RFC 6455 WebSocket accept GUID constant. */
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    /** Cryptographic PRNG for WebSocket keys and masking keys. */
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Validated loopback target server base URI. */
    private final URI baseUri;
    /** Verified client TLS context for HTTPS/WSS targets. */
    private final SSLContext sslContext;

    /**
     * Creates a raw peer targeting a validated loopback HTTP or HTTPS server.
     *
     * @param baseUri loopback server base URI
     * @param sslContext verified TLS context (null uses system default)
     * @throws GeneralSecurityException if default SSLContext lookup fails
     */
    public RawPeer(URI baseUri, SSLContext sslContext) throws GeneralSecurityException {
        this.baseUri = LoopbackTls.requireLoopbackUri(baseUri);
        this.sslContext = sslContext != null ? sslContext : SSLContext.getDefault();
    }

    /**
     * Returns the validated loopback base URI targeted by this peer.
     *
     * @return loopback base URI
     */
    public URI baseUri() {
        return baseUri;
    }

    /**
     * Immutable raw HTTP/1.1 response captured from a direct loopback request.
     *
     * @param status HTTP status code
     * @param reason HTTP reason phrase
     * @param headers lowercase-keyed response headers
     * @param body exact response payload bytes
     */
    public record HttpResponseData(
            int status,
            String reason,
            Map<String, String> headers,
            byte[] body) {
        /**
         * Defensively clones body bytes and freezes headers.
         *
         * @param status HTTP status code
         * @param reason reason phrase
         * @param headers response headers
         * @param body response body bytes
         */
        public HttpResponseData {
            headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
            body = body == null ? new byte[0] : body.clone();
        }

        /**
         * Returns a defensive copy of the response body bytes.
         *
         * @return response body bytes
         */
        @Override
        public byte[] body() {
            return body.clone();
        }

        /**
         * Decodes the response body as UTF-8 text.
         *
         * @return UTF-8 body string
         */
        public String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }

        /**
         * Parses the response body strictly as a JSON object.
         *
         * @return parsed JSON map
         */
        public Map<String, Object> bodyJson() {
            return RawJson.parseObjectUtf8(body);
        }

        /**
         * Looks up a response header case-insensitively.
         *
         * @param name header name
         * @return header value or null
         */
        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    /**
     * Parsed SignalR HTTP negotiate response preserving exact returned fields.
     *
     * @param httpStatus HTTP status code returned by {@code POST /negotiate}
     * @param negotiateVersion negotiated version (0 or 1, or null on error)
     * @param connectionId public connection identifier or null
     * @param connectionToken private v1 connection token or null
     * @param useStatefulReconnect stateful reconnect flag if advertised
     * @param tokenLifetimeSeconds optional authentication token lifetime hint
     * @param error negotiation error string when present
     * @param rawJson complete parsed JSON object
     */
    public record NegotiateResult(
            int httpStatus,
            Integer negotiateVersion,
            String connectionId,
            String connectionToken,
            Boolean useStatefulReconnect,
            Long tokenLifetimeSeconds,
            String error,
            Map<String, Object> rawJson) {
        /**
         * Returns the transport lookup key required on subsequent HTTP/WS requests ({@code connectionToken} for v1,
         * {@code connectionId} for v0).
         *
         * @return active transport identifier
         */
        public String transportId() {
            return connectionToken != null ? connectionToken : connectionId;
        }
    }

    /**
     * Executes a single raw HTTP/1.1 request over a fresh loopback socket with optional body and headers.
     *
     * @param method HTTP method (e.g., {@code GET}, {@code POST}, {@code DELETE}, {@code PUT})
     * @param pathAndQuery request path and optional query string starting with {@code /}
     * @param headers optional additional request headers
     * @param body optional request body bytes (null for empty)
     * @param timeoutMs socket read timeout in milliseconds
     * @return captured {@link HttpResponseData}
     * @throws IOException if the connection or HTTP framing fails
     */
    public HttpResponseData httpRequest(
            String method,
            String pathAndQuery,
            Map<String, String> headers,
            byte[] body,
            int timeoutMs) throws IOException {
        byte[] payload = body == null ? new byte[0] : body;
        try (Socket socket = openSocket(timeoutMs)) {
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            StringBuilder sb = new StringBuilder(256);
            sb.append(method).append(' ').append(pathAndQuery).append(" HTTP/1.1\r\n");
            sb.append("Host: ").append(baseUri.getHost()).append(':').append(baseUri.getPort()).append("\r\n");
            sb.append("Connection: close\r\n");
            boolean hasContentLength = false;
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    if ("content-length".equalsIgnoreCase(entry.getKey())) {
                        hasContentLength = true;
                    }
                    sb.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
                }
            }
            if (!hasContentLength && (payload.length > 0 || "POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method))) {
                sb.append("Content-Length: ").append(payload.length).append("\r\n");
            }
            sb.append("\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (payload.length > 0) {
                out.write(payload);
            }
            out.flush();
            return readHttpResponse(method, in);
        }
    }

    /**
     * Issues a SignalR {@code POST <hubPath>/negotiate} request with optional version, stateful reconnect flag, and bearer token.
     *
     * @param hubPath hub route starting with {@code /}
     * @param negotiateVersion raw {@code negotiateVersion} query value, or null to omit
     * @param useStatefulReconnect true to append {@code useStatefulReconnect=true}
     * @param bearerToken optional bearer token for {@code Authorization} header
     * @return parsed {@link NegotiateResult}
     * @throws IOException if the HTTP request fails
     */
    public NegotiateResult negotiate(
            String hubPath,
            String negotiateVersion,
            boolean useStatefulReconnect,
            String bearerToken) throws IOException {
        StringBuilder path = new StringBuilder(hubPath).append("/negotiate");
        List<String> query = new ArrayList<>();
        if (negotiateVersion != null) {
            query.add("negotiateVersion=" + urlEncode(negotiateVersion));
        }
        if (useStatefulReconnect) {
            query.add("useStatefulReconnect=true");
        }
        if (!query.isEmpty()) {
            path.append('?').append(String.join("&", query));
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (bearerToken != null) {
            headers.put("Authorization", "Bearer " + bearerToken);
        }
        HttpResponseData resp = httpRequest("POST", path.toString(), headers, new byte[0], 10_000);
        Map<String, Object> json = resp.body().length > 0 && resp.header("content-type") != null
                && resp.header("content-type").contains("json")
            ? resp.bodyJson()
            : Map.of();
        return new NegotiateResult(
            resp.status(),
            RawJson.optionalInt(json, "negotiateVersion"),
            RawJson.optionalString(json, "connectionId"),
            RawJson.optionalString(json, "connectionToken"),
            RawJson.optionalBoolean(json, "useStatefulReconnect"),
            RawJson.optionalLong(json, "tokenLifetimeSeconds"),
            RawJson.optionalString(json, "error"),
            json
        );
    }

    /**
     * Opens a raw RFC 6455 WebSocket connection to the specified hub path and optional connection ID.
     *
     * @param hubPath hub route starting with {@code /}
     * @param connectionKey optional {@code id} query value (null for direct SkipNegotiation WS)
     * @param bearerToken optional bearer token sent in {@code Authorization} header
     * @param timeoutMs socket read timeout in milliseconds
     * @return connected {@link RawWebSocketSession}
     * @throws IOException if the HTTP upgrade does not return 101 Switching Protocols
     */
    public RawWebSocketSession openWebSocket(
            String hubPath,
            String connectionKey,
            String bearerToken,
            int timeoutMs) throws IOException {
        String path = connectionKey == null
            ? hubPath
            : hubPath + "?id=" + urlEncode(connectionKey);
        return openWebSocketRawPath(path, bearerToken, timeoutMs);
    }

    /**
     * Opens a raw RFC 6455 WebSocket connection using an exact path-and-query string.
     *
     * @param pathAndQuery exact request target starting with {@code /}
     * @param bearerToken optional bearer token
     * @param timeoutMs socket timeout in milliseconds
     * @return connected {@link RawWebSocketSession}
     * @throws IOException if the upgrade fails
     */
    public RawWebSocketSession openWebSocketRawPath(
            String pathAndQuery,
            String bearerToken,
            int timeoutMs) throws IOException {
        Socket socket = openSocket(timeoutMs);
        try {
            byte[] keyBytes = new byte[16];
            RANDOM.nextBytes(keyBytes);
            String wsKey = Base64.getEncoder().encodeToString(keyBytes);
            StringBuilder sb = new StringBuilder(256);
            sb.append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n");
            sb.append("Host: ").append(baseUri.getHost()).append(':').append(baseUri.getPort()).append("\r\n");
            sb.append("Upgrade: websocket\r\n");
            sb.append("Connection: Upgrade\r\n");
            sb.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
            sb.append("Sec-WebSocket-Version: 13\r\n");
            if (bearerToken != null) {
                sb.append("Authorization: Bearer ").append(bearerToken).append("\r\n");
            }
            sb.append("\r\n");
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            HttpHead head = readHttpHead(in);
            int status = head.statusCode();
            if (status != 101) {
                socket.close();
                throw new HttpStatusException(status, head.reasonPhrase(), head.headers);
            }
            String expectedAccept = computeWsAccept(wsKey);
            String actualAccept = head.headers.get("sec-websocket-accept");
            if (!expectedAccept.equals(actualAccept)) {
                socket.close();
                throw new IOException("Invalid Sec-WebSocket-Accept header");
            }
            return new RawWebSocketSession(socket, in, out, head.headers);
        } catch (IOException ex) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Already closed.
            }
            throw ex;
        }
    }

    /**
     * Opens a raw Server-Sent Events HTTP GET stream to the specified hub path and transport key.
     *
     * @param hubPath hub route starting with {@code /}
     * @param connectionKey transport lookup key ({@code id})
     * @param bearerToken optional bearer token
     * @param timeoutMs socket read timeout in milliseconds
     * @return open {@link RawSseSession}
     * @throws IOException if the stream fails to open or returns a non-200 status
     */
    public RawSseSession openSse(
            String hubPath,
            String connectionKey,
            String bearerToken,
            int timeoutMs) throws IOException {
        Socket socket = openSocket(timeoutMs);
        try {
            String path = hubPath + "?id=" + urlEncode(connectionKey);
            StringBuilder sb = new StringBuilder(256);
            sb.append("GET ").append(path).append(" HTTP/1.1\r\n");
            sb.append("Host: ").append(baseUri.getHost()).append(':').append(baseUri.getPort()).append("\r\n");
            sb.append("Accept: text/event-stream\r\n");
            sb.append("Connection: close\r\n");
            if (bearerToken != null) {
                sb.append("Authorization: Bearer ").append(bearerToken).append("\r\n");
            }
            sb.append("\r\n");
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            HttpHead head = readHttpHead(in);
            int status = head.statusCode();
            if (status != 200) {
                socket.close();
                throw new HttpStatusException(status, head.reasonPhrase(), head.headers);
            }
            boolean chunked = head.headers.getOrDefault("transfer-encoding", "")
                .toLowerCase(Locale.ROOT).contains("chunked");
            return new RawSseSession(this, hubPath, connectionKey, bearerToken, socket, in, head.headers, chunked);
        } catch (IOException ex) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Already closed.
            }
            throw ex;
        }
    }

    /**
     * Issues a single Long Polling {@code GET <hubPath>?id=<key>} poll request.
     *
     * @param hubPath hub route starting with {@code /}
     * @param connectionKey transport lookup key
     * @param bearerToken optional bearer token
     * @param timeoutMs read timeout in milliseconds
     * @return captured {@link HttpResponseData}
     * @throws IOException if the poll fails
     */
    public HttpResponseData longPollGet(
            String hubPath,
            String connectionKey,
            String bearerToken,
            int timeoutMs) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        if (bearerToken != null) {
            headers.put("Authorization", "Bearer " + bearerToken);
        }
        return httpRequest("GET", hubPath + "?id=" + urlEncode(connectionKey), headers, new byte[0], timeoutMs);
    }

    /**
     * Issues a {@code POST <hubPath>?id=<key>} send request for SSE or Long Polling.
     *
     * @param hubPath hub route starting with {@code /}
     * @param connectionKey transport lookup key
     * @param payload raw SignalR frame bytes to send
     * @param bearerToken optional bearer token
     * @param timeoutMs socket timeout in milliseconds
     * @return captured {@link HttpResponseData}
     * @throws IOException if the POST fails
     */
    public HttpResponseData transportPost(
            String hubPath,
            String connectionKey,
            byte[] payload,
            String bearerToken,
            int timeoutMs) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/octet-stream");
        if (bearerToken != null) {
            headers.put("Authorization", "Bearer " + bearerToken);
        }
        return httpRequest("POST", hubPath + "?id=" + urlEncode(connectionKey), headers, payload, timeoutMs);
    }

    /**
     * Issues a {@code DELETE <hubPath>?id=<key>} termination request for Long Polling.
     *
     * @param hubPath hub route starting with {@code /}
     * @param connectionKey transport lookup key
     * @param bearerToken optional bearer token
     * @param timeoutMs socket timeout in milliseconds
     * @return captured {@link HttpResponseData}
     * @throws IOException if the DELETE fails
     */
    public HttpResponseData transportDelete(
            String hubPath,
            String connectionKey,
            String bearerToken,
            int timeoutMs) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        if (bearerToken != null) {
            headers.put("Authorization", "Bearer " + bearerToken);
        }
        return httpRequest("DELETE", hubPath + "?id=" + urlEncode(connectionKey), headers, new byte[0], timeoutMs);
    }

    /**
     * Issues an authentication refresh request {@code POST <hubPath>/refresh}, supplying both the
     * {@code X-SignalR-Connection-Token} header (required by ASP.NET Core 11.0.1) and {@code ?id=} query parameter
     * when {@code connectionKey} is provided.
     *
     * @param hubPath hub route (e.g., {@code /authRefreshHub})
     * @param connectionKey private v1 connection token (or null to omit token)
     * @param bearerToken authenticated bearer token
     * @param timeoutMs socket timeout in milliseconds
     * @return captured {@link HttpResponseData}
     * @throws IOException if the request fails
     */
    public HttpResponseData refreshAuth(
            String hubPath,
            String connectionKey,
            String bearerToken,
            int timeoutMs) throws IOException {
        String path = connectionKey == null
            ? hubPath + "/refresh"
            : hubPath + "/refresh?id=" + urlEncode(connectionKey);
        Map<String, String> headers = new LinkedHashMap<>();
        if (connectionKey != null) {
            headers.put("X-SignalR-Connection-Token", connectionKey);
        }
        if (bearerToken != null) {
            headers.put("Authorization", "Bearer " + bearerToken);
        }
        return httpRequest("POST", path, headers, new byte[0], timeoutMs);
    }

    /**
     * Opens a loopback TCP or verified TLS socket to {@link #baseUri}.
     *
     * @param timeoutMs socket read timeout in milliseconds
     * @return connected socket
     * @throws IOException if connection or TLS handshake fails
     */
    private Socket openSocket(int timeoutMs) throws IOException {
        boolean tls = "https".equalsIgnoreCase(baseUri.getScheme()) || "wss".equalsIgnoreCase(baseUri.getScheme());
        Socket socket;
        if (tls) {
            SSLSocket ssl = (SSLSocket) sslContext.getSocketFactory()
                .createSocket(baseUri.getHost(), baseUri.getPort());
            LoopbackTls.enableStrictHostnameVerification(ssl);
            ssl.setTcpNoDelay(true);
            ssl.setSoTimeout(timeoutMs);
            ssl.startHandshake();
            socket = ssl;
        } else {
            socket = new Socket(baseUri.getHost(), baseUri.getPort());
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(timeoutMs);
        }
        return socket;
    }

    /**
     * Computes the RFC 6455 {@code Sec-WebSocket-Accept} digest for a client WebSocket key.
     *
     * @param wsKey Base64-encoded 16-byte client nonce
     * @return Base64-encoded SHA-1 accept value
     */
    private static String computeWsAccept(String wsKey) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((wsKey + WS_GUID).getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-1 unavailable for RFC 6455 handshake", ex);
        }
    }

    /**
     * URL-encodes a query parameter value using UTF-8.
     *
     * @param value raw parameter value
     * @return percent-encoded query value
     */
    public static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * Reads a complete HTTP/1.1 response head and body from an input stream.
     *
     * @param method request method (for HEAD/204 handling)
     * @param in socket input stream
     * @return captured {@link HttpResponseData}
     * @throws IOException if response reading fails
     */
    private static HttpResponseData readHttpResponse(String method, InputStream in) throws IOException {
        HttpHead head = readHttpHead(in);
        int status = head.statusCode();
        byte[] body;
        if ("HEAD".equalsIgnoreCase(method) || status == 204 || status == 304 || (status >= 100 && status < 200)) {
            body = new byte[0];
        } else if (head.headers.getOrDefault("transfer-encoding", "").toLowerCase(Locale.ROOT).contains("chunked")) {
            body = readChunkedBody(in);
        } else if (head.headers.containsKey("content-length")) {
            int len = Integer.parseInt(head.headers.get("content-length").trim());
            body = readExact(in, len);
        } else {
            body = in.readAllBytes();
        }
        return new HttpResponseData(status, head.reasonPhrase(), head.headers, body);
    }

    /**
     * Reads an HTTP/1.1 status line and header block up to {@code \r\n\r\n}.
     *
     * @param in socket input stream
     * @return parsed {@link HttpHead}
     * @throws IOException if EOF occurs before header completion
     */
    private static HttpHead readHttpHead(InputStream in) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream(512);
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("EOF while reading HTTP response headers");
            }
            raw.write(b);
            if (state == 0 && b == '\r') {
                state = 1;
            } else if (state == 1 && b == '\n') {
                state = 2;
            } else if (state == 2 && b == '\r') {
                state = 3;
            } else if (state == 3 && b == '\n') {
                break;
            } else {
                state = b == '\r' ? 1 : 0;
            }
        }
        String text = raw.toString(StandardCharsets.ISO_8859_1);
        String[] lines = text.split("\r\n");
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                String k = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String v = line.substring(colon + 1).trim();
                headers.merge(k, v, (a, bVal) -> a + ", " + bVal);
            }
        }
        return new HttpHead(lines[0], headers);
    }

    /**
     * Decodes a complete HTTP/1.1 chunked transfer-encoded response body.
     *
     * @param in socket input stream
     * @return reassembled body bytes
     * @throws IOException if chunk framing is truncated or invalid
     */
    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String line = readAsciiLine(in).trim();
            int semi = line.indexOf(';');
            if (semi >= 0) {
                line = line.substring(0, semi).trim();
            }
            int size = Integer.parseInt(line, 16);
            if (size == 0) {
                while (!readAsciiLine(in).isEmpty()) {
                    // Consume optional trailers until empty line.
                }
                return out.toByteArray();
            }
            out.writeBytes(readExact(in, size));
            readExact(in, 2); // trailing CRLF
        }
    }

    /**
     * Reads one CRLF- or LF-terminated ISO-8859-1 line without its line terminator.
     *
     * @param in source stream
     * @return line text
     * @throws IOException on EOF
     */
    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (buf.size() == 0) {
                    throw new EOFException("EOF reading line");
                }
                break;
            }
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                buf.write(b);
            }
        }
        return buf.toString(StandardCharsets.ISO_8859_1);
    }

    /**
     * Reads exactly {@code count} bytes from the input stream.
     *
     * @param in source stream
     * @param count exact number of bytes to read
     * @return read bytes
     * @throws IOException on premature EOF
     */
    private static byte[] readExact(InputStream in, int count) throws IOException {
        byte[] out = new byte[count];
        int off = 0;
        while (off < count) {
            int n = in.read(out, off, count - off);
            if (n < 0) {
                throw new EOFException("Expected " + count + " bytes, received " + off);
            }
            off += n;
        }
        return out;
    }

    /** Exception carrying an unexpected non-success HTTP status code from a raw transport open. */
    public static final class HttpStatusException extends IOException {
        /** Explicit serialization version identifier. */
        private static final long serialVersionUID = 1L;
        /** Observed HTTP status code. */
        private final int statusCode;
        /** Observed lowercase-keyed HTTP response headers. */
        private final transient Map<String, String> headers;

        /**
         * Creates an HTTP status exception.
         *
         * @param statusCode HTTP status code
         * @param reason HTTP reason phrase
         * @param headers response headers
         */
        public HttpStatusException(int statusCode, String reason, Map<String, String> headers) {
            super("HTTP " + statusCode + " " + reason);
            this.statusCode = statusCode;
            this.headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        }

        /**
         * Returns the observed HTTP status code.
         *
         * @return HTTP status code
         */
        public int statusCode() {
            return statusCode;
        }

        /**
         * Returns the observed response headers.
         *
         * @return unmodifiable header map
         */
        public Map<String, String> headers() {
            return headers;
        }
    }

    /**
     * Parsed HTTP/1.1 response status line and headers.
     *
     * @param statusLine HTTP status line text
     * @param headers lowercase-keyed response headers
     */
    private record HttpHead(String statusLine, Map<String, String> headers) {
        /**
         * Extracts the numeric HTTP status code from {@link #statusLine}.
         *
         * @return HTTP status code
         */
        private int statusCode() {
            String[] parts = statusLine.split(" ", 3);
            return parts.length >= 2 ? Integer.parseInt(parts[1]) : 500;
        }

        /**
         * Extracts the HTTP reason phrase from {@link #statusLine}.
         *
         * @return reason phrase
         */
        private String reasonPhrase() {
            String[] parts = statusLine.split(" ", 3);
            return parts.length >= 3 ? parts[2] : "";
        }
    }

    /**
     * Raw RFC 6455 WebSocket session providing full byte-level control over text/binary frames,
     * arbitrary fragment splits, coalescing, raw SignalR frame decoding, and ungraceful TCP aborts.
     */
    public static final class RawWebSocketSession implements AutoCloseable {
        /** Underlying loopback socket. */
        private final Socket socket;
        /** Socket input stream. */
        private final InputStream in;
        /** Socket output stream. */
        private final OutputStream out;
        /** HTTP 101 upgrade response headers. */
        private final Map<String, String> upgradeHeaders;
        /** Incremental SignalR frame reassembler for server->client payloads. */
        private final SignalRFrame.StreamReassembler reassembler;
        /** Buffered decoded SignalR frames ready for retrieval. */
        private final Deque<SignalRFrame> pendingFrames = new ArrayDeque<>();
        /** Whether a WebSocket Close control frame was received from the server. */
        private boolean wsCloseReceived;
        /** Last observed WebSocket data opcode from server (1=Text, 2=Binary). */
        private int lastServerDataOpcode;

        /**
         * Wraps an already upgraded raw WebSocket socket.
         *
         * @param socket connected loopback socket
         * @param in socket input stream
         * @param out socket output stream
         * @param upgradeHeaders HTTP 101 response headers
         */
        private RawWebSocketSession(Socket socket, InputStream in, OutputStream out, Map<String, String> upgradeHeaders) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.upgradeHeaders = Collections.unmodifiableMap(new LinkedHashMap<>(upgradeHeaders));
            this.reassembler = new SignalRFrame.StreamReassembler(false, true, 0);
        }

        /**
         * Returns the HTTP 101 upgrade response headers.
         *
         * @return unmodifiable header map
         */
        public Map<String, String> upgradeHeaders() {
            return upgradeHeaders;
        }

        /**
         * Configures the inbound reassembler directly for MessagePack binary framing (used on replacement WS
         * connections where no second JSON handshake occurs).
         *
         * @param binaryMode true for MessagePack varint framing, false for JSON 0x1E
         */
        public void setInboundBinaryMode(boolean binaryMode) {
            reassembler.setBinaryMode(binaryMode);
        }

        /**
         * Sends a complete masked RFC 6455 Text (opcode=1) frame.
         *
         * @param payload UTF-8 bytes
         * @throws IOException if writing fails
         */
        public void sendTextBytes(byte[] payload) throws IOException {
            sendWsFrame(true, 1, payload);
        }

        /**
         * Sends a complete masked RFC 6455 Binary (opcode=2) frame.
         *
         * @param payload binary bytes
         * @throws IOException if writing fails
         */
        public void sendBinaryBytes(byte[] payload) throws IOException {
            sendWsFrame(true, 2, payload);
        }

        /**
         * Sends a payload split into explicit WebSocket continuation fragments with a flush after each fragment.
         *
         * @param opcode initial opcode (1=Text, 2=Binary)
         * @param payload complete payload bytes
         * @param splitSizes ordered fragment sizes (any trailing remainder is sent as the final fragment)
         * @throws IOException if writing fails
         */
        public void sendFragmented(int opcode, byte[] payload, int... splitSizes) throws IOException {
            List<byte[]> chunks = new ArrayList<>();
            int pos = 0;
            for (int size : splitSizes) {
                if (pos >= payload.length) {
                    break;
                }
                int end = Math.min(payload.length, pos + Math.max(1, size));
                chunks.add(Arrays.copyOfRange(payload, pos, end));
                pos = end;
            }
            if (pos < payload.length) {
                chunks.add(Arrays.copyOfRange(payload, pos, payload.length));
            }
            for (int i = 0; i < chunks.size(); i++) {
                boolean fin = (i == chunks.size() - 1);
                int op = (i == 0) ? opcode : 0;
                sendWsFrame(fin, op, chunks.get(i));
            }
        }

        /**
         * Sends a masked RFC 6455 Close control frame (opcode=8) with status 1000.
         *
         * @throws IOException if writing fails
         */
        public void sendWsCloseNormal() throws IOException {
            sendWsFrame(true, 8, new byte[] { 0x03, (byte) 0xE8 });
        }

        /**
         * Sends one masked RFC 6455 WebSocket frame and flushes immediately.
         *
         * @param fin FIN bit
         * @param opcode RFC 6455 opcode
         * @param payload unmasked payload bytes
         * @throws IOException if writing fails
         */
        public void sendWsFrame(boolean fin, int opcode, byte[] payload) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(payload.length + 14);
            buf.write((fin ? 0x80 : 0x00) | (opcode & 0x0F));
            int len = payload.length;
            if (len <= 125) {
                buf.write(0x80 | len);
            } else if (len <= 0xFFFF) {
                buf.write(0x80 | 126);
                buf.write((len >>> 8) & 0xFF);
                buf.write(len & 0xFF);
            } else {
                buf.write(0x80 | 127);
                long l = len;
                for (int shift = 56; shift >= 0; shift -= 8) {
                    buf.write((int) ((l >>> shift) & 0xFF));
                }
            }
            byte[] mask = new byte[4];
            RANDOM.nextBytes(mask);
            buf.writeBytes(mask);
            for (int i = 0; i < len; i++) {
                buf.write(payload[i] ^ mask[i & 3]);
            }
            out.write(buf.toByteArray());
            out.flush();
        }

        /**
         * Reads the next complete SignalR frame from the server, returning null on clean EOF or WebSocket Close.
         * Automatically responds to WebSocket Ping control frames with Pong.
         *
         * @param timeoutMs read timeout in milliseconds
         * @return decoded {@link SignalRFrame} or null when the server closed the socket
         * @throws IOException on timeout or protocol error
         */
        public SignalRFrame readNextFrame(int timeoutMs) throws IOException {
            if (!pendingFrames.isEmpty()) {
                return pendingFrames.pollFirst();
            }
            socket.setSoTimeout(timeoutMs);
            while (pendingFrames.isEmpty()) {
                int b0 = in.read();
                if (b0 < 0) {
                    return null;
                }
                int b1 = in.read();
                if (b1 < 0) {
                    return null;
                }
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    byte[] ext = readExact(in, 2);
                    len = ((ext[0] & 0xFF) << 8) | (ext[1] & 0xFF);
                } else if (len == 127) {
                    byte[] ext = readExact(in, 8);
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        len = (len << 8) | (ext[i] & 0xFF);
                    }
                }
                byte[] mask = masked ? readExact(in, 4) : null;
                byte[] payload = readExact(in, (int) len);
                if (masked) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= mask[i & 3];
                    }
                }
                if (opcode == 8) {
                    wsCloseReceived = true;
                    return null;
                }
                if (opcode == 9) {
                    // Reply to WS Ping with WS Pong.
                    sendWsFrame(true, 10, payload);
                    continue;
                }
                if (opcode == 10) {
                    continue;
                }
                if (opcode == 1 || opcode == 2) {
                    lastServerDataOpcode = opcode;
                }
                if (opcode == 2) {
                    reassembler.expectBinaryAfterHandshake();
                }
                List<SignalRFrame> decoded = reassembler.feed(payload);
                pendingFrames.addAll(decoded);
            }
            return pendingFrames.pollFirst();
        }

        /**
         * Reads the next non-Ping SignalR frame from the server within the given deadline.
         *
         * @param timeoutMs overall deadline in milliseconds
         * @return next non-Ping {@link SignalRFrame} or null on close
         * @throws IOException on timeout or I/O error
         */
        public SignalRFrame readNextNonPing(int timeoutMs) throws IOException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) {
                    throw new SocketTimeoutException("Timed out waiting for non-Ping SignalR frame");
                }
                SignalRFrame frame = readNextFrame((int) rem);
                if (frame == null || frame.messageType() != SignalRFrame.TYPE_PING) {
                    return frame;
                }
            }
        }

        /**
         * Reports whether a WebSocket Close control frame was received from the server.
         *
         * @return true if server sent WS Close
         */
        public boolean wsCloseReceived() {
            return wsCloseReceived;
        }

        /**
         * Returns the last observed WebSocket data opcode from the server (1=Text, 2=Binary).
         *
         * @return last data opcode
         */
        public int lastServerDataOpcode() {
            return lastServerDataOpcode;
        }

        /**
         * Performs an ungraceful TCP abort ({@code SO_LINGER=0}) without sending any WebSocket Close frame.
         */
        public void abortUngraceful() {
            try {
                socket.setSoLinger(true, 0);
            } catch (IOException ignored) {
                // Best effort before close.
            }
            close();
        }

        /**
         * Closes the underlying TCP socket quietly.
         */
        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Already closed.
            }
        }
    }

    /**
     * Raw Server-Sent Events session verifying initial {@code :\r\n} comment emission, SSE headers,
     * unnamed event parsing, and paired HTTP POST uploads.
     */
    public static final class RawSseSession implements AutoCloseable {
        /** Owning peer used for paired POST requests. */
        private final RawPeer peer;
        /** Hub path. */
        private final String hubPath;
        /** Transport lookup identifier. */
        private final String connectionKey;
        /** Optional bearer token. */
        private final String bearerToken;
        /** Open SSE socket. */
        private final Socket socket;
        /** Decoded stream (de-chunked when Transfer-Encoding: chunked is active). */
        private final InputStream sseStream;
        /** HTTP 200 SSE response headers. */
        private final Map<String, String> headers;
        /** Incremental JSON SignalR frame reassembler. */
        private final SignalRFrame.StreamReassembler reassembler = new SignalRFrame.StreamReassembler(false, true, 0);
        /** Buffered SignalR frames extracted from SSE events. */
        private final Deque<SignalRFrame> pendingFrames = new ArrayDeque<>();

        /**
         * Creates a raw SSE session around an open HTTP 200 event stream.
         *
         * @param peer owning raw peer
         * @param hubPath hub route
         * @param connectionKey transport identifier
         * @param bearerToken optional bearer token
         * @param socket connected socket
         * @param rawIn raw socket input stream
         * @param headers HTTP 200 response headers
         * @param chunked true when HTTP response uses chunked transfer encoding
         */
        private RawSseSession(
                RawPeer peer,
                String hubPath,
                String connectionKey,
                String bearerToken,
                Socket socket,
                InputStream rawIn,
                Map<String, String> headers,
                boolean chunked) {
            this.peer = peer;
            this.hubPath = hubPath;
            this.connectionKey = connectionKey;
            this.bearerToken = bearerToken;
            this.socket = socket;
            this.sseStream = chunked ? new ChunkedInputStream(rawIn) : rawIn;
            this.headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        }

        /**
         * Returns the HTTP 200 SSE response headers.
         *
         * @return unmodifiable header map
         */
        public Map<String, String> headers() {
            return headers;
        }

        /**
         * Reads the initial SSE opening comment line (expected {@code :} followed by {@code \r\n}).
         *
         * @param timeoutMs read timeout in milliseconds
         * @return exact raw opening comment bytes including line ending
         * @throws IOException if the stream ends or times out before the opening comment
         */
        public byte[] readInitialComment(int timeoutMs) throws IOException {
            socket.setSoTimeout(timeoutMs);
            ByteArrayOutputStream line = new ByteArrayOutputStream(8);
            while (true) {
                int b = sseStream.read();
                if (b < 0) {
                    throw new EOFException("SSE stream ended before initial comment");
                }
                line.write(b);
                if (b == '\n') {
                    return line.toByteArray();
                }
            }
        }

        /**
         * Posts raw SignalR payload bytes to this active SSE connection.
         *
         * @param payload framed bytes to send
         * @return HTTP POST response
         * @throws IOException if the POST fails
         */
        public HttpResponseData post(byte[] payload) throws IOException {
            return peer.transportPost(hubPath, connectionKey, payload, bearerToken, 10_000);
        }

        /**
         * Reads the next complete SSE unnamed event and extracts its SignalR frame(s).
         *
         * @param timeoutMs read timeout in milliseconds
         * @return next decoded {@link SignalRFrame} or null on EOF
         * @throws IOException on timeout or I/O error
         */
        public SignalRFrame readNextFrame(int timeoutMs) throws IOException {
            if (!pendingFrames.isEmpty()) {
                return pendingFrames.pollFirst();
            }
            socket.setSoTimeout(timeoutMs);
            while (pendingFrames.isEmpty()) {
                byte[] eventPayload = readNextSseEventBytes();
                if (eventPayload == null) {
                    return null;
                }
                if (eventPayload.length == 0) {
                    continue;
                }
                pendingFrames.addAll(reassembler.feed(eventPayload));
            }
            return pendingFrames.pollFirst();
        }

        /**
         * Reads one SSE event block terminated by an empty line and reconstructs its payload bytes
         * by joining {@code data: } lines with LF.
         *
         * @return reconstructed event payload bytes, or null on stream EOF
         * @throws IOException on stream error
         */
        private byte[] readNextSseEventBytes() throws IOException {
            List<byte[]> dataLines = new ArrayList<>();
            while (true) {
                byte[] rawLine = readRawLineBytes();
                if (rawLine == null) {
                    if (dataLines.isEmpty()) {
                        return null;
                    }
                    break;
                }
                if (rawLine.length == 0) {
                    if (!dataLines.isEmpty()) {
                        break;
                    }
                    continue;
                }
                if (rawLine[0] == ':') {
                    continue;
                }
                if (rawLine.length >= 6 && rawLine[0] == 'd' && rawLine[1] == 'a' && rawLine[2] == 't'
                        && rawLine[3] == 'a' && rawLine[4] == ':' && rawLine[5] == ' ') {
                    dataLines.add(Arrays.copyOfRange(rawLine, 6, rawLine.length));
                } else if (rawLine.length >= 5 && rawLine[0] == 'd' && rawLine[1] == 'a' && rawLine[2] == 't'
                        && rawLine[3] == 'a' && rawLine[4] == ':') {
                    dataLines.add(Arrays.copyOfRange(rawLine, 5, rawLine.length));
                }
            }
            ByteArrayOutputStream joined = new ByteArrayOutputStream();
            for (int i = 0; i < dataLines.size(); i++) {
                if (i > 0) {
                    joined.write('\n');
                }
                joined.writeBytes(dataLines.get(i));
            }
            return joined.toByteArray();
        }

        /**
         * Reads one line of bytes from the SSE stream stripping trailing CR/LF.
         *
         * @return line bytes or null on EOF before any byte
         * @throws IOException on read error
         */
        private byte[] readRawLineBytes() throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
            while (true) {
                int b = sseStream.read();
                if (b < 0) {
                    return buf.size() == 0 ? null : buf.toByteArray();
                }
                if (b == '\n') {
                    byte[] arr = buf.toByteArray();
                    if (arr.length > 0 && arr[arr.length - 1] == '\r') {
                        return Arrays.copyOf(arr, arr.length - 1);
                    }
                    return arr;
                }
                buf.write(b);
            }
        }

        /**
         * Closes the SSE socket quietly.
         */
        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Already closed.
            }
        }
    }

    /** Streaming HTTP/1.1 chunked transfer-encoding decoder for live SSE streams. */
    private static final class ChunkedInputStream extends InputStream {
        /** Underlying socket stream. */
        private final InputStream raw;
        /** Bytes remaining in the current chunk. */
        private int remaining;
        /** True once the terminal zero-length chunk has been consumed. */
        private boolean eof;

        /**
         * Wraps a raw HTTP stream carrying chunked transfer encoding.
         *
         * @param raw underlying stream
         */
        private ChunkedInputStream(InputStream raw) {
            this.raw = raw;
        }

        /**
         * Reads the next decoded byte from the chunked stream.
         *
         * @return unsigned byte value or -1 at EOF
         * @throws IOException on framing or socket error
         */
        @Override
        public int read() throws IOException {
            if (eof) {
                return -1;
            }
            while (remaining == 0) {
                String sizeLine = readAsciiLine(raw).trim();
                int semi = sizeLine.indexOf(';');
                if (semi >= 0) {
                    sizeLine = sizeLine.substring(0, semi).trim();
                }
                if (sizeLine.isEmpty()) {
                    continue;
                }
                int chunkSize = Integer.parseInt(sizeLine, 16);
                if (chunkSize == 0) {
                    eof = true;
                    return -1;
                }
                remaining = chunkSize;
            }
            int b = raw.read();
            if (b < 0) {
                eof = true;
                return -1;
            }
            remaining--;
            if (remaining == 0) {
                // Consume trailing CRLF after chunk payload.
                int cr = raw.read();
                int lf = raw.read();
                if (cr < 0 || lf < 0) {
                    eof = true;
                }
            }
            return b;
        }
    }
}
