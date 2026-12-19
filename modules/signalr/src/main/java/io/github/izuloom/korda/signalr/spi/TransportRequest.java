package io.github.izuloom.korda.signalr.spi;

import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable host-validated HTTP request snapshot passed into {@link io.github.izuloom.korda.signalr.SignalRServer#handle(Exchange)}.
 *
 * @param method non-empty RFC 9110 HTTP method token
 * @param httpVersion non-empty servlet protocol string without whitespace or control characters
 * @param path canonical hub or reserved route consisting of slash-separated ASCII segments
 * @param query immutable map of allowed lowercase query parameter names ({@code id}, {@code negotiateversion}, {@code usestatefulreconnect}) to a single value per key
 * @param headers immutable map of allowed lowercase header names ({@code accept}, {@code content-type}) to ordered values
 * @param webSocketAvailable whether the host container supports WebSocket upgrades on this request
 * @param webSocketUpgrade whether this request is a validated HTTP/1.1 WebSocket upgrade attempt
 * @param identity host-verified caller identity
 */
public record TransportRequest(
        String method,
        String httpVersion,
        String path,
        Map<String, List<String>> query,
        Map<String, List<String>> headers,
        boolean webSocketAvailable,
        boolean webSocketUpgrade,
        HubIdentity identity) {

    /**
     * Validates nullability of all fields and nested entries first, deep-copies query and header maps in iteration
     * order, and enforces RFC 9110 token, version, path, and allowlisted query/header constraints.
     *
     * @throws NullPointerException if any reference field or nested map key, value list, or element is null
     * @throws IllegalArgumentException if the method, version or path is invalid, names collide, a reserved
     *         query key lacks exactly one value, a query or header is malformed, or an upgrade is
     *         marked on a request other than an HTTP/1.1 GET
     */
    public TransportRequest {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(httpVersion, "httpVersion");
        Objects.requireNonNull(path, "path");
        var querySnapshot = ValueChecks.copyStringMultiMapNonNull(query, "query");
        var headerSnapshot = ValueChecks.copyStringMultiMapNonNull(headers, "headers");
        Objects.requireNonNull(identity, "identity");

        ValueChecks.requireHttpToken(method);
        ValueChecks.requireHttpVersion(httpVersion);
        ValueChecks.requireEndpointPath(path);
        if (querySnapshot.size() != query.size() || headerSnapshot.size() != headers.size()) {
            throw new IllegalArgumentException("Duplicate query or header name");
        }
        query = querySnapshot;
        headers = headerSnapshot;
        ValueChecks.validateAllowedQuery(query);
        ValueChecks.validateAllowedHeaders(headers);
        if (webSocketUpgrade && (!"GET".equals(method) || !"HTTP/1.1".equals(httpVersion))) {
            throw new IllegalArgumentException("WebSocket upgrade requires an HTTP/1.1 GET");
        }
    }

    /**
     * Returns a redacted string representation omitting path, query parameters, headers, HTTP version, and identity details.
     *
     * @return redacted representation
     */
    @Override
    public String toString() {
        return "TransportRequest[method=" + method
                + ", webSocketAvailable=" + webSocketAvailable
                + ", webSocketUpgrade=" + webSocketUpgrade
                + ", REDACTED]";
    }
}
