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
 * @param path canonical application-relative request path starting with {@code "/"}
 * @param query immutable map of allowed lowercase query parameter names ({@code id}, {@code negotiateversion}, {@code usestatefulreconnect}) to ordered values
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
     * @throws IllegalArgumentException if any field violates HTTP token, version, path, or allowlist rules
     */
    public TransportRequest {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(httpVersion, "httpVersion");
        Objects.requireNonNull(path, "path");
        query = ValueChecks.copyStringMultiMapNonNull(query, "query");
        headers = ValueChecks.copyStringMultiMapNonNull(headers, "headers");
        Objects.requireNonNull(identity, "identity");

        ValueChecks.requireHttpToken(method);
        ValueChecks.requireHttpVersion(httpVersion);
        ValueChecks.requireRequestPath(path);
        ValueChecks.validateAllowedQuery(query);
        ValueChecks.validateAllowedHeaders(headers);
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
