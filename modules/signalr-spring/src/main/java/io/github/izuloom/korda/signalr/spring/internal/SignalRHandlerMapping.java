package io.github.izuloom.korda.signalr.spring.internal;

import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import io.github.izuloom.korda.signalr.spring.SignalRIdentityResolver;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.springframework.core.Ordered;
import org.springframework.web.HttpRequestHandler;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Exact-match Spring MVC {@link HandlerMapping} at order {@code -1} dispatching {@code P}, {@code P/negotiate},
 * and enabled {@code P/refresh} through one {@link HttpRequestHandler} per registered {@link HubEndpoint} while
 * rejecting hostile paths targeting registered endpoint prefixes with HTTP 400.
 */
public final class SignalRHandlerMapping implements HandlerMapping, Ordered {

    /** Precedence order reserving exact SignalR routes ahead of ordinary MVC, static, and wildcard handlers. */
    public static final int ORDER = -1;

    private final Map<String, RouteEntry> exactRoutes;
    private final Set<String> endpointPaths;
    private final Set<String> reservedPaths;
    private final HttpRequestHandler hostilePathHandler;

    /**
     * Constructs an exact-match handler mapping for the sorted hub endpoints with one {@link HttpRequestHandler}
     * per endpoint.
     *
     * @param sortedEndpoints immutable sorted list of registered hub endpoints
     * @param server active {@link SignalRServer} instance
     * @param security browser origin, credential, and query-token policy
     * @param identityResolver synchronous host identity resolver
     * @param ioExecutor bounded blocking I/O executor
     * @param scheduler bounded scheduler
     * @param admissionsOpen supplier reporting whether runtime admissions are currently open
     * @param registerAbortable callback tracking active exchanges for shutdown
     * @param unregisterAbortable callback untracking completed exchanges
     */
    public SignalRHandlerMapping(
            List<HubEndpoint> sortedEndpoints,
            SignalRServer server,
            SignalRSecurity security,
            SignalRIdentityResolver identityResolver,
            ExecutorService ioExecutor,
            ScheduledExecutorService scheduler,
            BooleanSupplier admissionsOpen,
            Consumer<Runnable> registerAbortable,
            Consumer<Runnable> unregisterAbortable) {
        Objects.requireNonNull(sortedEndpoints, "sortedEndpoints");
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(security, "security");
        Objects.requireNonNull(identityResolver, "identityResolver");
        Objects.requireNonNull(ioExecutor, "ioExecutor");
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(admissionsOpen, "admissionsOpen");

        Map<String, RouteEntry> routes = new LinkedHashMap<>(sortedEndpoints.size() * 3);
        Set<String> hubs = new LinkedHashSet<>(sortedEndpoints.size());
        for (HubEndpoint endpoint : sortedEndpoints) {
            String path = endpoint.path();
            hubs.add(path);
            SignalREndpointHandler endpointHandler = new SignalREndpointHandler(
                    endpoint,
                    server,
                    security,
                    identityResolver,
                    ioExecutor,
                    scheduler,
                    admissionsOpen,
                    registerAbortable,
                    unregisterAbortable);
            routes.put(path, new RouteEntry(endpointHandler, RequestValidator.RouteKind.HUB, path));
            routes.put(
                    path + "/negotiate",
                    new RouteEntry(endpointHandler, RequestValidator.RouteKind.NEGOTIATE, path + "/negotiate"));
            if (endpoint.authenticationRefresh()) {
                routes.put(
                        path + "/refresh",
                        new RouteEntry(endpointHandler, RequestValidator.RouteKind.REFRESH, path + "/refresh"));
            }
        }
        this.exactRoutes = Collections.unmodifiableMap(routes);
        this.endpointPaths = Collections.unmodifiableSet(hubs);
        this.reservedPaths = Collections.unmodifiableSet(new LinkedHashSet<>(routes.keySet()));
        this.hostilePathHandler = (request, response) ->
                ServletExchange.writeSynchronousError(response, 400, null, null);
    }

    /**
     * Returns {@code -1} so exact SignalR routes execute before MVC controllers, static resources, and wildcards.
     *
     * @return {@code -1}
     */
    @Override
    public int getOrder() {
        return ORDER;
    }

    /**
     * Returns the immutable set of exact mapped paths ({@code P}, {@code P/negotiate}, and enabled
     * {@code P/refresh}) owned by this mapping.
     *
     * @return immutable reserved path set
     */
    public Set<String> reservedPaths() {
        return reservedPaths;
    }

