package lab.host;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.ProcessLauncher;
import lab.bootstrap.RoleChallenge;
import lab.bootstrap.RunManifest;

/**
 * Manages a live spawned {@code mvc} or {@code boot} Java host process with exact PID/challenge verification,
 * ephemeral secret files, private control API helpers, and guaranteed process-tree reaping within 10 seconds.
 */
public final class HostProcess implements AutoCloseable {
    /** Cryptographic RNG for per-process nonces and secrets. */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Lowercase hex encoder. */
    private static final HexFormat LOWER_HEX = HexFormat.of();

    /** Underlying managed process handle. */
    private final ProcessLauncher.ManagedProcess process;
    /** Verified readiness line emitted on stdout. */
    private final RoleChallenge.ReadinessLine readiness;
    /** Ephemeral private control token for {@code X-Lab-Control-Token}. */
    private final String controlToken;
    /** Path to the control token file for external drivers. */
    private final Path controlTokenFile;
    /** HTTP client configured with optional private CA trust. */
    private final HttpClient http;
    /** Optional HTTP URI reported by {@code GET /__lab/challenge}. */
    private final String httpUri;
    /** Optional HTTPS URI reported by {@code GET /__lab/challenge}. */
    private final String httpsUri;
    /** Whether shutdown has already been requested. */
    private boolean closed;

