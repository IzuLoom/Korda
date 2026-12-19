package host.signalr.boot;

import io.github.izuloom.korda.signalr.SignalRServer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * Spring MVC controller exposing the unrelated {@code GET /health} route and all ReferenceHost-compatible
 * private {@code /__lab/*} control endpoints authenticated via constant-time {@code X-Lab-Control-Token}.
 */
@Controller
public final class LabControlController {
    /** Host configuration. */
    private final HostConfig config;
    /** Shared observation and barrier state. */
    private final LabState state;
    /** Lab token authority. */
    private final LabTokenService tokens;
    /** Verified startup provenance report. */
    private final HostProvenance.Report provenance;
    /** Lazy provider for {@link SignalRServer} avoiding bean creation cycles. */
    private final ObjectProvider<SignalRServer> serverProvider;
    /** Supplier of bound HTTP/HTTPS addresses once Tomcat has started. */
    private final Supplier<BoundAddresses> addressesSupplier;
    /** Async shutdown trigger callback. */
    private final Runnable shutdownAction;
    /** UTF-8 bytes of the expected control token. */
    private final byte[] expectedControlBytes;

    /**
     * Bound loopback listener URIs exposed via readiness and {@code GET /__lab/challenge}.
     *
     * @param primaryUri primary loopback URI (HTTPS if present, else HTTP)
     * @param httpUri HTTP loopback URI or null in HTTPS-only mode
     * @param httpsUri HTTPS loopback URI or null in HTTP-only mode
     */
    public record BoundAddresses(String primaryUri, String httpUri, String httpsUri) {}

    /**
     * Creates the private lab control controller.
     *
     * @param config host configuration
     * @param state observation and barrier state
     * @param tokens token authority
     * @param provenance startup provenance report
     * @param serverProvider lazy provider for the managed {@link SignalRServer}
     * @param addressesSupplier supplier of bound loopback URIs
     * @param shutdownAction asynchronous host shutdown trigger
     */
    public LabControlController(
            HostConfig config,
            LabState state,
            LabTokenService tokens,
            HostProvenance.Report provenance,
            ObjectProvider<SignalRServer> serverProvider,
            Supplier<BoundAddresses> addressesSupplier,
            Runnable shutdownAction) {
        this.config = config;
        this.state = state;
        this.tokens = tokens;
        this.provenance = provenance;
        this.serverProvider = serverProvider;
        this.addressesSupplier = addressesSupplier;
        this.shutdownAction = shutdownAction;
        this.expectedControlBytes = config.controlToken().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Unrelated ordinary MVC route verifying non-SignalR endpoints retain normal behavior under SR-S01.
     *
     * @param resp outgoing HTTP response
     * @throws IOException if writing fails
     */
    @GetMapping("/health")
    public void health(HttpServletResponse resp) throws IOException {
        resp.setStatus(200);
        resp.setContentType("text/plain;charset=UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        byte[] bytes = "ok".getBytes(StandardCharsets.UTF_8);
        resp.setContentLength(bytes.length);
        resp.getOutputStream().write(bytes);
    }

    /**
     * Returns the readiness object plus {@code httpUri} and {@code httpsUri} after control token authentication.
     *
     * @param req incoming HTTP request
     * @param resp outgoing HTTP response
     * @throws IOException if writing fails
     */
    @GetMapping("/__lab/challenge")
    public void challenge(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorize(req, resp)) {
            return;
        }
        BoundAddresses addrs = addressesSupplier.get();
        Map<String, Object> payload = buildReadinessMap(config, provenance, addrs.primaryUri());
        payload.put("httpUri", addrs.httpUri());
        payload.put("httpsUri", addrs.httpsUri());
        writeJson(resp, 200, payload);
    }

    /**
     * Mints an ephemeral signed lab bearer token matching {@code ReferenceHost/HostRunner.cs}.
     *
     * @param req incoming HTTP request
     * @param resp outgoing HTTP response
     * @throws IOException if reading or writing fails
     */
    @PostMapping("/__lab/tokens")
    public void mintToken(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorize(req, resp)) {
            return;
        }
        Map<String, Object> body = readJsonObject(req);
        String sub = optionalString(body, "sub", "userA");
        String tenant = optionalString(body, "tenant", "tenant1");
        if (!LabTokenService.isSubject(sub) || !LabTokenService.isTenant(tenant)) {
            writeJson(resp, 400, Map.of("error", "invalid_fixture_identity"));
            return;
        }
        List<String> scopes = new ArrayList<>();
        if (body.get("scopes") instanceof List<?> rawScopes) {
            for (Object item : rawScopes) {
                if (item instanceof String s) {
                    scopes.add(s);
                }
            }
        }
        Long lifetimeSeconds = optionalLong(body, "lifetimeSeconds");
        Long expiresAtUnix = optionalLong(body, "expiresAtUnix");
        String tokenId = body.get("tokenId") instanceof String s ? s : null;
        LabTokenService.MintedToken minted = tokens.mint(sub, tenant, scopes, lifetimeSeconds, expiresAtUnix, tokenId);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", minted.token());
        out.put("sub", minted.payload().sub());
        out.put("tenant", minted.payload().tenant());
        out.put("scopes", minted.payload().scopes());
        out.put("exp", minted.payload().expUnixSeconds());
        out.put("tokenId", minted.payload().tokenId());
        writeJson(resp, 200, out);
    }

    /**
     * Revokes a token ID or subject, or clears all active revocations when {@code reset=true}.
     *
     * @param req incoming HTTP request
     * @param resp outgoing HTTP response
     * @throws IOException if reading or writing fails
     */
    @PostMapping("/__lab/tokens/revoke")
    public void revokeToken(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorize(req, resp)) {
            return;
        }
        Map<String, Object> body = readJsonObject(req);
        if (Boolean.TRUE.equals(body.get("reset"))) {
            tokens.clearRevocations();
            writeJson(resp, 200, Map.of("ok", true));
            return;
        }
        if (body.get("tokenId") instanceof String tid && !tid.isBlank()) {
            tokens.revokeToken(tid);
        }
        if (body.get("sub") instanceof String sub && !sub.isBlank()) {
            String tenant = optionalString(body, "tenant", "tenant1");
            tokens.revokeSubject(sub, tenant);
        }
        writeJson(resp, 200, Map.of("ok", true));
    }

    /**
     * Updates mutable authentication refresh policy settings and returns the updated policy snapshot.
     *
     * @param req incoming HTTP request
     * @param resp outgoing HTTP response
     * @throws IOException if reading or writing fails
     */
    @PostMapping("/__lab/policy")
    public void updatePolicy(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorize(req, resp)) {
            return;
        }
        Map<String, Object> body = readJsonObject(req);
        if (body.get("vetoRefresh") instanceof Boolean vr) {
            state.policy().vetoRefresh(vr);
        }
        if (body.get("allowScopeChange") instanceof Boolean asc) {
            state.policy().allowScopeChange(asc);
        }
        if (body.get("vetoReason") instanceof String reason) {
            state.policy().vetoReason(reason);
        }
        Long delay = optionalLong(body, "refreshBarrierDelayMs");
        if (delay != null) {
            state.policy().refreshBarrierDelayMs(Math.toIntExact(delay));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("vetoRefresh", state.policy().vetoRefresh());
        out.put("allowScopeChange", state.policy().allowScopeChange());
        out.put("vetoReason", state.policy().vetoReason());
        out.put("refreshBarrierDelayMs", state.policy().refreshBarrierDelayMs());
        writeJson(resp, 200, out);
    }

    /**
     * Arms, awaits, releases, or resets private synchronization barriers matching {@code ReferenceHost}.
     *
     * @param req incoming HTTP request
     * @param resp outgoing HTTP response
     * @throws IOException if reading or writing fails
     */
    @PostMapping("/__lab/barrier")
    public void barrier(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorize(req, resp)) {
            return;
        }
        Map<String, Object> body = readJsonObject(req);
        String action = optionalString(body, "action", "");
        String name = optionalString(body, "name", "");
        switch (action) {
            case "arm" -> {
                state.armBarrier(name);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("action", "arm");
                out.put("name", name);
                writeJson(resp, 200, out);
            }
            case "wait" -> {
                Long timeout = optionalLong(body, "timeoutMs");
                int timeoutMs = timeout == null ? 15_000 : Math.toIntExact(timeout);
                boolean arrived;
                try {
                    arrived = state.waitForBarrierHit(name, timeoutMs);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    arrived = false;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", arrived);
                out.put("action", action);
                out.put("name", name);
                out.put("arrived", arrived);
                writeJson(resp, arrived ? 200 : 409, out);
            }
            case "release" -> {
                Long rawCount = optionalLong(body, "count");
                int count = rawCount == null ? 1 : Math.toIntExact(rawCount);
                boolean disarm = Boolean.TRUE.equals(body.get("disarm"));
                boolean released = state.releaseBarrier(name, count, disarm);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", released);
                out.put("action", action);
                out.put("name", name);
                out.put("count", count);
                writeJson(resp, released ? 200 : 409, out);
            }
            case "reset" -> {
                state.resetBarriers();
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ok", true);
                out.put("action", "reset");
                writeJson(resp, 200, out);
            }
            default -> writeJson(resp, 400, Map.of("error", "unknown_barrier_action"));
        }
    }

    /**
     * Returns the current observation snapshot including counted totals, active connections, barriers, and events.
     *
     * @param req incoming HTTP request
     * @param resp outgoing HTTP response
     * @throws IOException if writing fails
     */
    @GetMapping("/__lab/observations")
    public void observations(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorize(req, resp)) {
            return;
        }
        writeJson(resp, 200, state.snapshot());
    }

    /**
     * Resets counted totals, events, and auth refresh counts while preserving live active connection tracking.
     *
     * @param req incoming HTTP request
     * @param resp outgoing HTTP response
     * @throws IOException if writing fails
     */
    @PostMapping("/__lab/observations/reset")
    public void resetObservations(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorize(req, resp)) {
            return;
        }
        state.resetObservations();
        writeJson(resp, 200, Map.of("ok", true));
    }

    /**
     * Invokes the exact SR-API {@code announce(server, connectionId)} example on {@code /chat}.
     *
     * @param req incoming HTTP request
     * @param resp outgoing HTTP response
     * @throws IOException if reading or writing fails
     */
    @PostMapping("/__lab/chat/announce")
    public void chatAnnounce(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorize(req, resp)) {
            return;
        }
        Map<String, Object> body = readJsonObject(req);
        String connectionId = body.get("connectionId") instanceof String s ? s : "";
        if (connectionId.isBlank()) {
            writeJson(resp, 400, Map.of("error", "missing_connection_id"));
            return;
        }
        SignalRServer server = serverProvider.getObject();
        try {
            LabEndpoints.announce(server, connectionId).toCompletableFuture().get(10, TimeUnit.SECONDS);
            writeJson(resp, 200, Map.of("ok", true));
        } catch (Exception ex) {
            writeJson(resp, 500, Map.of("error", "announce_failed"));
        }
    }

    /**
     * Triggers asynchronous orderly host shutdown after 50 ms so the HTTP response flushes cleanly.
     *
     * @param req incoming HTTP request
     * @param resp outgoing HTTP response
     * @throws IOException if writing fails
     */
    @PostMapping("/__lab/shutdown")
    public void shutdown(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!authorize(req, resp)) {
            return;
        }
        CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS).execute(shutdownAction);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("shuttingDown", true);
        writeJson(resp, 200, out);
    }

    /**
     * Builds the exact 8-key readiness JSON map matching {@code lab.bootstrap.RoleChallenge.ReadinessLine}.
     *
     * @param cfg host configuration
     * @param provenance verified provenance report
     * @param primaryUri primary loopback URI
     * @return ordered 8-key readiness map
     */
    public static Map<String, Object> buildReadinessMap(
            HostConfig cfg,
            HostProvenance.Report provenance,
            String primaryUri) {
        Map<String, Object> readiness = new LinkedHashMap<>();
        readiness.put("runNonce", cfg.runNonce());
        readiness.put("pid", ProcessHandle.current().pid());
        readiness.put("role", "java-host");
        readiness.put("profile", "boot");
        readiness.put("uri", primaryUri);
        readiness.put("challenge", cfg.challenge());
        readiness.put("runtimeVersions", provenance.runtimeVersions());
        readiness.put("libraryHashes", provenance.libraryHashes());
        return readiness;
    }

    /**
     * Authenticates a private control request using constant-time comparison of {@code X-Lab-Control-Token}.
     *
     * @param req incoming HTTP request
     * @param resp outgoing HTTP response
     * @return true if authorized, false after writing 401 JSON
     * @throws IOException if writing 401 fails
     */
    private boolean authorize(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String provided = req.getHeader("X-Lab-Control-Token");
        if (provided == null
                || !MessageDigest.isEqual(provided.getBytes(StandardCharsets.UTF_8), expectedControlBytes)) {
            writeJson(resp, 401, Map.of("error", "unauthorized_lab_control"));
            return false;
        }
        return true;
    }

    /**
     * Reads and parses an optional JSON request body.
     *
     * @param req incoming HTTP request
     * @return parsed map, or empty map when body is blank
     * @throws IOException if reading fails
     */
    private static Map<String, Object> readJsonObject(HttpServletRequest req) throws IOException {
        String raw = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) {
            return Map.of();
        }
        return HostJson.parseObject(raw);
    }

    /**
     * Writes a UTF-8 JSON response with {@code Cache-Control: no-store} and exact byte length.
     *
     * @param resp outgoing HTTP response
     * @param status HTTP status code
     * @param body JSON-serializable payload
     * @throws IOException if writing fails
     */
    private static void writeJson(HttpServletResponse resp, int status, Object body) throws IOException {
        byte[] bytes = HostJson.stringify(body).getBytes(StandardCharsets.UTF_8);
        resp.setStatus(status);
        resp.setContentType("application/json");
        resp.setHeader("Cache-Control", "no-store");
        resp.setContentLength(bytes.length);
        resp.getOutputStream().write(bytes);
    }

    /**
     * Reads an optional string field from a parsed JSON map.
     *
     * @param map parsed map
     * @param key key name
     * @param fallback default value
     * @return string value or fallback
     */
    private static String optionalString(Map<String, Object> map, String key, String fallback) {
        Object val = map.get(key);
        return val instanceof String s ? s : fallback;
    }

    /**
     * Reads an optional integral field from a parsed JSON map.
     *
     * @param map parsed map
     * @param key key name
     * @return integral value or null
     */
    private static Long optionalLong(Map<String, Object> map, String key) {
        Object val = map.get(key);
        return val instanceof Number n ? n.longValue() : null;
    }
}
