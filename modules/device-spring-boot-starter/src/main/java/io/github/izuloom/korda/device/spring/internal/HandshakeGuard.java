package io.github.izuloom.korda.device.spring.internal;

import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.spring.DeviceGateway;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * Upgrade boundary {@link HandshakeInterceptor} and one-use pending authentication ticket store
 * for DEV-C01 servlet WebSocket connections (DEV-D14).
 *
 * <p>Enforces exact raw {@code Origin} allowlist matching (rejecting even same-origin requests
 * when unlisted), permits absent {@code Origin} only when {@code allowNative=true} and native
 * credentials are presented, rejects query credentials, requires anti-CSRF proof for cookie-based
 * upgrades, assigns a fresh 128-bit lowercase hex {@code connectionId}, authenticates within the
 * 5-second handshake limit via {@link DeviceGateway#accept(Evidence)}, and exchanges each pending
 * ticket atomically at most once before returning {@code true}.
 */
public final class HandshakeGuard implements HandshakeInterceptor {

    /** Pending ticket and handshake authentication timeout in milliseconds (5 seconds). */
    public static final long TICKET_TTL_MS = 5_000L;

    /** Session attribute storing the server-assigned unique 128-bit connection ID. */
    public static final String ATTR_CONNECTION_ID = "korda.device.connectionId";

    /** Session attribute storing the one-use verified {@link PendingTicket}. */
    public static final String ATTR_TICKET = "korda.device.ticket";

    /** Request header carrying host-generated anti-CSRF proof for cookie-authenticated browsers. */
    public static final String HEADER_CSRF = "X-Korda-Csrf";

    /**
     * One-use authenticated upgrade ticket bound to a single connection ID and {@link Principal}.
     *
     * @param connectionId server-assigned 128-bit lowercase hex connection ID
     * @param principal authenticated principal
     * @param expiresMs UTC epoch ms after which this pending ticket is invalid
     */
    public record PendingTicket(String connectionId, Principal principal, long expiresMs) {}

    private final GatewayBindings bindings;
    private final DeviceGateway gateway;
    private final ConcurrentHashMap<String, PendingTicket> pendingTickets = new ConcurrentHashMap<>();

    /**
     * Creates a handshake guard bound to validated gateway configuration and {@link DeviceGateway}.
     *
     * @param bindings validated gateway bindings
     * @param gateway target gateway authenticating upgrade evidence
     */
    public HandshakeGuard(GatewayBindings bindings, DeviceGateway gateway) {
        this.bindings = Objects.requireNonNull(bindings, "bindings");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
    }

    /**
     * Evaluates raw Origin, query/credential hygiene, cookie anti-CSRF proof, and host
     * authentication before allowing RFC 6455 HTTP 101 Upgrade.
     *
     * @param request incoming HTTP Upgrade request
     * @param response HTTP Upgrade response
     * @param wsHandler target WebSocket handler
     * @param attributes mutable session attribute map
     * @return {@code true} only when origin, credentials and authentication succeed
     */
    @Override
    public boolean beforeHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Map<String, Object> attributes) {
        purgeExpiredTickets();
        if (request.getURI().getRawQuery() != null && !request.getURI().getRawQuery().isEmpty()) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }
        HttpHeaders headers = request.getHeaders();
        String origin = singleHeader(headers, HttpHeaders.ORIGIN);
        boolean isBrowserOrigin = origin != null && !origin.isEmpty();
        if (isBrowserOrigin) {
            if (!bindings.allowedOrigins().contains(origin)) {
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            }
        } else {
            if (!bindings.allowNative()) {
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            }
        }

        // Reject caller-supplied ticket headers or ambiguous multi-Authorization headers.
        List<String> authHeaders = headers.get(HttpHeaders.AUTHORIZATION);
        List<String> cookies = headers.get(HttpHeaders.COOKIE);
        boolean hasAuth = authHeaders != null && !authHeaders.isEmpty();
        boolean hasCookie = cookies != null && !cookies.isEmpty();
        if (hasAuth && authHeaders.size() > 1) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }
        if (hasAuth && hasCookie) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }
        byte[] credentialBytes;
        if (hasAuth) {
            String auth = authHeaders.get(0);
            if (auth == null || auth.isBlank() || !auth.startsWith("Bearer ") || auth.length() <= "Bearer ".length()) {
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }
            credentialBytes = auth.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8);
        } else if (hasCookie && isBrowserOrigin) {
            String csrf = singleHeader(headers, HEADER_CSRF);
            if (csrf == null || csrf.isBlank()) {
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            }
            credentialBytes = (String.join(";", cookies) + "|csrf:" + csrf).getBytes(StandardCharsets.UTF_8);
        } else {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        String connectionId = GatewayBindings.randomHex128();
        Evidence proof;
        try {
            proof = new Evidence(connectionId, credentialBytes);
        } catch (IllegalArgumentException ex) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        Principal principal;
        try {
            principal = gateway.accept(proof).toCompletableFuture().get(TICKET_TTL_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            proof.close();
            response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
            return false;
        } catch (Exception ex) {
            proof.close();
            Throwable cause = unwrap(ex);
            if (cause instanceof DeviceException de) {
                String code = de.problem().code();
                if ("OFFLINE".equals(code) || "BUSY".equals(code) || "UNAVAILABLE".equals(code)) {
                    response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                } else if ("ACCESS_DENIED".equals(code)) {
                    response.setStatusCode(HttpStatus.FORBIDDEN);
                } else {
                    response.setStatusCode(HttpStatus.UNAUTHORIZED);
                }
            } else {
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
            }
            return false;
        }
        long now = bindings.clock().millis();
        if (principal == null || principal.validUntilMs() <= now) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        PendingTicket ticket = new PendingTicket(connectionId, principal, now + TICKET_TTL_MS);
        if (pendingTickets.putIfAbsent(connectionId, ticket) != null) {
            response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
            return false;
        }
        attributes.put(ATTR_CONNECTION_ID, connectionId);
        attributes.put(ATTR_TICKET, ticket);
        return true;
    }

    /**
     * Cleans up any unused pending ticket if the HTTP Upgrade fails after {@link #beforeHandshake}.
     *
     * @param request incoming HTTP request
     * @param response HTTP response
     * @param wsHandler WebSocket handler
     * @param exception handshake exception, if any
     */
    @Override
    public void afterHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Exception exception) {
        if (exception != null) {
            purgeExpiredTickets();
        }
    }

    /**
     * Atomically consumes the one-use pending ticket for {@code connectionId}, returning
     * {@code null} if already consumed, absent, or expired.
     *
     * @param connectionId connection ID assigned during upgrade
     * @return consumed valid {@link PendingTicket}, or {@code null}
     */
    public PendingTicket consumeTicket(String connectionId) {
        if (connectionId == null) {
            return null;
        }
        PendingTicket ticket = pendingTickets.remove(connectionId);
        if (ticket == null) {
            return null;
        }
        if (ticket.expiresMs() <= bindings.clock().millis()
                || ticket.principal().validUntilMs() <= bindings.clock().millis()) {
            return null;
        }
        return ticket;
    }

    /**
     * Discards a pending ticket without registering a session (for example if the socket closes
     * before sending {@code Register}).
     *
     * @param connectionId connection ID to discard
     */
    public void discardTicket(String connectionId) {
        if (connectionId != null) {
            pendingTickets.remove(connectionId);
        }
    }

    /**
     * Returns the current number of unconsumed pending upgrade tickets (for diagnostics and tests).
     *
     * @return active pending ticket count
     */
    public int pendingTicketCount() {
        purgeExpiredTickets();
        return pendingTickets.size();
    }

    /** Removes expired pending tickets so abandoned upgrades never leak memory. */
    private void purgeExpiredTickets() {
        long now = bindings.clock().millis();
        pendingTickets.entrySet().removeIf(e -> e.getValue().expiresMs() <= now);
    }

    /** Returns the single header value or {@code null} if absent/ambiguous. */
    private static String singleHeader(HttpHeaders headers, String name) {
        List<String> values = headers.get(name);
        if (values == null || values.size() != 1) {
            return null;
        }
        return values.get(0);
    }

    /** Unwraps nested CompletionException / ExecutionException wrappers. */
    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while ((cur instanceof CompletionException || cur instanceof java.util.concurrent.ExecutionException)
                && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }
}
