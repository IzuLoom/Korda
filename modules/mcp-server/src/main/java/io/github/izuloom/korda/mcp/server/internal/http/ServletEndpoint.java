package io.github.izuloom.korda.mcp.server.internal.http;

import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolDirectory;
import io.github.izuloom.korda.mcp.server.RunningServer;
import io.github.izuloom.korda.mcp.server.internal.Registry;
import io.github.izuloom.korda.mcp.server.internal.ServerChecks;
import io.github.izuloom.korda.mcp.server.internal.ServerPreflightMapper;
import io.github.izuloom.korda.mcp.server.internal.legacy.LegacyServerAdapter;
import io.github.izuloom.korda.mcp.server.internal.modern.ModernServerAdapter;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import io.modelcontextprotocol.server.McpAsyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRegistration;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Jakarta Servlet 6.1.0 {@link RunningServer} mount enforcing Host/Origin validation, per-request
 * authentication with 401 discovery challenge, 1 MiB body limit (413), strict UTF-8 and JSON-RPC
 * envelope preflight, modern mirrored header validation (400 / {@code -32020}), legacy stateful
 * session-to-identity binding (128 sessions / 5-minute inactivity ceiling), and exact raw argument
 * span capture before delegating to the pinned modern or legacy SDK Servlet transport.
 */
public final class ServletEndpoint implements RunningServer {
    /** Maximum active legacy HTTP sessions per endpoint. */
    public static final int MAX_LEGACY_SESSIONS = 128;

    /** Legacy HTTP session inactivity ceiling. */
    public static final Duration LEGACY_SESSION_INACTIVITY = Duration.ofMinutes(5);

    private static final String REQUEST_IDENTITY_ATTR = "korda.mcp.verifiedIdentity";
    private static final String MOUNTED_PATHS_ATTR = "korda.mcp.mountedPaths";

    private final Registry registry;
    private final GuardedMcpServlet servlet;
    private final Executor executor;
    private final Clock clock;
    private final AutoCloseable sdkCloser;
    private final AtomicReference<CompletableFuture<Void>> drainFuture = new AtomicReference<>();

    /** Creates an active Servlet endpoint handle. */
    private ServletEndpoint(
            Registry registry,
            GuardedMcpServlet servlet,
            Executor executor,
            Clock clock,
            AutoCloseable sdkCloser) {
        this.registry = registry;
        this.servlet = servlet;
        this.executor = executor;
        this.clock = clock;
        this.sdkCloser = sdkCloser;
    }

