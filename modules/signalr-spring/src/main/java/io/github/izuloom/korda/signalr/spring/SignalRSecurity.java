package io.github.izuloom.korda.signalr.spring;

import java.util.Set;

/**
 * Immutable browser-origin, CORS credential, and query-token security policy for the Spring SignalR adapter.
 *
 * @param allowedOrigins immutable canonical set of permitted {@code http}/{@code https} browser origins; empty by default to deny all {@code Origin}-bearing requests
 * @param allowCredentials whether {@code Access-Control-Allow-Credentials: true} is emitted for permitted browser origins
 * @param allowQueryAccessToken whether a single non-empty {@code access_token} query parameter is permitted on TLS WebSocket or SSE {@code GET} requests
 */
public record SignalRSecurity(
        Set<String> allowedOrigins,
        boolean allowCredentials,
        boolean allowQueryAccessToken) {

    /**
     * Stub canonical constructor for the red-test baseline; validation and canonicalization are implemented next.
     */
    public SignalRSecurity {
        // Stub: full validation and normalization implemented after red tests fail as expected.
    }
}