    /**
     * Resolves an exact SignalR route from the raw request URI after stripping the exact context path, returning
     * a {@link HandlerExecutionChain} with the endpoint's single {@link HttpRequestHandler}, a 400 handler for
     * hostile paths targeting a registered endpoint prefix, or {@code null} for unrelated or unmapped paths.
     *
     * @param request incoming Servlet request
     * @return handler execution chain for SignalR routes or hostile path rejection, or {@code null}
     */
    @Override
    public HandlerExecutionChain getHandler(HttpServletRequest request) {
        String rawAppPath = RequestValidator.extractRawAppPath(request);
        if (rawAppPath == null) {
            return null;
        }
        RouteEntry entry = exactRoutes.get(rawAppPath);
        if (entry != null) {
            return new HandlerExecutionChain(entry.handler);
        }
        if (RequestValidator.isHostilePathTargetingEndpoints(rawAppPath, endpointPaths)) {
            return new HandlerExecutionChain(hostilePathHandler);
        }
        return null;
    }

    /**
     * Immutable route table entry associating one exact path with its endpoint handler and route kind.
     *
     * @param handler per-endpoint {@link HttpRequestHandler}
     * @param kind matched route kind
     * @param canonicalPath exact canonical route path
     */
    private record RouteEntry(SignalREndpointHandler handler, RequestValidator.RouteKind kind, String canonicalPath) {
    }

    /**
     * Single {@link HttpRequestHandler} instance per registered {@link HubEndpoint} handling {@code P},
     * {@code P/negotiate}, and enabled {@code P/refresh}.
     */
    private static final class SignalREndpointHandler implements HttpRequestHandler {

        private final HubEndpoint endpoint;
        private final String hubPath;
        private final String negotiatePath;
        private final String refreshPath;
        private final SignalRServer server;
        private final SignalRSecurity security;
        private final SignalRIdentityResolver identityResolver;
        private final ExecutorService ioExecutor;
        private final ScheduledExecutorService scheduler;
        private final BooleanSupplier admissionsOpen;
        private final Consumer<Runnable> registerAbortable;
        private final Consumer<Runnable> unregisterAbortable;

        /**
         * Creates one request handler bound to a single registered {@link HubEndpoint}.
         *
         * @param endpoint hub endpoint
         * @param server active SignalR server
         * @param security browser security policy
         * @param identityResolver host identity resolver
         * @param ioExecutor bounded I/O executor
         * @param scheduler bounded scheduler
         * @param admissionsOpen runtime admission state supplier
         * @param registerAbortable shutdown tracker registration callback
         * @param unregisterAbortable shutdown tracker removal callback
         */
        private SignalREndpointHandler(
                HubEndpoint endpoint,
                SignalRServer server,
                SignalRSecurity security,
                SignalRIdentityResolver identityResolver,
                ExecutorService ioExecutor,
                ScheduledExecutorService scheduler,
                BooleanSupplier admissionsOpen,
                Consumer<Runnable> registerAbortable,
                Consumer<Runnable> unregisterAbortable) {
            this.endpoint = endpoint;
            this.hubPath = endpoint.path();
            this.negotiatePath = hubPath + "/negotiate";
            this.refreshPath = hubPath + "/refresh";
            this.server = server;
            this.security = security;
            this.identityResolver = identityResolver;
            this.ioExecutor = ioExecutor;
            this.scheduler = scheduler;
            this.admissionsOpen = admissionsOpen;
            this.registerAbortable = registerAbortable;
            this.unregisterAbortable = unregisterAbortable;
        }