    /**
     * Mounts an authenticated MCP Servlet on {@code path} inside {@code context} before container
     * startup, rejecting duplicate routes or already-started contexts without exposing any handler.
     *
     * @param registry owning copy-on-write catalog
     * @param profile selected MCP protocol profile
     * @param path exact absolute Servlet route
     * @param context target Jakarta ServletContext
     * @param authenticatedIdentity per-request host authenticator
     * @param executor host worker executor
     * @param clock UTC clock
     * @param traceId setup trace identifier
     * @return active {@link RunningServer}
     */
    @SuppressWarnings("unchecked")
    public static RunningServer mount(
            Registry registry,
            Profile profile,
            String path,
            ServletContext context,
            Function<HttpServletRequest, Identity> authenticatedIdentity,
            Executor executor,
            Clock clock,
            String traceId) {
        Set<String> mountedPaths;
        synchronized (context) {
            Object attr = context.getAttribute(MOUNTED_PATHS_ATTR);
            if (attr instanceof Set<?> existing) {
                mountedPaths = (Set<String>) existing;
            } else {
                mountedPaths = ConcurrentHashMap.newKeySet();
                context.setAttribute(MOUNTED_PATHS_ATTR, mountedPaths);
            }
            if (mountedPaths.contains(path)) {
                throw new IllegalStateException("Duplicate MCP Servlet route: " + path);
            }
            for (ServletRegistration existingReg : context.getServletRegistrations().values()) {
                if (existingReg.getMappings().contains(path)) {
                    throw new IllegalStateException("Servlet route already mapped: " + path);
                }
            }
        }

        ServerPreflightMapper mapper = ServerPreflightMapper.create(traceId);
        HttpServlet delegateServlet;
        AutoCloseable sdkCloser;

        if (profile == Profile.MODERN_20260728) {
            McpServer modernServer = ModernServerAdapter.build(registry, mapper, null);
            HttpServletMcpTransport transport = HttpServletMcpTransport.builder(modernServer)
                    .jsonMapper(mapper)
                    .endpoint(path)
                    .maxRequestSize(ServerChecks.MAX_FRAME_BYTES)
                    .contextExtractor(ServletEndpoint::extractContext)
                    .build();
            delegateServlet = transport;
            sdkCloser = () -> {
                transport.closeGracefully();
                modernServer.closeGracefully();
            };
        } else {
            HttpServletStreamableServerTransportProvider provider =
                    HttpServletStreamableServerTransportProvider.builder()
                            .jsonMapper(mapper)
                            .mcpEndpoint(path)
                            .maxRequestSize(ServerChecks.MAX_FRAME_BYTES)
                            .contextExtractor(ServletEndpoint::extractContext)
                            .build();
            McpAsyncServer legacyServer = LegacyServerAdapter.buildHttp(provider, registry, mapper);
            delegateServlet = provider;
            sdkCloser = () -> {
                try {
                    legacyServer.closeGracefully().block(Duration.ofSeconds(2));
                } catch (Throwable ignored) {
                    // Best-effort close.
                }
            };
        }

        GuardedMcpServlet wrapper = new GuardedMcpServlet(
                profile, delegateServlet, authenticatedIdentity, mapper, clock);

        String servletName = "korda-mcp-" + profile.name().toLowerCase(java.util.Locale.ROOT)
                + "-" + ServerChecks.randomHex128().substring(0, 8);
        ServletRegistration.Dynamic dynamic = context.addServlet(servletName, wrapper);
        if (dynamic == null) {
            closeQuietly(sdkCloser);
            throw new IllegalStateException("Failed to register Servlet on ServletContext");
        }
        dynamic.setAsyncSupported(true);
        Set<String> conflicts = dynamic.addMapping(path);
        if (conflicts != null && !conflicts.isEmpty()) {
            closeQuietly(sdkCloser);
            throw new IllegalStateException("Duplicate Servlet route mapping: " + path);
        }
        mountedPaths.add(path);
        return new ServletEndpoint(registry, wrapper, executor, clock, sdkCloser);
    }

    /** Returns the read-only identity-filtered {@link ToolDirectory} for this endpoint. */
    @Override
    public ToolDirectory directory() {
        return registry.directory();
    }

    /** Seals admission, stops accepting requests, drains active calls, and closes SDK transport. */
    @Override
    public CompletionStage<Void> drain(Instant deadline) {
        Objects.requireNonNull(deadline, "deadline");
        CompletableFuture<Void> existing = drainFuture.get();
        if (existing != null) {
            return existing.minimalCompletionStage();
        }
        CompletableFuture<Void> created = new CompletableFuture<>();
        if (!drainFuture.compareAndSet(null, created)) {
            return drainFuture.get().minimalCompletionStage();
        }
        servlet.stopAccepting();
        registry.dispatch().sealAdmission();
        registry.markClosed();
        registry.dispatch().drainActive(deadline).whenCompleteAsync((ignored, err) -> {
            closeQuietly(sdkCloser);
            created.complete(null);
        }, executor);
        return created.minimalCompletionStage();
    }

    /** Initiates an idempotent nonblocking drain capped at five seconds. */
    @Override
    public void close() {
        drain(clock.instant().plusSeconds(5));
    }

    /** Extracts the pre-verified {@link Identity} placed into request attributes by {@link GuardedMcpServlet}. */
    private static McpTransportContext extractContext(HttpServletRequest req) {
        Object id = req.getAttribute(REQUEST_IDENTITY_ATTR);
        if (id instanceof Identity verified) {
            return McpTransportContext.create(Map.of(ModernServerAdapter.IDENTITY_CONTEXT_KEY, verified));
        }
        return McpTransportContext.EMPTY;
    }

