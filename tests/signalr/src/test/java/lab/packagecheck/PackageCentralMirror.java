package lab.packagecheck;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Run-private loopback Maven Central mirror proxy for SR-G01 package qualification.
 * Hard-denies {@code /io/github/izuloom/korda/}, traversal escapes, encoded slashes, backslashes,
 * and HTTP 3xx redirects while forwarding allowed external artifacts to Maven Central with
 * Google Maven Central fallback on HTTP 429 or 5xx and local attempt-scoped caching.
 */
public final class PackageCentralMirror implements AutoCloseable {
    /** Allowlisted primary upstream Maven Central repository. */
    private static final String PRIMARY_UPSTREAM = "https://repo1.maven.org/maven2";
    /** Allowlisted Google Maven Central mirror fallback for rate limits or transient 5xx. */
    private static final String FALLBACK_UPSTREAM = "https://maven-central.storage-download.googleapis.com/maven2";

    /** Bound loopback HTTP server. */
    private final HttpServer server;
    /** Upstream HTTP client rejecting redirects. */
    private final HttpClient client;
    /** Ordered upstream repository base URLs. */
    private final List<String> upstreams;
    /** Private on-disk cache inside the current attempt directory. */
    private final Path cacheDir;
    /** Count of denied attempts targeting {@code io.github.izuloom.korda} intercepted at loopback. */
    private final AtomicInteger kordaAttempts = new AtomicInteger();
    /** Count of requests targeting {@code io.github.izuloom.korda} forwarded to any external upstream (must remain 0). */
    private final AtomicInteger kordaUpstreamForwarded = new AtomicInteger();
    /** Count of forwarded external requests (including cache hits served over loopback HTTP). */
    private final AtomicInteger forwardedRequests = new AtomicInteger();

    /**
     * Starts a loopback Central mirror proxy caching fetched artifacts under {@code cacheDir}.
     *
     * @param cacheDir private writable cache directory under the attempt directory
     * @throws IOException if binding the loopback socket or creating cache directories fails
     */
    public PackageCentralMirror(Path cacheDir) throws IOException {
        this(cacheDir, List.of(PRIMARY_UPSTREAM, FALLBACK_UPSTREAM));
    }

    /**
     * Package-private constructor allowing unit tests to supply loopback mock upstreams
     * (for example, to test HTTP 3xx redirect rejection without external network traffic).
     *
     * @param cacheDir private writable cache directory
     * @param upstreams ordered upstream repository base URLs
     * @throws IOException if binding the loopback socket or creating cache directories fails
     */
    PackageCentralMirror(Path cacheDir, List<String> upstreams) throws IOException {
        this.cacheDir = cacheDir.toAbsolutePath().normalize();
        this.upstreams = List.copyOf(upstreams);
        Files.createDirectories(this.cacheDir);
        this.client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.setExecutor(Executors.newFixedThreadPool(4));
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    /**
     * Returns the base loopback URI of this proxy (e.g., {@code http://127.0.0.1:<port>}).
     *
     * @return loopback mirror base URI
     */
    public URI baseUri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    /**
     * Returns the number of requests targeting {@code io.github.izuloom.korda} intercepted and denied locally.
     *
     * @return denied Korda request count observed at the loopback mirror
     */
    public int kordaExternalRequestCount() {
        return kordaAttempts.get();
    }

    /**
     * Returns the number of requests targeting {@code io.github.izuloom.korda} forwarded to an external upstream.
     *
     * @return forwarded Korda upstream request count (must always remain 0)
     */
    public int kordaUpstreamForwardedCount() {
        return kordaUpstreamForwarded.get();
    }

    /**
     * Returns the total number of allowed external artifact requests handled by this mirror.
     *
     * @return forwarded request count
     */
    public int forwardedRequestCount() {
        return forwardedRequests.get();
    }

    /**
     * Stops the loopback HTTP mirror server and releases its worker threads.
     */
    @Override
    public void close() {
        server.stop(0);
        if (server.getExecutor() instanceof ExecutorService exec) {
            exec.shutdownNow();
        }
        client.shutdownNow();
    }

    /**
     * Handles one incoming Maven repository HTTP request, denying Korda group paths and unsafe escapes.
     *
     * @param exchange incoming HTTP exchange
     * @throws IOException if writing the response fails
     */
    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                sendEmpty(exchange, 405);
                return;
            }
            String rawPath = exchange.getRequestURI().getRawPath();
            String normalized = normalizeAndValidatePath(rawPath);
            if (normalized == null) {
                if (rawPath != null && rawPath.toLowerCase(Locale.ROOT).contains("izuloom")) {
                    kordaAttempts.incrementAndGet();
                }
                sendEmpty(exchange, 403);
                return;
            }
            if (normalized.startsWith("/io/github/izuloom/korda/")
                    || normalized.equals("/io/github/izuloom/korda")) {
                kordaAttempts.incrementAndGet();
                sendEmpty(exchange, 403);
                return;
            }

