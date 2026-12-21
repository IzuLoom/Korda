package lab.runner;

import com.sun.management.OperatingSystemMXBean;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.JvmIdentity;
import lab.bootstrap.ProcessLauncher;
import lab.bootstrap.RoleChallenge;
import lab.bootstrap.RunManifest;
import lab.bootstrap.WorkRoots;

/**
 * Self-contained SR-ACCEPT coordinator support built solely on JDK 27 and {@code lab.bootstrap.*}.
 * Provides SR-G02 CPU/memory budgeting, a loopback Central mirror denying {@code io.github.izuloom.korda},
 * per-attempt OpenSSL test TLS CAs, disposable builds for .NET, TypeScript, raw peer, and Spring hosts,
 * challenged host/relay lifecycle management, secret redaction, and atomic evidence/receipt writers.
 */
public final class LabWorkspaceSupport {
    /** Primary allowlisted upstream Maven Central repository. */
    private static final String PRIMARY_CENTRAL = "https://repo1.maven.org/maven2";
    /** Fallback Google Maven Central mirror used on HTTP 429 or 5xx responses. */
    private static final String FALLBACK_CENTRAL = "https://maven-central.storage-download.googleapis.com/maven2";
    /** Secure RNG for per-process nonces and secrets. */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Lowercase hexadecimal encoder. */
    private static final HexFormat LOWER_HEX = HexFormat.of();
    /** Regex extracting PEM certificate blocks. */
    private static final Pattern CERT_PEM = Pattern.compile(
        "-----BEGIN CERTIFICATE-----\\s*(.*?)\\s*-----END CERTIFICATE-----", Pattern.DOTALL);
    /** Regex matching query parameters carrying tokens or session identifiers. */
    private static final Pattern QUERY_SECRET = Pattern.compile(
        "(?i)([?&](?:access_token|id|token|code)=)[^&\\s\"'`]+");
    /** Regex matching HTTP Authorization Bearer tokens. */
    private static final Pattern BEARER_SECRET = Pattern.compile(
        "(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]+");
    /** Regex matching lab/relay control token headers. */
    private static final Pattern CONTROL_HEADER_SECRET = Pattern.compile(
        "(?i)(X-(?:Lab|Relay)-Control-Token\\s*[:=]\\s*)[^\\r\\n]+");

    /** Prevents instantiation of this coordinator utility class. */
    private LabWorkspaceSupport() {}

    /**
     * Context describing an opened, manifest-verified qualification reader attempt.
     *
     * @param kordaRoot clean Korda checkout root
     * @param manifestPath sealed {@code run.json} path
     * @param runDir parent directory of {@code run.json}
     * @param attemptDir isolated writable attempt directory
     * @param selector Gradle reader selector name
     * @param attemptId canonical attempt UUID string
     * @param manifestSha256 SHA-256 of the exact {@code run.json} bytes
     * @param manifest verified immutable {@link RunManifest}
     */
    public record AttemptContext(
        Path kordaRoot,
        Path manifestPath,
        Path runDir,
        Path attemptDir,
        String selector,
        String attemptId,
        String manifestSha256,
        RunManifest manifest
    ) {}

    /**
     * Result of building a standalone {@code mvc} or {@code boot} Spring host consumer cold.
     *
     * @param profile host profile ({@code mvc} or {@code boot})
     * @param consumerDir disposable copied consumer directory
     * @param gradleHome private Gradle user home
     * @param unsecuredClasspath classpath without Spring Security
     * @param securedClasspath classpath with Spring Security 7.2.0
     * @param noWsClasspath classpath without Jakarta WebSocket
     * @param coreSha256 verified resolved {@code signalr} JAR SHA-256
     * @param springSha256 verified resolved {@code signalr-spring} JAR SHA-256
     */
    public record BuiltHostInfo(
        String profile,
        Path consumerDir,
        Path gradleHome,
        String unsecuredClasspath,
        String securedClasspath,
        String noWsClasspath,
        String coreSha256,
        String springSha256
    ) {}

    /**
     * Captured outcome of a bounded child command invocation.
     *
     * @param exitCode process exit code
     * @param stdout captured UTF-8 standard output
     * @param stderr captured UTF-8 standard error
     */
    public record CommandResult(int exitCode, String stdout, String stderr) {}

    /**
     * Computes the SR-G02 bounded live-host-pair concurrency limit in {@code [1, 2]}, reserving one CPU
     * when multiple CPUs are available and keeping 25% of total host RAM free at 2 GiB per live pair.
     *
     * @param availableCpus total CPU count reported by the runtime
     * @param freeMemoryBytes free physical memory in bytes
     * @param totalMemoryBytes total physical memory in bytes
     * @return concurrency limit bounded to {@code [1, 2]}
     */
    public static int livePairLimit(int availableCpus, long freeMemoryBytes, long totalMemoryBytes) {
        int cpuBudget = availableCpus > 1 ? availableCpus - 1 : 1;
        long reserve = Math.max(0L, totalMemoryBytes) / 4L;
        long usable = Math.max(0L, freeMemoryBytes - reserve);
        long memSlots = Math.max(1L, usable / (2L * 1024L * 1024L * 1024L));
        long raw = Math.min(cpuBudget, memSlots);
        return (int) Math.max(1L, Math.min(2L, raw));
    }

    /**
     * Computes the SR-G02 bounded live-host-pair concurrency limit for {@code cpus} using current OS memory.
     *
     * @param cpus available processor count
     * @return concurrency limit bounded to {@code [1, 2]}
     */
    public static int livePairLimit(int cpus) {
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean bean
            ? bean : null;
        long total = os != null ? os.getTotalMemorySize() : 8L * 1024L * 1024L * 1024L;
        long free = os != null ? os.getFreeMemorySize() : total / 2L;
        return livePairLimit(cpus, availableMemory(total, free), total);
    }

    /**
     * Uses Linux's available memory estimate so reclaimable filesystem cache after cold builds
     * does not serialize independent hosts. Keep the JVM reading for a smaller container limit.
     *
     * @param total total memory in bytes visible to the JVM
     * @param fallback JVM free memory in bytes
     * @return available memory in bytes within the JVM's memory domain
     */
    private static long availableMemory(long total, long fallback) {
        long hostTotal = 0;
        long available = 0;
        try {
            for (String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
                if (line.startsWith("MemTotal:")) {
                    hostTotal = Long.parseLong(line.split("\\s+")[1]) * 1024;
                } else if (line.startsWith("MemAvailable:")) {
                    available = Long.parseLong(line.split("\\s+")[1]) * 1024;
                }
            }
        } catch (IOException | NumberFormatException | IndexOutOfBoundsException ignored) {
            return fallback;
        }
        return total == hostTotal && available > 0 && available <= total ? available : fallback;
    }

    /**
     * Computes the SR-G02 bounded live-host-pair concurrency limit using current runtime CPUs and OS memory.
     *
     * @return concurrency limit bounded to {@code [1, 2]}
     */
    public static int currentLivePairLimit() {
        return livePairLimit(Runtime.getRuntime().availableProcessors());
    }