    /** Silently closes an AutoCloseable during shutdown or failed mount cleanup. */
    private static void closeQuietly(AutoCloseable c) {
        try {
            c.close();
        } catch (Exception ignored) {
            // Suppress close errors.
        }
    }

    /** Bound legacy HTTP session metadata enforcing identity pinning and 5-minute inactivity expiry. */
    private static final class LegacySessionBinding {
        private final String domain;
        private final String subjectRef;
        private final Set<String> scopes;
        private final long policyEpoch;
        private final Instant identityExpiresAt;
        private volatile Instant lastActive;

        /** Creates a session binding pinned to {@code identity}. */
        private LegacySessionBinding(Identity identity, Instant now) {
            this.domain = identity.domain();
            this.subjectRef = identity.subjectRef();
            this.scopes = identity.scopes();
            this.policyEpoch = identity.policyEpoch();
            this.identityExpiresAt = identity.expiresAt();
            this.lastActive = now;
        }

        /** Checks whether {@code candidate} matches the original session partition. */
        private boolean matches(Identity candidate) {
            return domain.equals(candidate.domain())
                    && subjectRef.equals(candidate.subjectRef())
                    && scopes.equals(candidate.scopes())
                    && policyEpoch == candidate.policyEpoch();
        }

        /** Checks whether this session has exceeded identity expiry or 5-minute inactivity. */
        private boolean isExpired(Instant now) {
            return !identityExpiresAt.isAfter(now)
                    || lastActive.plus(LEGACY_SESSION_INACTIVITY).isBefore(now);
        }

        /** Refreshes the last-active timestamp. */
        private void touch(Instant now) {
            this.lastActive = now;
        }
    }

    /**
     * Strict ingress-guarding {@link HttpServlet} wrapping the pinned SDK Servlet transport.
     */
    private static final class GuardedMcpServlet extends HttpServlet {
        private static final long serialVersionUID = 1L;
        private final Profile profile;
        private final HttpServlet delegate;
        private final transient Function<HttpServletRequest, Identity> authenticator;
        private final transient ServerPreflightMapper mapper;
        private final transient Clock clock;
        private final AtomicBoolean accepting = new AtomicBoolean(true);
        private final transient Map<String, LegacySessionBinding> legacySessions = new ConcurrentHashMap<>();

        /** Constructs a guarded Servlet wrapper. */
        private GuardedMcpServlet(
                Profile profile,
                HttpServlet delegate,
                Function<HttpServletRequest, Identity> authenticator,
                ServerPreflightMapper mapper,
                Clock clock) {
            this.profile = profile;
            this.delegate = delegate;
            this.authenticator = authenticator;
            this.mapper = mapper;
            this.clock = clock;
        }

        /** Initializes the wrapped SDK Servlet with the container's {@link ServletConfig}. */
        @Override
        public void init(ServletConfig config) throws ServletException {
            super.init(config);
            delegate.init(config);
        }

        /** Marks this Servlet closed so all subsequent requests fail with 503 and zero dispatches. */
        private void stopAccepting() {
            accepting.set(false);
            legacySessions.clear();
        }