            forwardedRequests.incrementAndGet();
            Path cached = cacheDir.resolve(normalized.substring(1));
            if (Files.isRegularFile(cached)) {
                byte[] bytes = Files.readAllBytes(cached);
                sendBytes(exchange, 200, bytes, "HEAD".equalsIgnoreCase(method));
                return;
            }

            HttpResponse<byte[]> upstreamResp = fetchUpstream(normalized, "HEAD".equalsIgnoreCase(method));
            int status = upstreamResp.statusCode();
            if (status >= 300 && status < 400) {
                sendEmpty(exchange, 502);
                return;
            }
            if (status == 200 && !"HEAD".equalsIgnoreCase(method)) {
                byte[] body = upstreamResp.body();
                Files.createDirectories(cached.getParent());
                Path tmp = Files.createTempFile(cached.getParent(), ".dl-", ".tmp");
                Files.write(tmp, body);
                try {
                    Files.move(tmp, cached, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tmp);
                }
                sendBytes(exchange, 200, body, false);
                return;
            }
            sendBytes(exchange, status, upstreamResp.body() == null ? new byte[0] : upstreamResp.body(),
                "HEAD".equalsIgnoreCase(method));
        } catch (Exception ex) {
            sendEmpty(exchange, 502);
        } finally {
            exchange.close();
        }
    }

    /**
     * Fetches a validated repository path from configured upstreams, falling back on HTTP 429 or 5xx.
     *
     * @param normalizedPath validated leading-slash repository path
     * @param headOnly whether to issue a HEAD request
     * @return upstream HTTP response
     * @throws IOException if network I/O fails
     * @throws InterruptedException if interrupted while awaiting upstream
     */
    private HttpResponse<byte[]> fetchUpstream(String normalizedPath, boolean headOnly)
            throws IOException, InterruptedException {
        if (normalizedPath.toLowerCase(Locale.ROOT).contains("izuloom")) {
            kordaUpstreamForwarded.incrementAndGet();
            throw new IllegalStateException("Refusing to forward Korda group path upstream: " + normalizedPath);
        }
        HttpResponse<byte[]> last = null;
        for (String base : upstreams) {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(base + normalizedPath))
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "Korda-SignalR-Package-Mirror/1.0");
            if (headOnly) {
                req.method("HEAD", HttpRequest.BodyPublishers.noBody());
            } else {
                req.GET();
            }
            HttpResponse<byte[]> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            last = resp;
            if (resp.statusCode() != 429 && resp.statusCode() < 500) {
                return resp;
            }
        }
        return last;
    }

    /**
     * Validates and normalizes an incoming raw HTTP path, rejecting traversal, backslashes, encoded slashes,
     * encoded dots, empty segments, and control characters.
     *
     * @param rawPath raw URI path
     * @return normalized leading-slash path, or {@code null} if unsafe
     */
    static String normalizeAndValidatePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || !rawPath.startsWith("/")) {
            return null;
        }
        String lower = rawPath.toLowerCase(Locale.ROOT);
        if (lower.contains("%2f") || lower.contains("%5c") || lower.contains("%2e") || rawPath.contains("\\")) {
            return null;
        }
        String decoded;
        try {
            decoded = URLDecoder.decode(rawPath, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException badEscape) {
            return null;
        }
        if (decoded.contains("\\") || decoded.contains("//") || decoded.contains("%")
                || decoded.contains("?") || decoded.contains("#")) {
            return null;
        }
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return null;
            }
        }
        String[] segments = decoded.substring(1).split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return null;
            }
        }
        return decoded;
    }

    /**
     * Sends an empty HTTP response with the given status code.
     *
     * @param exchange HTTP exchange
     * @param status HTTP status code
     * @throws IOException if sending headers fails
     */
    private static void sendEmpty(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }

    /**
     * Sends an HTTP response with exact byte length (or no body for HEAD).
     *
     * @param exchange HTTP exchange
     * @param status HTTP status code
     * @param body response bytes
     * @param headOnly true for HEAD requests
     * @throws IOException if writing fails
     */
    private static void sendBytes(HttpExchange exchange, int status, byte[] body, boolean headOnly) throws IOException {
        if (headOnly || body.length == 0) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
}