    /**
     * Walks upward from the test classpath code source and {@code user.dir} to locate the Korda repository root.
     * Reader tasks run with {@code user.dir} inside the isolated attempt directory outside the checkout, so the
     * protection-domain code source provides the reliable primary anchor.
     *
     * @return normalized Korda checkout root
     */
    public static Path locateKordaRoot() {
        List<Path> candidates = new ArrayList<>();
        try {
            var codeSource = LabWorkspaceSupport.class.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                candidates.add(Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize());
            }
        } catch (Exception ignored) {
            // Fall through to current working directory lookup.
        }
        candidates.add(Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize());
        for (Path start : candidates) {
            Path cursor = start;
            while (cursor != null) {
                if (Files.isRegularFile(cursor.resolve("settings.gradle.kts"))
                        && Files.isRegularFile(cursor.resolve("tests/signalr/build.gradle.kts"))) {
                    return cursor;
                }
                cursor = cursor.getParent();
            }
        }
        throw new IllegalStateException("Cannot locate Korda checkout root from code source or "
            + System.getProperty("user.dir"));
    }

    /**
     * Opens and verifies the sealed manifest and allocated attempt directory from Gradle system properties.
     *
     * @param defaultSelector fallback selector name if {@code sr.selector} is unset
     * @return verified {@link AttemptContext}
     * @throws IOException if manifest or directory verification fails
     */
    public static AttemptContext openAttempt(String defaultSelector) throws IOException {
        Path kordaRoot = locateKordaRoot();
        String srRun = System.getProperty("sr.run");
        if (srRun == null || srRun.isBlank()) {
            throw new IllegalStateException("Missing required -Dsr.run property for " + defaultSelector);
        }
        String selector = System.getProperty("sr.selector", defaultSelector);
        String attemptId = System.getProperty("sr.attemptId");
        if (attemptId == null || attemptId.isBlank()) {
            throw new IllegalStateException("Missing required -Dsr.attemptId property for " + selector);
        }
        Path manifestPath = Path.of(srRun).toAbsolutePath().normalize();
        Path runDir = manifestPath.getParent();
        Path attemptDir = runDir.resolve("results").resolve(selector).resolve(attemptId);
        WorkRoots.rejectSymlinkComponents(attemptDir);
        if (!Files.isDirectory(attemptDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing allocated attempt directory: " + attemptDir);
        }
        RunManifest manifest = RunManifest.readAndVerify(manifestPath, kordaRoot);
        JvmIdentity.validateCurrent(manifest.tools().java());
        String actualSha = DigestSets.sha256Hex(manifestPath);
        String propSha = System.getProperty("sr.manifestSha256");
        if (propSha != null && !propSha.isBlank() && !propSha.equals(actualSha)) {
            throw new IllegalStateException("Manifest SHA-256 mismatch with sr.manifestSha256");
        }
        return new AttemptContext(kordaRoot, manifestPath, runDir, attemptDir, selector, attemptId, actualSha, manifest);
    }

    /**
     * Looks up the sealed SHA-256 digest of a specific Korda publication artifact from {@link RunManifest}.
     *
     * @param manifest verified run manifest
     * @param artifactId artifact ID ({@code signalr} or {@code signalr-spring})
     * @param suffix filename suffix such as {@code .jar}
     * @return 64-character lowercase SHA-256 digest
     */
    public static String manifestArtifactSha256(RunManifest manifest, String artifactId, String suffix) {
        String expectedPath = "repo/io/github/izuloom/korda/" + artifactId + "/"
            + manifest.version() + "/" + artifactId + "-" + manifest.version() + suffix;
        for (RunManifest.StagedFile file : manifest.files()) {
            if (expectedPath.equals(file.path())) {
                return file.sha256();
            }
        }
        throw new IllegalStateException("Artifact missing from manifest: " + expectedPath);
    }

    /**
     * Redacts bearer tokens, query credentials, and control headers from diagnostic text.
     *
     * @param raw potentially sensitive text
     * @return sanitized text with secret values replaced by {@code <redacted>}
     */
    public static String redactSecrets(String raw) {
        if (raw == null) {
            return null;
        }
        String s = QUERY_SECRET.matcher(raw).replaceAll("$1<redacted>");
        s = BEARER_SECRET.matcher(s).replaceAll("$1<redacted>");
        return CONTROL_HEADER_SECRET.matcher(s).replaceAll("$1<redacted>");
    }

    /**
     * Builds an isolated child-process environment preserving tool paths and Gradle-assigned cache roots
     * while stripping ambient JVM option injection variables.
     *
     * @param workRoot fallback directory used when cache environment variables are unset
     * @return mutable environment map suitable for {@link ProcessLauncher.LaunchSpec}
     */
    public static Map<String, String> isolatedToolEnv(Path workRoot) {
        Map<String, String> env = new HashMap<>(System.getenv());
        env.remove("JAVA_TOOL_OPTIONS");
        env.remove("_JAVA_OPTIONS");
        env.remove("JDK_JAVA_OPTIONS");
        env.put("DOTNET_MULTILEVEL_LOOKUP", "0");
        env.put("DOTNET_CLI_TELEMETRY_OPTOUT", "1");
        env.put("DOTNET_NOLOGO", "1");
        env.put("DOTNET_GENERATE_ASPNET_CERTIFICATE", "false");
        env.putIfAbsent("HOME", workRoot.resolve("home").toString());
        env.putIfAbsent("TMPDIR", workRoot.resolve("tmp").toString());
        env.putIfAbsent("DOTNET_CLI_HOME", workRoot.resolve("dotnet-home").toString());
        env.putIfAbsent("NUGET_PACKAGES", workRoot.resolve("nuget").toString());
        env.putIfAbsent("npm_config_cache", workRoot.resolve("npm-cache").toString());
        return env;
    }

    /**
     * Starts a run-private loopback Maven Central mirror proxy hard-denying {@code /io/github/izuloom/korda/}.
     *
     * @param cacheDir private writable cache directory under the attempt directory
     * @return live {@link MirrorServer}
     * @throws IOException if socket binding or cache directory creation fails
     */
    public static MirrorServer startCentralMirror(Path cacheDir) throws IOException {
        return new MirrorServer(cacheDir);
    }

    /**
     * Loopback Central mirror proxy enforcing Korda group isolation with Maven Central primary and
     * Google mirror fallback on HTTP 429 or 5xx responses.
     */
    public static final class MirrorServer implements AutoCloseable {
        /** Bound loopback HTTP server serving cached and proxied Maven artifacts. */
        private final HttpServer server;
        /** Outbound HTTP client used to fetch allowed non-Korda artifacts. */
        private final HttpClient client;
        /** Private on-disk artifact cache directory. */
        private final Path cacheDir;
        /** Count of loopback requests denied with HTTP 403 because they targeted Korda artifacts. */
        private final AtomicInteger kordaDenied = new AtomicInteger();
        /** Count of Korda requests forwarded upstream (invariant: always 0). */
        private final AtomicInteger kordaUpstreamForwarded = new AtomicInteger();
        /** Count of allowed non-Korda requests forwarded upstream. */
        private final AtomicInteger forwarded = new AtomicInteger();

        /**
         * Creates and starts the loopback mirror server backed by {@code cacheDir}.
         *
         * @param cacheDir private cache directory
         * @throws IOException if server startup fails
         */
        private MirrorServer(Path cacheDir) throws IOException {
            this.cacheDir = cacheDir.toAbsolutePath().normalize();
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
         * Returns the loopback base URI of this mirror.
         *
         * @return mirror base URI
         */
        public URI baseUri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        /**
         * Returns the count of denied loopback requests targeting Korda.
         *
         * @return denied count
         */
        public int kordaDeniedCount() {
            return kordaDenied.get();
        }

        /**
         * Returns the count of Korda requests forwarded upstream (must always be 0).
         *
         * @return upstream Korda count
         */
        public int kordaUpstreamForwardedCount() {
            return kordaUpstreamForwarded.get();
        }

        /**
         * Returns the count of allowed external requests handled.
         *
         * @return forwarded count
         */
        public int forwardedRequestCount() {
            return forwarded.get();
        }

        /** Stops the loopback HTTP server and shuts down its executor. */
        @Override
        public void close() {
            server.stop(0);
            if (server.getExecutor() instanceof ExecutorService exec) {
                exec.shutdownNow();
            }
        }

        /**
         * Processes one mirror request, rejecting Korda paths, unsafe escapes, and redirects.
         *
         * @param exchange incoming HTTP exchange
         * @throws IOException if writing response fails
         */
        private void handle(HttpExchange exchange) throws IOException {
            try {
                String method = exchange.getRequestMethod();
                if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                String rawPath = exchange.getRequestURI().getRawPath();
                String normalized = normalizePath(rawPath);
                if (normalized == null || normalized.equals("/io/github/izuloom/korda")
                        || normalized.startsWith("/io/github/izuloom/korda/")) {
                    if (rawPath != null && rawPath.toLowerCase(Locale.ROOT).contains("izuloom")) {
                        kordaDenied.incrementAndGet();
                    }
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                forwarded.incrementAndGet();
                Path cached = cacheDir.resolve(normalized.substring(1));
                boolean head = "HEAD".equalsIgnoreCase(method);
                if (Files.isRegularFile(cached)) {
                    byte[] bytes = Files.readAllBytes(cached);
                    sendBytes(exchange, 200, bytes, head);
                    return;
                }
                HttpResponse<byte[]> resp = fetchUpstream(normalized, head);
                int status = resp.statusCode();
                if (status >= 300 && status < 400) {
                    exchange.sendResponseHeaders(502, -1);
                    return;
                }
                byte[] body = resp.body() == null ? new byte[0] : resp.body();
                if (status == 200 && !head) {
                    Files.createDirectories(cached.getParent());
                    Path tmp = Files.createTempFile(cached.getParent(), ".dl-", ".tmp");
                    Files.write(tmp, body);
                    try {
                        Files.move(tmp, cached, StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(tmp);
                    }
                }
                sendBytes(exchange, status, body, head);
            } catch (Exception ex) {
                exchange.sendResponseHeaders(502, -1);
            } finally {
                exchange.close();
            }
        }

        /**
         * Fetches an external Maven path from Central, falling back to Google on 429 or 5xx.
         *
         * @param path validated leading-slash repository path
         * @param head whether to issue HEAD instead of GET
         * @return upstream HTTP response
         * @throws IOException if I/O fails
         * @throws InterruptedException if interrupted
         */
        private HttpResponse<byte[]> fetchUpstream(String path, boolean head)
                throws IOException, InterruptedException {
            HttpResponse<byte[]> last = null;
            for (String base : List.of(PRIMARY_CENTRAL, FALLBACK_CENTRAL)) {
                HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "Korda-SignalR-Lab-Mirror/1.0");
                if (head) {
                    req.method("HEAD", HttpRequest.BodyPublishers.noBody());
                } else {
                    req.GET();
                }
                last = client.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (last.statusCode() != 429 && last.statusCode() < 500) {
                    return last;
                }
            }
            return last;
        }

        /**
         * Validates and normalizes an incoming HTTP URI path against traversal and encoded slashes.
         *
         * @param rawPath raw URI path
         * @return safe normalized path or null
         */
        private static String normalizePath(String rawPath) {
            if (rawPath == null || !rawPath.startsWith("/")) {
                return null;
            }
            String lower = rawPath.toLowerCase(Locale.ROOT);
            if (lower.contains("%2f") || lower.contains("%5c") || lower.contains("%2e") || rawPath.contains("\\")) {
                return null;
            }
            String decoded;
            try {
                decoded = URLDecoder.decode(rawPath, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                return null;
            }
            if (decoded.contains("\\") || decoded.contains("//")) {
                return null;
            }
            for (int i = 0; i < decoded.length(); i++) {
                char c = decoded.charAt(i);
                if (c < 0x20 || c == 0x7F) {
                    return null;
                }
            }
            for (String seg : decoded.substring(1).split("/", -1)) {
                if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                    return null;
                }
            }
            return decoded;
        }

        /**
         * Writes an HTTP response body with exact content length, omitting body on HEAD or empty payloads.
         *
         * @param exchange incoming exchange
         * @param status status code
         * @param body response bytes
         * @param head whether request was HEAD
         * @throws IOException if writing fails
         */
        private static void sendBytes(HttpExchange exchange, int status, byte[] body, boolean head) throws IOException {
            if (head || body.length == 0) {
                exchange.sendResponseHeaders(status, -1);
                return;
            }
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    /**
     * Generates a private per-attempt OpenSSL test CA and loopback server certificate
     * ({@code SAN=IP:127.0.0.1,DNS:localhost}).
     *
     * @param dir private attempt subdirectory
     * @return generated {@link TlsBundle}
     * @throws IOException if OpenSSL or file I/O fails
     * @throws InterruptedException if interrupted while invoking OpenSSL
     */
    public static TlsBundle generateTestTlsCa(Path dir) throws IOException, InterruptedException {
        Files.createDirectories(dir);
        Path caKey = dir.resolve("ca-key.pem");
        Path caCert = dir.resolve("ca-cert.pem");
        Path serverKeyRaw = dir.resolve("server-key-raw.pem");
        Path serverKey = dir.resolve("server-key.pem");
        Path serverCsr = dir.resolve("server.csr");
        Path serverCert = dir.resolve("server-cert.pem");
        Path extFile = dir.resolve("server-ext.cnf");

        Files.writeString(extFile,
            "basicConstraints=CA:FALSE\n"
                + "keyUsage=digitalSignature,keyEncipherment\n"
                + "extendedKeyUsage=serverAuth\n"
                + "subjectAltName=IP:127.0.0.1,DNS:localhost\n",
            StandardCharsets.UTF_8);

        runOpenssl(dir, List.of("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
            "-keyout", caKey.toString(), "-out", caCert.toString(), "-days", "2",
            "-subj", "/CN=Korda-SignalR-Lab-Test-CA"));
        runOpenssl(dir, List.of("openssl", "req", "-newkey", "rsa:2048", "-nodes",
            "-keyout", serverKeyRaw.toString(), "-out", serverCsr.toString(),
            "-subj", "/CN=127.0.0.1"));
        runOpenssl(dir, List.of("openssl", "pkcs8", "-topk8", "-nocrypt",
            "-in", serverKeyRaw.toString(), "-out", serverKey.toString()));
        runOpenssl(dir, List.of("openssl", "x509", "-req", "-in", serverCsr.toString(),
            "-CA", caCert.toString(), "-CAkey", caKey.toString(), "-CAcreateserial",
            "-out", serverCert.toString(), "-days", "2", "-extfile", extFile.toString()));
        return new TlsBundle(caCert, serverCert, serverKey);
    }

    /**
     * Private per-attempt TLS material for verified loopback HTTPS and WSS connections.
     *
     * @param caCertPem CA certificate PEM path
     * @param serverCertPem loopback server certificate PEM path
     * @param serverKeyPem loopback server PKCS#8 private key PEM path
     */
    public record TlsBundle(Path caCertPem, Path serverCertPem, Path serverKeyPem) {
        /**
         * Builds a client {@link SSLContext} trusting solely this private test CA.
         *
         * @return verified client SSL context
         * @throws IOException if reading the CA certificate fails
         * @throws GeneralSecurityException if keystore or SSL initialization fails
         */
        public SSLContext createClientSslContext() throws IOException, GeneralSecurityException {
            String pem = Files.readString(caCertPem, StandardCharsets.UTF_8);
            Matcher matcher = CERT_PEM.matcher(pem);
            if (!matcher.find()) {
                throw new IllegalStateException("No certificate block in " + caCertPem);
            }
            byte[] der = Base64.getDecoder().decode(matcher.group(1).replaceAll("\\s+", ""));
            X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            ks.setCertificateEntry("lab-ca", cert);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx;
        }
    }

    /**
     * Copies a standalone {@code spring-host/{mvc,boot}} project into {@code attemptDir/consumers/<profile>},
     * injects Korda group trust only into the disposable copy's {@code verification-metadata.xml}, runs a cold
     * Gradle build against {@code <runDir>/repo}, and verifies resolved JAR SHA-256 digests against {@code run.json}.
     *
     * @param kordaRoot clean Korda checkout root
     * @param manifest verified run manifest
     * @param runDir parent directory of {@code run.json}
     * @param attemptDir private attempt directory
     * @param mirrorUri loopback Central mirror URI
     * @param profile host profile ({@code mvc} or {@code boot})
     * @return verified {@link BuiltHostInfo}
     * @throws IOException if copying or Gradle execution fails
     */
    public static BuiltHostInfo buildSpringHostCold(
            Path kordaRoot,
            RunManifest manifest,
            Path runDir,
            Path attemptDir,
            URI mirrorUri,
            String profile) throws IOException {
        if (!AcceptanceMatrix.DIFFERENTIAL_PROFILES.contains(profile)) {
            throw new IllegalArgumentException("Unsupported Spring host profile: " + profile);
        }
        Path consumerDir = attemptDir.resolve("consumers").resolve(profile);
        Path gradleHome = attemptDir.resolve("consumer-gradle-home").resolve(profile);
        Files.createDirectories(gradleHome);

        copyDirectoryFiltered(kordaRoot.resolve("tests/signalr/spring-host").resolve(profile), consumerDir);
        Files.copy(kordaRoot.resolve("gradlew"), consumerDir.resolve("gradlew"), StandardCopyOption.REPLACE_EXISTING);
        consumerDir.resolve("gradlew").toFile().setExecutable(true);
        copyDirectoryFiltered(kordaRoot.resolve("gradle/wrapper"), consumerDir.resolve("gradle/wrapper"));

        Path verificationXml = consumerDir.resolve("gradle/verification-metadata.xml");
        String xml = Files.readString(verificationXml, StandardCharsets.UTF_8);
        if (!xml.contains("<trust group=\"io.github.izuloom.korda\"/>")) {
            if (!xml.contains("</configuration>")) {
                throw new IllegalStateException("Malformed verification-metadata.xml: " + verificationXml);
            }
            String trust = "   <trusted-artifacts>\n"
                + "      <trust group=\"io.github.izuloom.korda\"/>\n"
                + "   </trusted-artifacts>\n   </configuration>";
            Files.writeString(verificationXml, xml.replace("</configuration>", trust), StandardCharsets.UTF_8);
        }

        URI repoUri = runDir.resolve(manifest.repository()).toUri();
        List<String> cmd = List.of(
            consumerDir.resolve("gradlew").toString(),
            "-g", gradleHome.toString(),
            "--no-daemon",
            "--max-workers=2",
            "-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m",
            "--no-build-cache",
            "--rerun-tasks",
            "-PsrRepo=" + repoUri,
            "-PsrVersion=" + manifest.version(),
            "-PsrCentralMirror=" + mirrorUri,
            "-PsrExpectedJava=" + manifest.tools().java(),
            "check",
            "writeLaunchClasspaths"
        );
        Map<String, String> env = new HashMap<>();
        String javaHome = System.getProperty("java.home");
        env.put("JAVA_HOME", javaHome);
        env.put("PATH", Path.of(javaHome, "bin") + ":" + System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        env.put("HOME", gradleHome.toString());
        env.put("GRADLE_USER_HOME", gradleHome.toString());
        env.put("TMPDIR", attemptDir.resolve("logs/" + profile + "-cold").toString());
        runCommandChecked(cmd, consumerDir, env, attemptDir.resolve("logs/" + profile + "-cold"), Duration.ofMinutes(5));

        Path cpDir = consumerDir.resolve("build/host-classpath");
        String unsecured = Files.readString(cpDir.resolve(profile + "-unsecured.classpath"), StandardCharsets.UTF_8).trim();
        String secured = Files.readString(cpDir.resolve(profile + "-secured.classpath"), StandardCharsets.UTF_8).trim();
        String noWs = Files.readString(cpDir.resolve(profile + "-no-ws.classpath"), StandardCharsets.UTF_8).trim();
        Properties props = new Properties();
        try (var reader = Files.newBufferedReader(cpDir.resolve("resolved-korda.properties"), StandardCharsets.UTF_8)) {
            props.load(reader);
        }
        String coreSha = props.getProperty("signalr.sha256", "");
        String springSha = props.getProperty("signalr-spring.sha256", "");
        String expectedCore = manifestArtifactSha256(manifest, "signalr", ".jar");
        String expectedSpring = manifestArtifactSha256(manifest, "signalr-spring", ".jar");
        if (!expectedCore.equals(coreSha) || !expectedSpring.equals(springSha)) {
            throw new IllegalStateException("Resolved JAR SHA-256 mismatch for " + profile
                + ": core=" + coreSha + " (expected " + expectedCore + "), spring=" + springSha);
        }
        return new BuiltHostInfo(profile, consumerDir, gradleHome, unsecured, secured, noWs, coreSha, springSha);
    }

    /**
     * Compiles {@code tests/signalr/raw/src/main/java} into {@code attemptDir/raw-classes} using {@code --release 27}.
     *
     * @param kordaRoot clean Korda checkout root
     * @param attemptDir private attempt directory
     * @return compiled raw classes directory
     * @throws IOException if file discovery or compilation fails
     */
    public static Path compileRawPeer(Path kordaRoot, Path attemptDir) throws IOException {
        Path rawSrc = kordaRoot.resolve("tests/signalr/raw/src/main/java");
        Path rawClasses = attemptDir.resolve("raw-classes");
        Files.createDirectories(rawClasses);
        List<String> files;
        try (var walk = Files.walk(rawSrc)) {
            files = walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java"))
                .map(Path::toString).toList();
        }
        String javacBin = Path.of(System.getProperty("java.home"), "bin", "javac").toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(javacBin);
        cmd.add("--release");
        cmd.add("27");
        cmd.add("-proc:none");
        cmd.add("-d");
        cmd.add(rawClasses.toString());
        cmd.addAll(files);
        runCommandChecked(cmd, attemptDir, isolatedToolEnv(attemptDir),
            attemptDir.resolve("logs/raw-compile"), Duration.ofMinutes(2));
        return rawClasses;
    }

    /**
     * Copies {@code dotnet/{global.json,NuGet.Config,Codec,Driver}} (and optionally {@code ReferenceHost}) into
     * {@code attemptDir/dotnet}, restoring in {@code --locked-mode} and building with {@code --no-restore}.
     *
     * @param kordaRoot clean Korda checkout root
     * @param attemptDir private attempt directory
     * @param includeReferenceHost whether to also restore and build {@code ReferenceHost}
     * @param env isolated tool environment
     * @return prepared disposable {@code dotnet} directory
     * @throws IOException if copying or dotnet commands fail
     */
    public static Path prepareDotnetWorkspace(
            Path kordaRoot,
            Path attemptDir,
            boolean includeReferenceHost,
            Map<String, String> env) throws IOException {
        Path src = kordaRoot.resolve("tests/signalr/dotnet");
        Path dst = attemptDir.resolve("dotnet");
        Files.createDirectories(dst);
        Files.copy(src.resolve("global.json"), dst.resolve("global.json"), StandardCopyOption.REPLACE_EXISTING);
        if (Files.isRegularFile(src.resolve("NuGet.Config"))) {
            Files.copy(src.resolve("NuGet.Config"), dst.resolve("NuGet.Config"), StandardCopyOption.REPLACE_EXISTING);
        }
        copyDirectoryFiltered(src.resolve("Codec"), dst.resolve("Codec"));
        copyDirectoryFiltered(src.resolve("Driver"), dst.resolve("Driver"));
        runCommandChecked(List.of("dotnet", "restore", "Codec/Codec.csproj", "--locked-mode"),
            dst, env, attemptDir.resolve("logs/dotnet-codec-restore"), Duration.ofMinutes(3));
        runCommandChecked(List.of("dotnet", "build", "Codec/Codec.csproj", "--no-restore"),
            dst, env, attemptDir.resolve("logs/dotnet-codec-build"), Duration.ofMinutes(3));
        runCommandChecked(List.of("dotnet", "restore", "Driver/Driver.csproj", "--locked-mode"),
            dst, env, attemptDir.resolve("logs/dotnet-driver-restore"), Duration.ofMinutes(3));
        runCommandChecked(List.of("dotnet", "build", "Driver/Driver.csproj", "--no-restore"),
            dst, env, attemptDir.resolve("logs/dotnet-driver-build"), Duration.ofMinutes(3));
        if (includeReferenceHost) {
            copyDirectoryFiltered(src.resolve("ReferenceHost"), dst.resolve("ReferenceHost"));
            runCommandChecked(List.of("dotnet", "restore", "ReferenceHost/ReferenceHost.csproj", "--locked-mode"),
                dst, env, attemptDir.resolve("logs/dotnet-refhost-restore"), Duration.ofMinutes(3));
            runCommandChecked(List.of("dotnet", "build", "ReferenceHost/ReferenceHost.csproj", "--no-restore"),
                dst, env, attemptDir.resolve("logs/dotnet-refhost-build"), Duration.ofMinutes(3));
        }
        return dst;
    }

    /**
     * Copies {@code tests/signalr/ts} into {@code attemptDir/ts} and runs {@code npm ci} and {@code npm run build}.
     *
     * @param kordaRoot clean Korda checkout root
     * @param attemptDir private attempt directory
     * @param env isolated tool environment
     * @return prepared disposable {@code ts} directory
     * @throws IOException if copying or npm commands fail
     */
    public static Path prepareTsWorkspace(Path kordaRoot, Path attemptDir, Map<String, String> env) throws IOException {
        Path dst = attemptDir.resolve("ts");
        copyDirectoryFiltered(kordaRoot.resolve("tests/signalr/ts"), dst);
        runCommandChecked(List.of("npm", "ci", "--no-audit", "--no-fund"),
            dst, env, attemptDir.resolve("logs/ts-npm-ci"), Duration.ofMinutes(3));
        runCommandChecked(List.of("npm", "run", "build"),
            dst, env, attemptDir.resolve("logs/ts-build"), Duration.ofMinutes(2));
        return dst;
    }

    /**
     * Recursively copies regular files from {@code src} to {@code dst}, skipping caches/outputs and rejecting symlinks.
     *
     * @param src source directory
     * @param dst destination directory
     * @throws IOException if copying fails
     */
    public static void copyDirectoryFiltered(Path src, Path dst) throws IOException {
        try (var stream = Files.walk(src)) {
            for (Path p : stream.toList()) {
                if (Files.isSymbolicLink(p)) {
                    throw new IllegalStateException("Symbolic link forbidden when copying workspace: " + p);
                }
                Path rel = src.relativize(p);
                String relStr = rel.toString().replace('\\', '/');
                if (relStr.startsWith(".gradle") || relStr.equals("build") || relStr.startsWith("build/")
                        || relStr.equals("bin") || relStr.startsWith("bin/")
                        || relStr.equals("obj") || relStr.startsWith("obj/")
                        || relStr.equals("node_modules") || relStr.startsWith("node_modules/")
                        || relStr.equals("dist") || relStr.startsWith("dist/")) {
                    continue;
                }
                Path target = dst.resolve(rel);
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /**
     * Executes a child command via {@link ProcessLauncher} with monotonic timeout and asserts exit code 0.
     *
     * @param cmd argv list
     * @param workDir working directory
     * @param env environment map
     * @param logDir directory receiving stdout and stderr logs
     * @param timeout monotonic timeout
     * @return command result
     * @throws IOException if process launch fails
     */
    public static CommandResult runCommandChecked(
            List<String> cmd,
            Path workDir,
            Map<String, String> env,
            Path logDir,
            Duration timeout) throws IOException {
        CommandResult res = runCommandRaw(cmd, workDir, env, logDir, timeout);
        if (res.exitCode() != 0) {
            throw new IllegalStateException("Command failed (rc=" + res.exitCode() + "): "
                + redactSecrets(String.join(" ", cmd))
                + "\nSTDOUT:\n" + redactSecrets(res.stdout())
                + "\nSTDERR:\n" + redactSecrets(res.stderr()));
        }
        return res;
    }

    /**
     * Executes a child command via {@link ProcessLauncher} returning raw exit code, stdout, and stderr.
     *
     * @param cmd argv list
     * @param workDir working directory
     * @param env environment map
     * @param logDir directory receiving stdout and stderr logs
     * @param timeout monotonic timeout
     * @return command result
     * @throws IOException if process launch fails
     */
    public static CommandResult runCommandRaw(
            List<String> cmd,
            Path workDir,
            Map<String, String> env,
            Path logDir,
            Duration timeout) throws IOException {
        Files.createDirectories(logDir);
        ProcessLauncher.LaunchSpec spec = new ProcessLauncher.LaunchSpec(
            cmd, workDir, env, false, logDir.resolve("stdout.log"), logDir.resolve("stderr.log"));
        try (ProcessLauncher.ManagedProcess proc = ProcessLauncher.launch(spec)) {
            int rc = proc.awaitExitOrKill(timeout);
            return new CommandResult(rc, proc.readStdout(), proc.readStderr());
        }
    }

    /**
     * Atomically writes {@code <attemptDir>/<name>-evidence.json} via temp file, fsync, and {@code ATOMIC_MOVE}.
     *
     * @param attemptDir private attempt directory
     * @param name evidence base name (for example {@code protocol}, {@code interop}, {@code ts-interop}, {@code stress})
     * @param payload JSON-serializable map
     * @return lowercase SHA-256 hex digest of the written UTF-8 bytes
     * @throws IOException if writing fails
     */
    public static String writeEvidenceJson(Path attemptDir, String name, Map<String, Object> payload) throws IOException {
        Path target = attemptDir.resolve(name + "-evidence.json");
        byte[] bytes = (JsonStrict.stringify(payload) + "\n").getBytes(StandardCharsets.UTF_8);
        writeBytesAtomically(target, bytes, true);
        return DigestSets.sha256Hex(bytes);
    }

    /**
     * Re-verifies the sealed candidate and the completed reader's evidence before atomically writing
     * the schema-1 {@code receipt.json}. An invalid report cannot acquire a successful receipt.
     *
     * @param ctx verified attempt context
     * @return lowercase SHA-256 hex digest of the written receipt bytes
     * @throws IOException if manifest verification or atomic write fails
     * @throws IllegalArgumentException if the evidence does not match the required run and workload
     */
    public static String writeSchema1Receipt(AttemptContext ctx) throws IOException {
        RunManifest rechecked = RunManifest.readAndVerify(ctx.manifestPath(), ctx.kordaRoot());
        String actualSha = DigestSets.sha256Hex(ctx.manifestPath());
        if (!ctx.manifestSha256().equals(actualSha) || !ctx.manifest().runId().equals(rechecked.runId())) {
            throw new IllegalStateException("Sealed manifest changed before receipt emission");
        }
        Path evidence = ctx.attemptDir().resolve(AcceptanceRunVerifier.REQUIRED_EVIDENCE_FILES.get(ctx.selector()));
        WorkRoots.rejectSymlinkComponents(evidence);
        ReaderEvidence.verify(ctx.selector(), ctx.attemptDir(), JsonStrict.parseObject(Files.readString(evidence)),
            rechecked, actualSha, AcceptanceMatrix.loadFromCheckout(ctx.kordaRoot()));
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schema", 1L);
        receipt.put("selector", ctx.selector());
        receipt.put("runId", rechecked.runId());
        receipt.put("attemptId", ctx.attemptId());
        receipt.put("korda", rechecked.korda());
        receipt.put("version", rechecked.version());
        receipt.put("toolsJava", rechecked.tools().java());
        receipt.put("fixtures", rechecked.fixtures());
        receipt.put("locks", rechecked.locks());
        receipt.put("manifestSha256", actualSha);
        receipt.put("status", "PASS");
        byte[] bytes = (JsonStrict.stringify(receipt) + "\n").getBytes(StandardCharsets.UTF_8);
        writeBytesAtomically(ctx.attemptDir().resolve("receipt.json"), bytes, false);
        return DigestSets.sha256Hex(bytes);
    }

    /**
     * Managed handle for a live challenged {@code ReferenceHost} ({@code kestrel}) or Java {@code mvc}/{@code boot} host.
     */
    public static final class ManagedHost implements AutoCloseable {
        /** Spawned host child process handle. */
        private final ProcessLauncher.ManagedProcess process;
        /** Verified readiness line emitted by the host process. */
        private final RoleChallenge.ReadinessLine readiness;
        /** Ephemeral loopback control plane secret. */
        private final String controlToken;
        /** File path storing the control plane secret. */
        private final Path controlTokenFile;
        /** HTTP client configured with the attempt trust context for private control calls. */
        private final HttpClient http;
        /** Optional bound loopback HTTP URI. */
        private final String httpUri;
        /** Optional bound loopback HTTPS URI. */
        private final String httpsUri;
        /** Flag tracking whether graceful shutdown has already been initiated. */
        private boolean closed;

        /**
         * Stores a verified running host handle.
         *
         * @param process spawned child process
         * @param readiness verified readiness record
         * @param controlToken private control token
         * @param controlTokenFile control token file path
         * @param http HTTP client for private control calls
         * @param httpUri optional HTTP URI
         * @param httpsUri optional HTTPS URI
         */
        private ManagedHost(
                ProcessLauncher.ManagedProcess process,
                RoleChallenge.ReadinessLine readiness,
                String controlToken,
                Path controlTokenFile,
                HttpClient http,
                String httpUri,
                String httpsUri) {
            this.process = process;
            this.readiness = readiness;
            this.controlToken = controlToken;
            this.controlTokenFile = controlTokenFile;
            this.http = http;
            this.httpUri = httpUri;
            this.httpsUri = httpsUri;
        }

        /**
         * Launches a standalone Java {@code mvc} or {@code boot} host and verifies PID, role ({@code java-host}),
         * profile, 128-bit challenge, JDK 27 identity, sealed JAR SHA-256 digests, and {@code /__lab/challenge}.
         *
         * @param manifest verified run manifest
         * @param built built host descriptor
         * @param attemptDir private attempt directory
         * @param classpath runtime classpath string
         * @param extraArgs optional host CLI arguments
         * @param tlsCa optional private test CA bundle
         * @param label unique log directory label
         * @return verified {@link ManagedHost}
         * @throws IOException if spawning or HTTP verification fails
         * @throws GeneralSecurityException if TLS setup fails
         * @throws InterruptedException if interrupted awaiting readiness
         */
        public static ManagedHost startJavaHost(
                RunManifest manifest,
                BuiltHostInfo built,
                Path attemptDir,
                String classpath,
                List<String> extraArgs,
                TlsBundle tlsCa,
                String label) throws IOException, GeneralSecurityException, InterruptedException {
            Path procDir = attemptDir.resolve("hosts").resolve(label + "-" + UUID.randomUUID().toString().substring(0, 8));
            Files.createDirectories(procDir);
            String runNonce = randomHex(16);
            String challenge = RoleChallenge.generateChallengeHex();
            String controlToken = randomHex(32);
            String authSecret = randomHex(32);
            Path controlFile = procDir.resolve("control.secret");
            Path authFile = procDir.resolve("auth.secret");
            Files.writeString(controlFile, controlToken, StandardCharsets.UTF_8);
            Files.writeString(authFile, authSecret, StandardCharsets.UTF_8);

            String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String mainClass = "mvc".equals(built.profile())
                ? "host.signalr.mvc.MvcHostMain" : "host.signalr.boot.BootHostMain";
            List<String> cmd = new ArrayList<>();
            cmd.add(javaBin);
            cmd.add("-Xmx512m");
            cmd.add("-Dsr.expectedJava=" + manifest.tools().java());
            cmd.add("-Dsr.expectedCoreSha256=" + built.coreSha256());
            cmd.add("-Dsr.expectedSpringSha256=" + built.springSha256());
            cmd.add("-cp");
            cmd.add(classpath);
            cmd.add(mainClass);
            cmd.add("--run-nonce");
            cmd.add(runNonce);
            cmd.add("--challenge");
            cmd.add(challenge);
            cmd.add("--control-token-file");
            cmd.add(controlFile.toString());
            cmd.add("--auth-secret-file");
            cmd.add(authFile.toString());
            if (extraArgs != null) {
                cmd.addAll(extraArgs);
            }
            Map<String, String> env = Map.of("TMPDIR", procDir.toString(), "HOME", procDir.toString());
            return startAndVerify(cmd, procDir, env, runNonce, challenge, controlToken, controlFile,
                "java-host", built.profile(), tlsCa, manifest.tools().java(), built.coreSha256(), built.springSha256());
        }

        /**
         * Launches the ASP.NET Core {@code ReferenceHost} ({@code role="reference-host"}, {@code profile="kestrel"})
         * and verifies PID, role, profile, 128-bit challenge, and {@code /__lab/challenge}.
         *
         * @param dotnetDir prepared disposable {@code dotnet} directory containing built {@code ReferenceHost}
         * @param attemptDir private attempt directory
         * @param extraArgs optional ReferenceHost CLI arguments
         * @param tlsCa optional private test CA bundle
         * @param env isolated tool environment
         * @param label unique log directory label
         * @return verified {@link ManagedHost}
         * @throws IOException if spawning or HTTP verification fails
         * @throws GeneralSecurityException if TLS setup fails
         * @throws InterruptedException if interrupted awaiting readiness
         */
        public static ManagedHost startReferenceHost(
                Path dotnetDir,
                Path attemptDir,
                List<String> extraArgs,
                TlsBundle tlsCa,
                Map<String, String> env,
                String label) throws IOException, GeneralSecurityException, InterruptedException {
            Path procDir = attemptDir.resolve("hosts").resolve(label + "-" + UUID.randomUUID().toString().substring(0, 8));
            Files.createDirectories(procDir);
            String runNonce = randomHex(16);
            String challenge = RoleChallenge.generateChallengeHex();
            String controlToken = randomHex(32);
            String authSecret = randomHex(32);
            Path controlFile = procDir.resolve("control.secret");
            Path authFile = procDir.resolve("auth.secret");
            Files.writeString(controlFile, controlToken, StandardCharsets.UTF_8);
            Files.writeString(authFile, authSecret, StandardCharsets.UTF_8);

            Path hostDll = dotnetDir.resolve("ReferenceHost/bin/Debug/net11.0/Korda.SignalR.ReferenceHost.dll");
            if (!Files.isRegularFile(hostDll, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Missing built ReferenceHost DLL: " + hostDll);
            }
            List<String> cmd = new ArrayList<>();
            cmd.add("dotnet");
            cmd.add(hostDll.toString());
            cmd.add("--run-nonce");
            cmd.add(runNonce);
            cmd.add("--challenge");
            cmd.add(challenge);
            cmd.add("--control-token-file");
            cmd.add(controlFile.toString());
            cmd.add("--auth-secret-file");
            cmd.add(authFile.toString());
            if (extraArgs != null) {
                cmd.addAll(extraArgs);
            }
            return startAndVerify(cmd, procDir, env, runNonce, challenge, controlToken, controlFile,
                "reference-host", "kestrel", tlsCa, null, null, null);
        }

        /**
         * Launches a host process, validates its single stdout readiness JSON line, checks library/JVM digests
         * when supplied, and asserts unauthenticated 401 plus authenticated 200 on {@code /__lab/challenge}.
         *
         * @param cmd argv list
         * @param procDir private working directory
         * @param env child environment
         * @param runNonce run nonce
         * @param challenge 128-bit challenge hex
         * @param controlToken private control token
         * @param controlFile control secret file path
         * @param expectedRole expected peer role
         * @param expectedProfile expected peer profile
         * @param tlsCa optional private test CA
         * @param expectedJava optional expected JDK identity
         * @param expectedCoreSha optional expected core JAR digest
         * @param expectedSpringSha optional expected Spring adapter JAR digest
         * @return verified {@link ManagedHost}
         * @throws IOException if startup or control calls fail
         * @throws GeneralSecurityException if TLS context fails
         * @throws InterruptedException if interrupted
         */
        private static ManagedHost startAndVerify(
                List<String> cmd,
                Path procDir,
                Map<String, String> env,
                String runNonce,
                String challenge,
                String controlToken,
                Path controlFile,
                String expectedRole,
                String expectedProfile,
                TlsBundle tlsCa,
                String expectedJava,
                String expectedCoreSha,
                String expectedSpringSha) throws IOException, GeneralSecurityException, InterruptedException {
            Path stdoutLog = procDir.resolve("stdout.log");
            Path stderrLog = procDir.resolve("stderr.log");
            ProcessLauncher.ManagedProcess proc = ProcessLauncher.launch(
                new ProcessLauncher.LaunchSpec(cmd, procDir, env, false, stdoutLog, stderrLog));
            try {
                String line = awaitSingleReadinessLine(proc, stdoutLog, ProcessLauncher.READINESS_DEADLINE);
                RoleChallenge.ReadinessLine readiness = RoleChallenge.parseAndVerify(
                    line, runNonce, proc.pid(), expectedRole, expectedProfile, challenge);
                if (expectedJava != null && !expectedJava.equals(readiness.runtimeVersions().get("java"))) {
                    throw new IllegalStateException("Host JDK mismatch with manifest tools.java");
                }
                if (expectedCoreSha != null && !expectedCoreSha.equals(readiness.libraryHashes().get("signalr"))) {
                    throw new IllegalStateException("Host loaded signalr JAR digest mismatch");
                }
                if (expectedSpringSha != null
                        && !expectedSpringSha.equals(readiness.libraryHashes().get("signalr-spring"))) {
                    throw new IllegalStateException("Host loaded signalr-spring JAR digest mismatch");
                }

                HttpClient.Builder hb = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10));
                if (tlsCa != null) {
                    hb.sslContext(tlsCa.createClientSslContext());
                }
                HttpClient http = hb.build();

                HttpResponse<String> unauth = http.send(
                    HttpRequest.newBuilder(URI.create(readiness.uri() + "/__lab/challenge"))
                        .timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
                if (unauth.statusCode() != 401) {
                    throw new IllegalStateException("Expected 401 on unauth /__lab/challenge, got " + unauth.statusCode());
                }
                HttpResponse<String> chalResp = http.send(
                    HttpRequest.newBuilder(URI.create(readiness.uri() + "/__lab/challenge"))
                        .timeout(Duration.ofSeconds(10))
                        .header("X-Lab-Control-Token", controlToken)
                        .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
                if (chalResp.statusCode() != 200) {
                    throw new IllegalStateException("Auth /__lab/challenge returned " + chalResp.statusCode());
                }
                Map<String, Object> chal = JsonStrict.parseObject(chalResp.body());
                if (!challenge.equals(chal.get("challenge"))
                        || !Long.valueOf(proc.pid()).equals(chal.get("pid"))
                        || !expectedRole.equals(chal.get("role"))
                        || !expectedProfile.equals(chal.get("profile"))) {
                    throw new IllegalStateException("Authenticated /__lab/challenge mismatch");
                }
                String httpUri = chal.get("httpUri") instanceof String s ? s : null;
                String httpsUri = chal.get("httpsUri") instanceof String s ? s : null;
                return new ManagedHost(proc, readiness, controlToken, controlFile, http, httpUri, httpsUri);
            } catch (Exception ex) {
                proc.close();
                throw ex;
            }
        }

        /**
         * Returns the verified readiness record.
         *
         * @return readiness line
         */
        public RoleChallenge.ReadinessLine readiness() { return readiness; }

        /**
         * Returns the spawned OS PID.
         *
         * @return host PID
         */
        public long pid() { return process.pid(); }

        /**
         * Returns the primary loopback base URI.
         *
         * @return base URI string
         */
        public String baseUrl() { return readiness.uri().toString(); }

        /**
         * Returns the bound HTTP URI, if present.
         *
         * @return HTTP URI or null
         */
        public String httpUri() { return httpUri; }

        /**
         * Returns the bound HTTPS URI, if present.
         *
         * @return HTTPS URI or null
         */
        public String httpsUri() { return httpsUri; }

        /**
         * Returns the ephemeral control token.
         *
         * @return control secret
         */
        public String controlToken() { return controlToken; }

        /**
         * Returns the control token secret file path.
         *
         * @return control file path
         */
        public Path controlTokenFile() { return controlTokenFile; }

        /**
         * Returns whether the underlying process is currently alive.
         *
         * @return alive flag
         */
        public boolean isAlive() { return process.handle().isAlive(); }

        /**
         * Mints an ephemeral bearer token via {@code POST /__lab/tokens}.
         *
         * @param sub subject identifier
         * @param tenant tenant identifier
         * @param scopes granted scope list
         * @param lifetimeSeconds optional lifetime in seconds
         * @return parsed JSON response map
         * @throws IOException if HTTP call fails
         * @throws InterruptedException if interrupted
         */
        public Map<String, Object> mintToken(String sub, String tenant, List<String> scopes, Long lifetimeSeconds)
                throws IOException, InterruptedException {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("sub", sub);
            body.put("tenant", tenant);
            body.put("scopes", scopes);
            if (lifetimeSeconds != null) {
                body.put("lifetimeSeconds", lifetimeSeconds);
            }
            return postControlJson("/__lab/tokens", body);
        }

        /**
         * Revokes a previously minted token via {@code POST /__lab/tokens/revoke}.
         *
         * @param tokenId token identifier
         * @throws IOException if HTTP call fails
         * @throws InterruptedException if interrupted
         */
        public void revokeToken(String tokenId) throws IOException, InterruptedException {
            postControlJson("/__lab/tokens/revoke", Map.of("tokenId", tokenId));
        }

        /**
         * Reads {@code GET /__lab/observations}.
         *
         * @return parsed observations JSON map
         * @throws IOException if HTTP call fails
         * @throws InterruptedException if interrupted
         */
        public Map<String, Object> observations() throws IOException, InterruptedException {
            return getControlJson("/__lab/observations");
        }

        /**
         * Returns the active connection count reported by {@code GET /__lab/observations}.
         *
         * @return active connection count
         * @throws IOException if HTTP call fails
         * @throws InterruptedException if interrupted
         */
        public long activeConnectionCount() throws IOException, InterruptedException {
            Object active = observations().get("activeConnections");
            if (active instanceof Map<?, ?> map) {
                return map.size();
            }
            throw new IllegalStateException("Missing or malformed activeConnections map");
        }

        /**
         * Sends an authenticated GET request to a {@code /__lab/*} control endpoint.
         *
         * @param path control route path
         * @return parsed JSON response object
         * @throws IOException if HTTP call fails
         * @throws InterruptedException if interrupted
         */
        public Map<String, Object> getControlJson(String path) throws IOException, InterruptedException {
            HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("X-Lab-Control-Token", controlToken)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("GET " + path + " returned HTTP " + resp.statusCode());
            }
            return JsonStrict.parseObject(resp.body());
        }

        /**
         * Sends an authenticated POST JSON request to a {@code /__lab/*} control endpoint.
         *
         * @param path control route path
         * @param body JSON object body
         * @return parsed JSON response object
         * @throws IOException if HTTP call fails
         * @throws InterruptedException if interrupted
         */
        public Map<String, Object> postControlJson(String path, Map<String, Object> body)
                throws IOException, InterruptedException {
            HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(URI.create(baseUrl() + path))
                    .timeout(Duration.ofSeconds(15))
                    .header("X-Lab-Control-Token", controlToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JsonStrict.stringify(body), StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("POST " + path + " returned HTTP " + resp.statusCode());
            }
            return JsonStrict.parseObject(resp.body());
        }

        /**
         * Reads captured stdout.
         *
         * @return stdout text
         * @throws IOException if reading fails
         */
        public String readStdout() throws IOException { return process.readStdout(); }

        /**
         * Reads captured stderr.
         *
         * @return stderr text
         * @throws IOException if reading fails
         */
        public String readStderr() throws IOException { return process.readStderr(); }

        /**
         * Sends {@code POST /__lab/shutdown} and verifies process exit status 0 within 10 seconds.
         *
         * @return elapsed shutdown duration in milliseconds
         * @throws IOException if HTTP or process wait fails
         * @throws InterruptedException if interrupted
         */
        public long shutdownGracefullyAndVerifyExit() throws IOException, InterruptedException {
            if (closed) {
                return 0L;
            }
            closed = true;
            long start = System.nanoTime();
            try {
                postControlJson("/__lab/shutdown", Map.of());
                int rc = process.awaitExitOrKill(ProcessLauncher.STOP_DEADLINE);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (rc != 0) {
                    throw new IllegalStateException("Host exited with status " + rc + "\n"
                        + redactSecrets(process.readStderr()));
                }
                return elapsedMs;
            } finally {
                process.close();
            }
        }

        /** Stops the host gracefully if possible and reaps its entire descendant tree. */
        @Override
        public void close() {
            if (!closed) {
                closed = true;
                try {
                    postControlJson("/__lab/shutdown", Map.of());
                    process.awaitExitOrKill(ProcessLauncher.STOP_DEADLINE);
                } catch (Exception ignored) {
                    // Escalate to tree termination below.
                }
            }
            process.close();
        }
    }

    /**
     * Managed handle for a running {@code lab.raw.LoopbackRelayCli} process.
     */
    public static final class ManagedRelay implements AutoCloseable {
        /** Spawned loopback relay child process handle. */
        private final ProcessLauncher.ManagedProcess process;
        /** Loopback data-plane relay URI. */
        private final String relayUri;
        /** Loopback control-plane URI for configuring fault rules. */
        private final String controlUri;
        /** File path storing the relay control secret. */
        private final Path controlTokenFile;
        /** Ephemeral relay control secret. */
        private final String controlToken;
        /** HTTP client used for relay control-plane requests. */
        private final HttpClient http;

        /**
         * Stores a started relay handle.
         *
         * @param process managed process
         * @param relayUri loopback relay URI
         * @param controlUri loopback control URI
         * @param controlTokenFile relay secret file path
         * @param controlToken relay control secret
         */
        private ManagedRelay(
                ProcessLauncher.ManagedProcess process,
                String relayUri,
                String controlUri,
                Path controlTokenFile,
                String controlToken) {
            this.process = process;
            this.relayUri = relayUri;
            this.controlUri = controlUri;
            this.controlTokenFile = controlTokenFile;
            this.controlToken = controlToken;
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        }

        /**
         * Starts a {@code LoopbackRelayCli} in front of {@code upstream}.
         *
         * @param rawClassesDir compiled {@code lab.raw} classes directory
         * @param upstream live upstream host
         * @param attemptDir private attempt directory
         * @param tls optional private test CA for TLS termination
         * @param env isolated tool environment
         * @param label unique log directory label
         * @return started {@link ManagedRelay}
         * @throws IOException if spawning fails
         * @throws InterruptedException if interrupted awaiting readiness
         */
        public static ManagedRelay startRelay(
                Path rawClassesDir,
                ManagedHost upstream,
                Path attemptDir,
                TlsBundle tls,
                Map<String, String> env,
                String label) throws IOException, InterruptedException {
            Path relayDir = attemptDir.resolve("relays").resolve(label + "-" + UUID.randomUUID().toString().substring(0, 8));
            Files.createDirectories(relayDir);
            String token = randomHex(32);
            Path tokenFile = relayDir.resolve("relay.secret");
            Files.writeString(tokenFile, token, StandardCharsets.UTF_8);

            String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            List<String> cmd = new ArrayList<>(List.of(
                javaBin, "-Xmx256m", "-cp", rawClassesDir.toString(),
                "lab.raw.LoopbackRelayCli",
                "--upstream", upstream.baseUrl(),
                "--control-token-file", tokenFile.toString()
            ));
            if (tls != null) {
                cmd.addAll(List.of(
                    "--tls-cert", tls.serverCertPem().toString(),
                    "--tls-key", tls.serverKeyPem().toString(),
                    "--upstream-ca-cert", tls.caCertPem().toString()));
            }
            Path stdoutLog = relayDir.resolve("stdout.log");
            Path stderrLog = relayDir.resolve("stderr.log");
            ProcessLauncher.ManagedProcess proc = ProcessLauncher.launch(
                new ProcessLauncher.LaunchSpec(cmd, relayDir, env, false, stdoutLog, stderrLog));
            try {
                String line = awaitSingleReadinessLine(proc, stdoutLog, ProcessLauncher.READINESS_DEADLINE);
                Map<String, Object> obj = JsonStrict.parseObject(line);
                return new ManagedRelay(proc, (String) obj.get("uri"), (String) obj.get("controlUri"),
                    tokenFile, token);
            } catch (Exception ex) {
                proc.close();
                throw ex;
            }
        }

        /**
         * Returns the data-plane loopback relay URI.
         *
         * @return relay URI
         */
        public String relayUri() { return relayUri; }

        /**
         * Returns the control-plane loopback URI.
         *
         * @return control URI
         */
        public String controlUri() { return controlUri; }

        /**
         * Returns the relay secret file path.
         *
         * @return control token file path
         */
        public Path controlTokenFile() { return controlTokenFile; }

        /**
         * Returns the relay control secret.
         *
         * @return control token
         */
        public String controlToken() { return controlToken; }

        /**
         * Resets all relay rules and recorded events via {@code POST /__relay/reset}.
         *
         * @throws IOException if HTTP call fails
         * @throws InterruptedException if interrupted
         */
        public void reset() throws IOException, InterruptedException {
            postRelayJson("/__relay/reset", Map.of());
        }

        /**
         * Installs a fault rule via {@code POST /__relay/rules}.
         *
         * @param rule rule definition map
         * @return parsed response object containing assigned rule ID
         * @throws IOException if HTTP call fails
         * @throws InterruptedException if interrupted
         */
        public Map<String, Object> addRule(Map<String, Object> rule) throws IOException, InterruptedException {
            return postRelayJson("/__relay/rules", rule);
        }

        /**
         * Retrieves all recorded relay events via {@code GET /__relay/events}.
         *
         * @return list of event maps
         * @throws IOException if HTTP call fails
         * @throws InterruptedException if interrupted
         */
        @SuppressWarnings("unchecked")
        public List<Map<String, Object>> events() throws IOException, InterruptedException {
            HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(URI.create(controlUri + "/__relay/events"))
                    .timeout(Duration.ofSeconds(10))
                    .header("X-Relay-Control-Token", controlToken)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("GET /__relay/events returned " + resp.statusCode());
            }
            Map<String, Object> obj = JsonStrict.parseObject(resp.body());
            return (List<Map<String, Object>>) obj.get("events");
        }

        /**
         * Waits until the relay has observed at least {@code expectedCuts} transport-cut events
         * ({@code fault_cut_after} or {@code manual_cut}) within {@code timeout}.
         *
         * @param expectedCuts minimum number of observed cuts
         * @param timeout maximum monotonic wait duration
         * @return observed cut count once satisfied
         * @throws IOException if polling relay events fails
         * @throws InterruptedException if interrupted while waiting
         */
        public int awaitAfterTransportCuts(int expectedCuts, Duration timeout) throws IOException, InterruptedException {
            long endNanos = System.nanoTime() + timeout.toNanos();
            int seen = 0;
            while (System.nanoTime() < endNanos) {
                seen = 0;
                for (Map<String, Object> ev : events()) {
                    Object kind = ev.get("kind");
                    if ("fault_cut_after".equals(kind) || "manual_cut".equals(kind)) {
                        seen++;
                    }
                }
                if (seen >= expectedCuts) {
                    return seen;
                }
                TimeUnit.MILLISECONDS.sleep(50);
            }
            throw new IllegalStateException("Timed out waiting for " + expectedCuts
                + " relay transport cuts; observed " + seen);
        }

        /**
         * Sends an authenticated POST JSON request to {@code /__relay/*}.
         *
         * @param path relay control route path
         * @param body JSON object payload
         * @return parsed JSON response
         * @throws IOException if HTTP call fails
         * @throws InterruptedException if interrupted
         */
        private Map<String, Object> postRelayJson(String path, Map<String, Object> body)
                throws IOException, InterruptedException {
            HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(URI.create(controlUri + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("X-Relay-Control-Token", controlToken)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JsonStrict.stringify(body), StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("POST " + path + " returned " + resp.statusCode());
            }
            return JsonStrict.parseObject(resp.body());
        }

        /** Stops the relay process tree on close. */
        @Override
        public void close() {
            try {
                postRelayJson("/__relay/shutdown", Map.of());
                process.awaitExitOrKill(ProcessLauncher.STOP_DEADLINE);
            } catch (Exception ignored) {
                // Fall back to process.close() below.
            }
            process.close();
        }
    }

    /**
     * Waits for a child process to emit its single readiness JSON line before {@code deadline}.
     *
     * @param proc running process
     * @param stdoutLog stdout log file path
     * @param deadline monotonic readiness deadline
     * @return single trimmed readiness JSON line
     * @throws IOException if reading stdout fails
     * @throws InterruptedException if interrupted while polling
     */
    private static String awaitSingleReadinessLine(
            ProcessLauncher.ManagedProcess proc,
            Path stdoutLog,
            Duration deadline) throws IOException, InterruptedException {
        long endNanos = System.nanoTime() + deadline.toNanos();
        while (System.nanoTime() < endNanos) {
            if (Files.exists(stdoutLog)) {
                String content = Files.readString(stdoutLog, StandardCharsets.UTF_8);
                int nl = content.indexOf('\n');
                if (nl >= 0) {
                    String first = content.substring(0, nl).trim();
                    String rest = content.substring(nl + 1).trim();
                    if (!rest.isEmpty()) {
                        throw new IllegalStateException("Unexpected extra stdout beyond readiness line");
                    }
                    return first;
                }
            }
            if (!proc.handle().isAlive()) {
                throw new IllegalStateException("Child exited before readiness JSON.\nSTDERR:\n"
                    + redactSecrets(proc.readStderr()));
            }
            TimeUnit.MILLISECONDS.sleep(50);
        }
        throw new IllegalStateException("Timed out awaiting readiness JSON.\nSTDERR:\n"
            + redactSecrets(proc.readStderr()));
    }

    /**
     * Runs an OpenSSL command and asserts exit code 0.
     *
     * @param workDir working directory
     * @param command argv command
     * @throws IOException if process launch fails
     * @throws InterruptedException if interrupted
     */
    private static void runOpenssl(Path workDir, List<String> command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).directory(workDir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = p.waitFor();
        if (rc != 0) {
            throw new IllegalStateException("OpenSSL failed (" + rc + "): " + out);
        }
    }

    /**
     * Writes bytes atomically via sibling temp file, fsync, and {@code ATOMIC_MOVE}.
     *
     * @param target destination file path
     * @param bytes UTF-8 payload bytes
     * @param allowReplace whether replacing an existing file is permitted
     * @throws IOException if writing or moving fails
     */
    private static void writeBytesAtomically(Path target, byte[] bytes, boolean allowReplace) throws IOException {
        WorkRoots.rejectSymlinkComponents(target);
        if (!allowReplace && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Refusing to overwrite immutable file: " + target);
        }
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + UUID.randomUUID());
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            if (allowReplace) {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (IOException | RuntimeException ex) {
            Files.deleteIfExists(tmp);
            throw ex;
        }
    }

    /**
     * Generates a lowercase hex string of {@code byteCount} cryptographically random bytes.
     *
     * @param byteCount random byte count
     * @return lowercase hex token
     */
    private static String randomHex(int byteCount) {
        byte[] buf = new byte[byteCount];
        RANDOM.nextBytes(buf);
        return LOWER_HEX.formatHex(buf);
    }
}
