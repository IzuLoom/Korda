package io.github.izuloom.korda.signalr.spring;

import io.github.izuloom.korda.signalr.spring.internal.OriginValidator;
import java.util.Set;

/**
 * Immutable browser-origin, CORS credential, and query-token security policy for the Spring SignalR adapter.
 *
 * @param allowedOrigins immutable insertion-ordered set of canonical {@code http}/{@code https} browser origins; empty by default to deny all {@code Origin}-bearing requests
 * @param allowCredentials whether {@code Access-Control-Allow-Credentials: true} is emitted for permitted browser origins
 * @param allowQueryAccessToken whether a single non-empty {@code access_token} query parameter is permitted on TLS WebSocket or SSE {@code GET} requests
 */
public record SignalRSecurity(
        Set<String> allowedOrigins,
        boolean allowCredentials,
        boolean allowQueryAccessToken) {

    /**
     * Validates non-nullity of the origin set and every entry first, then validates and normalizes every origin
     * to canonical lowercase scheme/host with default ports omitted while rejecting canonical duplicates.
     *
     * @throws NullPointerException if {@code allowedOrigins} or any element is {@code null}
     * @throws IllegalArgumentException if any origin is malformed, non-ASCII, opaque, wildcarded, carries
     *         userinfo/path/query/fragment, has an invalid port, or duplicates another canonical origin
     */
    public SignalRSecurity {
        allowedOrigins = OriginValidator.canonicalizeAllowedOrigins(allowedOrigins);
    }

    /**
     * Returns a redacted diagnostic representation omitting configured origin values.
     *
     * @return redacted string representation
     */
    @Override
    public String toString() {
        return "SignalRSecurity[allowedOrigins=REDACTED(" + allowedOrigins.size()
                + "), allowCredentials=" + allowCredentials
                + ", allowQueryAccessToken=" + allowQueryAccessToken + "]";
    }
}