        /**
         * Executes pre-engine origin/CORS/syntactic/WS/query-token validation, resolves caller identity once on the
         * request thread, strips secrets into a sanitized {@link TransportRequest}, and dispatches to
         * {@link SignalRServer#handle(io.github.izuloom.korda.signalr.spi.Exchange)}.
         *
         * @param request incoming Servlet request
         * @param response outgoing Servlet response
         * @throws IOException if synchronous response writing fails unexpectedly
         */
        @Override
        public void handleRequest(HttpServletRequest request, HttpServletResponse response) throws IOException {
            if (!admissionsOpen.getAsBoolean()) {
                ServletExchange.writeSynchronousError(response, 503, null, null);
                return;
            }

            String rawAppPath = RequestValidator.extractRawAppPath(request);
            RequestValidator.RouteKind routeKind;
            if (hubPath.equals(rawAppPath)) {
                routeKind = RequestValidator.RouteKind.HUB;
            } else if (negotiatePath.equals(rawAppPath)) {
                routeKind = RequestValidator.RouteKind.NEGOTIATE;
            } else if (endpoint.authenticationRefresh() && refreshPath.equals(rawAppPath)) {
                routeKind = RequestValidator.RouteKind.REFRESH;
            } else {
                ServletExchange.writeSynchronousError(response, 404, null, null);
                return;
            }

            // 1. Origin validation (including default empty allowlist -> 403 for any Origin, including WS).
            List<String> origins = RequestValidator.headerValues(request, "Origin");
            String approvedOrigin = null;
            if (origins.size() > 1) {
                ServletExchange.writeSynchronousError(response, 403, null, null);
                return;
            }
            if (origins.size() == 1) {
                String normalized = OriginValidator.tryNormalizeOrigin(origins.getFirst());
                if (normalized == null || !security.allowedOrigins().contains(normalized)) {
                    ServletExchange.writeSynchronousError(response, 403, null, null);
                    return;
                }
                approvedOrigin = normalized;
            }

            // 2. CORS preflight (OPTIONS) handled strictly before connection lookup or identity resolution.
            String method = request.getMethod();
            if ("OPTIONS".equals(method)) {
                boolean hasAcrMethod = !RequestValidator.headerValues(request, "Access-Control-Request-Method").isEmpty();
                boolean hasAcrHeaders = !RequestValidator.headerValues(request, "Access-Control-Request-Headers").isEmpty();
                if (approvedOrigin != null && (hasAcrMethod || hasAcrHeaders)) {
                    RequestValidator.PreflightDecision decision = RequestValidator.validatePreflight(request, routeKind);
                    if (!decision.valid()) {
                        ServletExchange.writeSynchronousError(response, 403, null, null);
                        return;
                    }
                    writePreflight204(response, approvedOrigin, decision);
                    return;
                }
                if (approvedOrigin == null && (hasAcrMethod || hasAcrHeaders)) {
                    ServletExchange.writeSynchronousError(response, 403, null, null);
                    return;
                }
                ServletExchange.writeSynchronousError(response, 405, approvedOrigin, security);
                return;
            }

            // 3. Pre-engine syntactic checks: multiple Authorization headers, malformed query or duplicate reserved keys.
            List<String> authHeaders = RequestValidator.headerValues(request, "Authorization");
            if (authHeaders.size() > 1 || !RequestValidator.areSafeHeaderValues(authHeaders)) {
                ServletExchange.writeSynchronousError(response, 400, approvedOrigin, security);
                return;
            }

            RequestValidator.ParsedQuery parsedQuery = RequestValidator.parseRawQuery(request.getQueryString());
            if (parsedQuery == null) {
                ServletExchange.writeSynchronousError(response, 400, approvedOrigin, security);
                return;
            }

            // 4. Sanitized allowlisted Accept & Content-Type headers.
            List<String> acceptHeaders = RequestValidator.headerValues(request, "Accept");
            List<String> contentTypeHeaders = RequestValidator.headerValues(request, "Content-Type");
            if (!RequestValidator.areSafeHeaderValues(acceptHeaders)
                    || !RequestValidator.areSafeHeaderValues(contentTypeHeaders)) {
                ServletExchange.writeSynchronousError(response, 400, approvedOrigin, security);
                return;
            }
            boolean acceptsSse = RequestValidator.acceptsEventStream(acceptHeaders);

            // 5. WebSocket upgrade detection and strict HTTP/1.1 validation.
            RequestValidator.WebSocketCheck wsCheck =
                    RequestValidator.inspectWebSocketUpgrade(request, routeKind, acceptsSse);
            if (wsCheck.isWebSocketAttempt() && !wsCheck.valid()) {
                ServletExchange.writeSynchronousError(response, 400, approvedOrigin, security);
                return;
            }
            boolean webSocketUpgrade = wsCheck.valid();

            // 6. Official client compatibility on enabled POST P/refresh for X-SignalR-Connection-Token.
            Optional<String> effectiveId = parsedQuery.id();
            if (routeKind == RequestValidator.RouteKind.REFRESH && "POST".equals(method)) {
                List<String> headerTokens = RequestValidator.headerValues(request, "X-SignalR-Connection-Token");
                if (headerTokens.size() > 1 || !RequestValidator.areSafeHeaderValues(headerTokens)) {
                    ServletExchange.writeSynchronousError(response, 400, approvedOrigin, security);
                    return;
                }
                if (headerTokens.size() == 1) {
                    String headerToken = headerTokens.getFirst().trim();
                    if (effectiveId.isPresent()) {
                        if (!effectiveId.get().equals(headerToken)) {
                            ServletExchange.writeSynchronousError(response, 400, approvedOrigin, security);
                            return;
                        }
                    } else if (!headerToken.isEmpty()) {
                        effectiveId = Optional.of(headerToken);
                    }
                }
            }

            // 7. Query access_token strict policy check.
            Optional<String> queryAccessToken = parsedQuery.accessToken();
            if (queryAccessToken.isPresent()) {
                boolean allowed = RequestValidator.isQueryAccessTokenPermitted(
                        request,
                        security.allowQueryAccessToken(),
                        routeKind,
                        webSocketUpgrade,
                        acceptsSse,
                        queryAccessToken.get());
                if (!allowed) {
                    ServletExchange.writeSynchronousError(response, 400, approvedOrigin, security);
                    return;
                }
            }

            // 8. Synchronous single resolver call on the original request thread.
            Optional<HubIdentity> resolved;
            try {
                resolved = identityResolver.resolve(request, queryAccessToken);
            } catch (Throwable failure) {
                if (failure instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                ServletExchange.writeSynchronousError(response, 500, approvedOrigin, security);
                return;
            }
            if (resolved == null) {
                ServletExchange.writeSynchronousError(response, 500, approvedOrigin, security);
                return;
            }
            if (resolved.isEmpty()) {
                ServletExchange.writeSynchronousError(response, 401, approvedOrigin, security);
                return;
            }

            // 9. Build sanitized TransportRequest stripping all secrets and unrelated inputs.
            Map<String, List<String>> queryMap = new LinkedHashMap<>(3);
            if (effectiveId.isPresent()) {
                queryMap.put("id", List.of(effectiveId.get()));
            }
            if (parsedQuery.negotiateVersion().isPresent()) {
                queryMap.put("negotiateversion", List.of(parsedQuery.negotiateVersion().get()));
            }
            if (parsedQuery.useStatefulReconnect().isPresent()) {
                queryMap.put("usestatefulreconnect", List.of(parsedQuery.useStatefulReconnect().get()));
            }

            Map<String, List<String>> headerMap = new LinkedHashMap<>(2);
            if (!acceptHeaders.isEmpty()) {
                headerMap.put("accept", acceptHeaders);
            }
            if (!contentTypeHeaders.isEmpty()) {
                headerMap.put("content-type", contentTypeHeaders);
            }

            boolean webSocketAvailable = JakartaUpgradeBridge.isAvailable(request.getServletContext());
            TransportRequest transportRequest;
            try {
                transportRequest = new TransportRequest(
                        method,
                        request.getProtocol(),
                        rawAppPath,
                        queryMap,
                        headerMap,
                        webSocketAvailable,
                        webSocketUpgrade,
                        resolved.get());
            } catch (IllegalArgumentException invalid) {
                ServletExchange.writeSynchronousError(response, 400, approvedOrigin, security);
                return;
            }

            if (!webSocketUpgrade && !request.isAsyncSupported()) {
                ServletExchange.writeSynchronousError(response, 500, approvedOrigin, security);
                return;
            }

            // 10. Create ServletExchange and dispatch to SignalRServer.handle(exchange).
            ServletExchange exchange;
            try {
                exchange = new ServletExchange(
                        request,
                        response,
                        transportRequest,
                        approvedOrigin,
                        security,
                        ioExecutor,
                        scheduler,
                        registerAbortable,
                        unregisterAbortable);
            } catch (Throwable failure) {
                if (failure instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                if (!response.isCommitted()) {
                    ServletExchange.writeSynchronousError(response, 500, approvedOrigin, security);
                }
                return;
            }

            if (webSocketUpgrade) {
                CompletionStage<Void> stage = null;
                Throwable syncErr = null;
                try {
                    stage = server.handle(exchange);
                } catch (Throwable failure) {
                    if (failure instanceof VirtualMachineError vmError) {
                        throw vmError;
                    }
                    syncErr = failure;
                }
                exchange.finishWebSocketDispatchOnRequestThread(stage, syncErr);
                return;
            }

            CompletionStage<Void> stage;
            try {
                stage = server.handle(exchange);
            } catch (Throwable failure) {
                if (failure instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
                exchange.onHandleComplete(failure);
                return;
            }
            stage.whenComplete((ignored, err) -> exchange.onHandleComplete(err));
        }

        /**
         * Emits a valid HTTP 204 CORS preflight response with exact origin, method, requested headers, optional
         * credentials, and all three {@code Vary} dimensions without setting {@code Content-Length}.
         *
         * @param response outgoing Servlet response
         * @param approvedOrigin canonical allowed browser origin
         * @param decision validated preflight method and headers
         */
        private void writePreflight204(
                HttpServletResponse response, String approvedOrigin, RequestValidator.PreflightDecision decision) {
            response.setStatus(204);
            response.setHeader("Access-Control-Allow-Origin", approvedOrigin);
            response.setHeader("Access-Control-Allow-Methods", decision.allowedMethod());
            if (!decision.allowedHeaders().isEmpty()) {
                response.setHeader("Access-Control-Allow-Headers", decision.allowedHeaders());
            }
            if (security.allowCredentials()) {
                response.setHeader("Access-Control-Allow-Credentials", "true");
            }
            response.setHeader(
                    "Vary", "Origin, Access-Control-Request-Method, Access-Control-Request-Headers");
            response.setHeader("Cache-Control", "no-store");
        }
    }
}
