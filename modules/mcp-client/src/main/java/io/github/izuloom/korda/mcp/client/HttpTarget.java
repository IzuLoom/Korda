package io.github.izuloom.korda.mcp.client;

import io.github.izuloom.korda.mcp.client.internal.ClientChecks;
import java.net.URI;

/**
 * Caller-selected HTTPS MCP endpoint paired with an opaque host credential lookup reference.
 *
 * <p>The endpoint must be an absolute {@code https} URI with a host and path and without userinfo,
 * fragment, or credential-bearing query parameters. Redirects, ambient credentials, and automatic
 * authorization retries are disabled by the client transport.
 *
 * @param endpoint approved absolute HTTPS endpoint URI
 * @param credentialRef opaque local lookup key matching {@code [A-Za-z0-9_-]{1,128}}
 */
public record HttpTarget(URI endpoint, String credentialRef) implements Transport {

    /**
     * Validates the HTTPS endpoint shape and opaque credential reference without performing I/O.
     *
     * @throws NullPointerException if {@code endpoint} or {@code credentialRef} is null
     * @throws IllegalArgumentException if {@code endpoint} is not a safe absolute HTTPS URI or
     *     {@code credentialRef} is not a valid opaque identifier
     */
    public HttpTarget {
        ClientChecks.requireHttpsEndpoint(endpoint);
        ClientChecks.requireOpaqueId(credentialRef, "credentialRef");
    }

    /**
     * Returns only the simple type name so endpoint URIs and credential references never leak into
     * diagnostic logs.
     *
     * @return the constant string {@code "HttpTarget"}
     */
    @Override
    public final String toString() {
        return "HttpTarget";
    }
}