    /**
     * Stores an already-verified running host process and its control channel metadata.
     *
     * @param process spawned child process
     * @param readiness verified readiness line
     * @param controlToken private control secret
     * @param controlTokenFile secret file path
     * @param http HTTP client for private control calls
     * @param httpUri bound HTTP URI or null
     * @param httpsUri bound HTTPS URI or null
     */
    private HostProcess(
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
     * Launch options selecting classpath variant, TLS materials, security flags, and extra CLI switches.
     *
     * @param classpath exact runtime classpath string
     * @param profile host profile ({@code mvc} or {@code boot})
     * @param extraArgs additional CLI arguments (e.g., {@code --security-enabled}, {@code --context-path})
     * @param tlsCa optional private test CA for HTTPS verification
     * @param label unique log directory label
     */
    public record StartOptions(
        String classpath,
        String profile,
        List<String> extraArgs,
        TestTlsCa tlsCa,
        String label
    ) {}

    /**
     * Launches a standalone Java host process, verifies its single-line stdout readiness JSON against exact
     * spawned PID, role ({@code java-host}), profile, 128-bit challenge, and sealed Korda JAR SHA-256 digests,
     * and validates authenticated {@code GET /__lab/challenge}.
     *
     * @param manifest sealed run manifest
     * @param built built host descriptor with expected JAR digests
     * @param attemptDir attempt directory for ephemeral secrets and logs
     * @param opts launch options
     * @return verified running host handle
     * @throws IOException if spawning or reading fails
     * @throws GeneralSecurityException if TLS context setup fails
     * @throws InterruptedException if interrupted while awaiting readiness
     */
    public static HostProcess start(
            RunManifest manifest,
            HostBuildRunner.BuiltHost built,
            Path attemptDir,
            StartOptions opts) throws IOException, GeneralSecurityException, InterruptedException {
        Path procDir = attemptDir.resolve("hosts").resolve(opts.label() + "-" + UUID.randomUUID().toString().substring(0, 8));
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
        String mainClass = "mvc".equals(opts.profile())
            ? "host.signalr.mvc.MvcHostMain"
            : "host.signalr.boot.BootHostMain";

        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.add("-Xmx512m");
        cmd.add("-Dsr.expectedJava=" + manifest.tools().java());
        cmd.add("-Dsr.expectedCoreSha256=" + built.coreSha256());
        cmd.add("-Dsr.expectedSpringSha256=" + built.springSha256());
        cmd.add("-cp");
        cmd.add(opts.classpath());
        cmd.add(mainClass);
        cmd.add("--run-nonce");
        cmd.add(runNonce);
        cmd.add("--challenge");
        cmd.add(challenge);
        cmd.add("--control-token-file");
        cmd.add(controlFile.toString());
        cmd.add("--auth-secret-file");
        cmd.add(authFile.toString());
        cmd.addAll(opts.extraArgs());

        Map<String, String> env = Map.of(
            "TMPDIR", procDir.toString(),
            "HOME", procDir.toString()
        );
        Path stdoutLog = procDir.resolve("stdout.log");
        Path stderrLog = procDir.resolve("stderr.log");
        ProcessLauncher.ManagedProcess proc = ProcessLauncher.launch(
            new ProcessLauncher.LaunchSpec(cmd, procDir, env, false, stdoutLog, stderrLog));

        try {
            String line = awaitReadinessLine(proc, stdoutLog, ProcessLauncher.READINESS_DEADLINE);
            RoleChallenge.ReadinessLine readiness = RoleChallenge.parseAndVerify(
                line, runNonce, proc.pid(), "java-host", opts.profile(), challenge);

            if (!built.coreSha256().equals(readiness.libraryHashes().get("signalr"))) {
                throw new IllegalStateException("Host loaded signalr JAR digest mismatch with manifest");
            }
            if (!built.springSha256().equals(readiness.libraryHashes().get("signalr-spring"))) {
                throw new IllegalStateException("Host loaded signalr-spring JAR digest mismatch with manifest");
            }
            if (!manifest.tools().java().equals(readiness.runtimeVersions().get("java"))) {
                throw new IllegalStateException("Host reported JDK mismatch with manifest tools.java");
            }

            HttpClient.Builder httpBuilder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10));
            if (opts.tlsCa() != null) {
                SSLContext ssl = opts.tlsCa().createClientSslContext();
                httpBuilder.sslContext(ssl);
            }
            HttpClient http = httpBuilder.build();

            // Verify unauthenticated /__lab/challenge fails closed with 401.
            HttpResponse<String> unauth = http.send(
                HttpRequest.newBuilder(URI.create(readiness.uri() + "/__lab/challenge"))
                    .timeout(Duration.ofSeconds(10))
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString());
            if (unauth.statusCode() != 401) {
                throw new IllegalStateException("Expected 401 on unauthenticated /__lab/challenge, got " + unauth.statusCode());
            }

            // Verify authenticated /__lab/challenge echoes exact PID, role, profile, and 128-bit challenge.
            HttpResponse<String> chalResp = http.send(
                HttpRequest.newBuilder(URI.create(readiness.uri() + "/__lab/challenge"))
                    .timeout(Duration.ofSeconds(10))
                    .header("X-Lab-Control-Token", controlToken)
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString());
            if (chalResp.statusCode() != 200) {
                throw new IllegalStateException("Authenticated /__lab/challenge failed with " + chalResp.statusCode());
            }
            Map<String, Object> chalObj = JsonStrict.parseObject(chalResp.body());
            if (!challenge.equals(chalObj.get("challenge"))
                    || !Long.valueOf(proc.pid()).equals(chalObj.get("pid"))
                    || !"java-host".equals(chalObj.get("role"))
                    || !opts.profile().equals(chalObj.get("profile"))) {
                throw new IllegalStateException("Authenticated /__lab/challenge mismatch: " + chalResp.body());
            }
            String httpUri = chalObj.get("httpUri") instanceof String s ? s : null;
            String httpsUri = chalObj.get("httpsUri") instanceof String s ? s : null;
            return new HostProcess(proc, readiness, controlToken, controlFile, http, httpUri, httpsUri);
        } catch (Exception ex) {
            proc.close();
            throw ex;
        }
    }

    /**
     * Returns the verified readiness record.
     *
     * @return verified readiness line
     */
    public RoleChallenge.ReadinessLine readiness() {
        return readiness;
    }

    /**
     * Returns the primary listening base URI (HTTPS if bound, else HTTP).
     *
     * @return base URI string without trailing slash
     */
    public String baseUrl() {
        return readiness.uri().toString();
    }

    /**
     * Returns the bound HTTP URI, or null if HTTPS-only.
     *
     * @return HTTP URI or null
     */
    public String httpUri() {
        return httpUri;
    }

    /**
     * Returns the bound HTTPS URI, or null if HTTP-only.
     *
     * @return HTTPS URI or null
     */
    public String httpsUri() {
        return httpsUri;
    }

    /**
     * Returns the private control token for {@code X-Lab-Control-Token}.
     *
     * @return control secret
     */
    public String controlToken() {
        return controlToken;
    }

    /**
     * Returns the path to the private control token file.
     *
     * @return control token file path
     */
    public Path controlTokenFile() {
        return controlTokenFile;
    }

    /**
     * Mints an ephemeral signed bearer token via {@code POST /__lab/tokens}.
     *
     * @param sub subject ({@code userA}, {@code userB}, {@code userC})
     * @param tenant tenant ({@code tenant1}, {@code tenant2})
     * @param scopes scope list
     * @param lifetimeSeconds optional lifetime in seconds
     * @return parsed JSON response map including {@code token} and {@code tokenId}
     * @throws IOException if HTTP call fails
     * @throws InterruptedException if interrupted
     */
    public Map<String, Object> mintToken(String sub, String tenant, List<String> scopes, Long lifetimeSeconds)
            throws IOException, InterruptedException {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("sub", sub);
        req.put("tenant", tenant);
        req.put("scopes", scopes);
        if (lifetimeSeconds != null) {
            req.put("lifetimeSeconds", lifetimeSeconds);
        }
        return postControlJson("/__lab/tokens", req);
    }

    /**
     * Revokes a token ID via {@code POST /__lab/tokens/revoke}.
     *
     * @param tokenId token identifier to revoke
     * @throws IOException if HTTP call fails
     * @throws InterruptedException if interrupted
     */
    public void revokeToken(String tokenId) throws IOException, InterruptedException {
        postControlJson("/__lab/tokens/revoke", Map.of("tokenId", tokenId));
    }

    /**
     * Invokes {@code POST /__lab/chat/announce} for the given {@code /chat} connection ID.
     *
     * @param connectionId caller connection ID
     * @throws IOException if HTTP call fails
     * @throws InterruptedException if interrupted
     */
    public void chatAnnounce(String connectionId) throws IOException, InterruptedException {
        postControlJson("/__lab/chat/announce", Map.of("connectionId", connectionId));
    }

    /**
     * Reads {@code GET /__lab/observations}.
     *
     * @return parsed observations JSON map
     * @throws IOException if HTTP call fails
     * @throws InterruptedException if interrupted
     */
    public Map<String, Object> observations() throws IOException, InterruptedException {
        HttpResponse<String> resp = http.send(
            HttpRequest.newBuilder(URI.create(baseUrl() + "/__lab/observations"))
                .timeout(Duration.ofSeconds(10))
                .header("X-Lab-Control-Token", controlToken)
                .GET().build(),
            HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("GET /__lab/observations returned " + resp.statusCode());
        }
        return JsonStrict.parseObject(resp.body());
    }

    /**
     * Returns the count of currently tracked active connections reported by {@code GET /__lab/observations}.
     *
     * @return active connection count
     * @throws IOException if HTTP call fails
     * @throws InterruptedException if interrupted
     */
    public int activeConnectionCount() throws IOException, InterruptedException {
        Object active = observations().get("activeConnections");
        if (active instanceof Map<?, ?> map) {
            return map.size();
        }
        throw new IllegalStateException("Missing or malformed activeConnections observation");
    }

    /**
     * Reads the full captured stderr diagnostic log of this host process.
     *
     * @return stderr text
     * @throws IOException if reading fails
     */
    public String readStderr() throws IOException {
        return process.readStderr();
    }

    /**
     * Reads the full captured stdout stream of this host process.
     *
     * @return stdout text
     * @throws IOException if reading fails
     */
    public String readStdout() throws IOException {
        return process.readStdout();
    }

    /**
     * Requests graceful shutdown via {@code POST /__lab/shutdown} and asserts the host exits with status 0
     * within {@link ProcessLauncher#STOP_DEADLINE} (10 seconds).
     *
     * @throws IOException if shutdown request fails
     * @throws InterruptedException if interrupted
     */
    public void shutdownGracefullyAndVerifyExit() throws IOException, InterruptedException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            postControlJson("/__lab/shutdown", Map.of());
            int rc = process.awaitExitOrKill(ProcessLauncher.STOP_DEADLINE);
            if (rc != 0) {
                throw new IllegalStateException("Host exited with non-zero code " + rc + " after /__lab/shutdown\n"
                    + process.readStderr());
            }
        } finally {
            process.close();
        }
    }

    /** Ensures the host process and all descendants are terminated within 10 seconds on close. */
    @Override
    public void close() {
        if (!closed) {
            closed = true;
            try {
                postControlJson("/__lab/shutdown", Map.of());
                process.awaitExitOrKill(ProcessLauncher.STOP_DEADLINE);
            } catch (Exception ignored) {
                // Fall back to process.close() which kills the entire process tree.
            }
        }
        process.close();
    }

    /**
     * Sends an authenticated POST JSON request to a private {@code /__lab/*} route.
     *
     * @param path route path starting with {@code /__lab/}
     * @param body JSON object payload
     * @return parsed JSON response object
     * @throws IOException if I/O fails
     * @throws InterruptedException if interrupted
     */
    Map<String, Object> postControlJson(String path, Map<String, Object> body)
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
            throw new IllegalStateException("POST " + path + " failed with HTTP " + resp.statusCode() + ": " + resp.body());
        }
        return JsonStrict.parseObject(resp.body());
    }

    /**
     * Polls {@code stdoutLog} up to {@code deadline} until the single readiness JSON line appears,
     * failing immediately if the process terminates early or emits extra stdout lines.
     *
     * @param proc running managed process
     * @param stdoutLog path to stdout capture file
     * @param deadline monotonic readiness deadline
     * @return single readiness JSON line
     * @throws IOException if reading logs fails
     * @throws InterruptedException if interrupted while polling
     */
    private static String awaitReadinessLine(
            ProcessLauncher.ManagedProcess proc,
            Path stdoutLog,
            Duration deadline) throws IOException, InterruptedException {
        long endNanos = System.nanoTime() + deadline.toNanos();
        while (System.nanoTime() < endNanos) {
            if (Files.exists(stdoutLog)) {
                String content = Files.readString(stdoutLog, StandardCharsets.UTF_8);
                int nl = content.indexOf('\n');
                if (nl >= 0) {
                    String firstLine = content.substring(0, nl).trim();
                    String remainder = content.substring(nl + 1).trim();
                    if (!remainder.isEmpty()) {
                        throw new IllegalStateException("Host emitted extra stdout lines beyond readiness JSON: " + remainder);
                    }
                    return firstLine;
                }
            }
            if (!proc.handle().isAlive()) {
                throw new IllegalStateException("Host exited prematurely before emitting readiness JSON.\nSTDOUT:\n"
                    + proc.readStdout() + "\nSTDERR:\n" + proc.readStderr());
            }
            TimeUnit.MILLISECONDS.sleep(50);
        }
        throw new IllegalStateException("Timed out waiting for host readiness JSON.\nSTDERR:\n" + proc.readStderr());
    }

    /**
     * Generates a lowercase hexadecimal string from {@code byteCount} random bytes.
     *
     * @param byteCount number of random bytes
     * @return lowercase hex string
     */
    private static String randomHex(int byteCount) {
        byte[] b = new byte[byteCount];
        RANDOM.nextBytes(b);
        return LOWER_HEX.formatHex(b);
    }
}