        /** Validates Host, Origin, authentication, headers, size, UTF-8, and session binding before SDK dispatch. */
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp)
                throws ServletException, IOException {
            if (!accepting.get()) {
                writeJsonError(resp, 503, "null", -32000, "Service unavailable");
                return;
            }
            if (!validateHostHeader(req)) {
                writeJsonError(resp, 400, "null", -32600, "Invalid host");
                return;
            }
            if (!validateOriginHeader(req)) {
                writeJsonError(resp, 403, "null", -32000, "Forbidden origin");
                return;
            }
            if (profile == Profile.MODERN_20260728 && !"POST".equalsIgnoreCase(req.getMethod())) {
                writeJsonError(resp, 405, "null", -32600, "Method not allowed");
                return;
            }

            Identity identity;
            try {
                identity = authenticator.apply(req);
            } catch (Throwable t) {
                identity = null;
            }
            Instant now = clock.instant();
            if (identity == null || !identity.expiresAt().isAfter(now)) {
                resp.setHeader("WWW-Authenticate", "Bearer realm=\"korda-mcp\"");
                writeJsonError(resp, 401, "null", -32000, "Unauthorized");
                return;
            }

            // Legacy stateful session binding and cap enforcement.
            String incomingSessionId = null;
            if (profile == Profile.LEGACY_20251125) {
                incomingSessionId = singleHeaderOrNull(req, "Mcp-Session-Id");
                if (incomingSessionId != null) {
                    LegacySessionBinding binding = legacySessions.get(incomingSessionId);
                    if (binding == null || binding.isExpired(now)) {
                        legacySessions.remove(incomingSessionId);
                        writeJsonError(resp, 404, "null", -32000, "Session not found");
                        return;
                    }
                    if (!binding.matches(identity)) {
                        writeJsonError(resp, 403, "null", -32000, "Forbidden session");
                        return;
                    }
                    binding.touch(now);
                }
            }

            // For non-POST (e.g. legacy DELETE session termination), forward after auth & session verification.
            if (!"POST".equalsIgnoreCase(req.getMethod())) {
                if (profile == Profile.LEGACY_20251125 && "DELETE".equalsIgnoreCase(req.getMethod())
                        && incomingSessionId != null) {
                    legacySessions.remove(incomingSessionId);
                }
                req.setAttribute(REQUEST_IDENTITY_ATTR, identity);
                delegate.service(req, resp);
                return;
            }

            // Enforce 1 MiB body limit BEFORE SDK buffering.
            byte[] body = readBoundedBody(req, ServerChecks.MAX_FRAME_BYTES);
            if (body == null) {
                writeJsonError(resp, 413, "null", -32000, "Payload too large");
                return;
            }

            // Strict UTF-8 and JSON-RPC envelope preflight.
            ServerPreflightMapper.PreflightEnvelope env;
            try {
                env = ServerPreflightMapper.preflightRequest(body, "local");
            } catch (ServerPreflightMapper.PreflightException pe) {
                writeJsonError(
                        resp,
                        400,
                        pe.rawIdJson() != null ? pe.rawIdJson() : "null",
                        pe.jsonRpcCode(),
                        pe.safeMessage());
                return;
            }

            if (profile == Profile.MODERN_20260728) {
                if (!validateModernMirroredHeaders(req, env)) {
                    writeJsonError(
                            resp,
                            400,
                            env.rawIdJson() != null ? env.rawIdJson() : "null",
                            -32020,
                            "Header mismatch");
                    return;
                }
            } else {
                if ("initialize".equals(env.method())) {
                    if (!LegacyServerAdapter.PROTOCOL_VERSION.equals(env.protocolVersion())) {
                        writeJsonError(
                                resp,
                                400,
                                env.rawIdJson() != null ? env.rawIdJson() : "null",
                                -32602,
                                "Unsupported protocol version");
                        return;
                    }
                    evictExpiredLegacySessions(now);
                    if (legacySessions.size() >= MAX_LEGACY_SESSIONS) {
                        writeJsonError(
                                resp,
                                503,
                                env.rawIdJson() != null ? env.rawIdJson() : "null",
                                -32000,
                                "Session limit reached");
                        return;
                    }
                }
            }

            if ("tools/call".equals(env.method())) {
                mapper.recordRawArgumentsSpan(env.typedIdKey(), env.primitiveName(), env.rawArgumentsSpan());
            }

            req.setAttribute(REQUEST_IDENTITY_ATTR, identity);
            ReplayableRequestWrapper replayReq = new ReplayableRequestWrapper(req, body);
            HttpServletResponse targetResp = resp;
            if (profile == Profile.LEGACY_20251125 && "initialize".equals(env.method())) {
                Identity boundId = identity;
                targetResp = new SessionCapturingResponseWrapper(resp, sessionId -> {
                    if (sessionId != null && !sessionId.isEmpty()) {
                        legacySessions.put(sessionId, new LegacySessionBinding(boundId, clock.instant()));
                    }
                });
            }
            delegate.service(replayReq, targetResp);
        }

        /** Destroys the wrapped SDK Servlet cleanly. */
        @Override
        public void destroy() {
            stopAccepting();
            delegate.destroy();
            super.destroy();
        }

        /** Validates that exactly one syntactically valid Host header is present. */
        private boolean validateHostHeader(HttpServletRequest req) {
            Enumeration<String> hosts = req.getHeaders("Host");
            if (hosts == null || !hosts.hasMoreElements()) {
                return false;
            }
            String host = hosts.nextElement();
            if (hosts.hasMoreElements() || host == null || host.isBlank()) {
                return false;
            }
            for (int i = 0; i < host.length(); i++) {
                char c = host.charAt(i);
                if (c <= 0x20 || c >= 0x7F || c == '/' || c == '\\' || c == '@') {
                    return false;
                }
            }
            return true;
        }

        /** Rejects any present Origin header unless it matches the request's own HTTPS origin. */
        private boolean validateOriginHeader(HttpServletRequest req) {
            Enumeration<String> origins = req.getHeaders("Origin");
            if (origins == null || !origins.hasMoreElements()) {
                return true;
            }
            String origin = origins.nextElement();
            if (origins.hasMoreElements() || origin == null || origin.isBlank()) {
                return false;
            }
            String host = req.getHeader("Host");
            String expectedHttps = "https://" + host;
            return expectedHttps.equalsIgnoreCase(origin);
        }

        /**
         * Validates modern mirrored headers ({@code Mcp-Method}, {@code MCP-Protocol-Version}, and
         * {@code Mcp-Name}) rejecting duplicate/case-variant headers or mismatches with HTTP 400 / -32020.
         */
        private boolean validateModernMirroredHeaders(
                HttpServletRequest req, ServerPreflightMapper.PreflightEnvelope env) {
            HeaderCheck methodHdr = inspectSingleHeader(req, "Mcp-Method");
            if (methodHdr.duplicate) {
                return false;
            }
            if (methodHdr.value != null && !methodHdr.value.equals(env.method())) {
                return false;
            }
            HeaderCheck versionHdr = inspectSingleHeader(req, "MCP-Protocol-Version");
            if (versionHdr.duplicate) {
                return false;
            }
            if (versionHdr.value != null && !ModernServerAdapter.PROTOCOL_VERSION.equals(versionHdr.value)) {
                return false;
            }
            HeaderCheck nameHdr = inspectSingleHeader(req, "Mcp-Name");
            if (nameHdr.duplicate) {
                return false;
            }
            if (nameHdr.value != null) {
                if (env.primitiveName() == null || !nameHdr.value.equals(env.primitiveName())) {
                    return false;
                }
            }
            return true;
        }

        /** Inspects all header names case-insensitively to catch duplicate or case-variant headers. */
        private HeaderCheck inspectSingleHeader(HttpServletRequest req, String targetName) {
            String found = null;
            Enumeration<String> names = req.getHeaderNames();
            if (names != null) {
                while (names.hasMoreElements()) {
                    String name = names.nextElement();
                    if (name != null && name.equalsIgnoreCase(targetName)) {
                        Enumeration<String> vals = req.getHeaders(name);
                        while (vals != null && vals.hasMoreElements()) {
                            String v = vals.nextElement();
                            if (found != null) {
                                return new HeaderCheck(null, true);
                            }
                            found = v;
                        }
                    }
                }
            }
            return new HeaderCheck(found, false);
        }

        /** Returns the single header value or null if absent. */
        private String singleHeaderOrNull(HttpServletRequest req, String name) {
            HeaderCheck check = inspectSingleHeader(req, name);
            return check.duplicate ? null : check.value;
        }

        /** Evicts expired legacy sessions before admitting a new session. */
        private void evictExpiredLegacySessions(Instant now) {
            legacySessions.entrySet().removeIf(e -> e.getValue().isExpired(now));
        }

        /** Reads the request body up to {@code maxBytes}, returning null on overflow. */
        private static byte[] readBoundedBody(HttpServletRequest req, int maxBytes) throws IOException {
            long contentLength = req.getContentLengthLong();
            if (contentLength > maxBytes) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
            byte[] buf = new byte[8192];
            InputStream in = req.getInputStream();
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (out.size() + n > maxBytes) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }

        /** Writes one sanitized JSON-RPC error HTTP response without reflecting request content or tokens. */
        private static void writeJsonError(
                HttpServletResponse resp, int httpStatus, String rawIdJson, int jsonRpcCode, String safeMsg)
                throws IOException {
            resp.setStatus(httpStatus);
            resp.setContentType("application/json");
            resp.setCharacterEncoding("UTF-8");
            StringBuilder sb = new StringBuilder(128);
            sb.append("{\"jsonrpc\":\"2.0\",\"id\":");
            sb.append(rawIdJson != null ? rawIdJson : "null");
            sb.append(",\"error\":{\"code\":");
            sb.append(jsonRpcCode);
            sb.append(",\"message\":");
            ServerChecks.appendJsonString(sb, safeMsg);
            sb.append("}}");
            byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
            resp.setContentLength(bytes.length);
            resp.getOutputStream().write(bytes);
            resp.getOutputStream().flush();
        }

        /** Result of single-header inspection. */
        private record HeaderCheck(String value, boolean duplicate) {}
    }

    /** Async-capable request wrapper exposing the bounded preflighted body for replay by SDK Servlets. */
    private static final class ReplayableRequestWrapper extends HttpServletRequestWrapper {
        private final byte[] body;

        /** Wraps {@code request} with pre-read {@code body} bytes. */
        private ReplayableRequestWrapper(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        /** Returns exact pre-read body length. */
        @Override
        public int getContentLength() {
            return body.length;
        }

        /** Returns exact pre-read body length as long. */
        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        /** Returns a replayable {@link ServletInputStream} over {@code body}. */
        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream bais = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                /** Returns whether all buffered bytes have been read. */
                @Override
                public boolean isFinished() {
                    return bais.available() == 0;
                }

                /** Returns true since bytes are buffered in memory. */
                @Override
                public boolean isReady() {
                    return true;
                }

                /** Invokes listener immediately if provided. */
                @Override
                public void setReadListener(ReadListener readListener) {
                    try {
                        readListener.onDataAvailable();
                        readListener.onAllDataRead();
                    } catch (IOException ignored) {
                        // Ignore listener error.
                    }
                }

                /** Reads the next buffered byte. */
                @Override
                public int read() {
                    return bais.read();
                }

                /** Reads buffered bytes into {@code b}. */
                @Override
                public int read(byte[] b, int off, int len) {
                    return bais.read(b, off, len);
                }
            };
        }

        /** Returns a UTF-8 {@link BufferedReader} over {@code body}. */
        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        /** Returns header values without exposing sensitive overrides. */
        @Override
        public Enumeration<String> getHeaders(String name) {
            if ("Content-Length".equalsIgnoreCase(name)) {
                return Collections.enumeration(List.of(Integer.toString(body.length)));
            }
            return super.getHeaders(name);
        }
    }

    /** Response wrapper capturing the issued {@code Mcp-Session-Id} header during legacy initialization. */
    private static final class SessionCapturingResponseWrapper extends HttpServletResponseWrapper {
        private final java.util.function.Consumer<String> onSessionId;

        /** Wraps {@code response} notifying {@code onSessionId} when {@code Mcp-Session-Id} is set. */
        private SessionCapturingResponseWrapper(
                HttpServletResponse response, java.util.function.Consumer<String> onSessionId) {
            super(response);
            this.onSessionId = onSessionId;
        }

        /** Captures {@code Mcp-Session-Id} on {@code setHeader}. */
        @Override
        public void setHeader(String name, String value) {
            if ("Mcp-Session-Id".equalsIgnoreCase(name)) {
                onSessionId.accept(value);
            }
            super.setHeader(name, value);
        }

        /** Captures {@code Mcp-Session-Id} on {@code addHeader}. */
        @Override
        public void addHeader(String name, String value) {
            if ("Mcp-Session-Id".equalsIgnoreCase(name)) {
                onSessionId.accept(value);
            }
            super.addHeader(name, value);
        }
    }
}
