package io.github.izuloom.korda.mcp.client;

import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.client.internal.ClientChecks;
import java.time.Duration;
import java.util.Objects;

/**
 * Complete authenticated partition and transport specification for establishing one {@link McpPeer}.
 *
 * <p>Each connection pins an exact origin label, protocol profile, transport target, authenticated
 * identity, and positive operation timeout ceiling of at most 120 seconds.
 *
 * @param origin configured origin identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param profile exact MCP protocol profile to negotiate without fallback
 * @param transport caller-selected {@link HttpTarget} or {@link ChildTarget}
 * @param identity host-authenticated caller identity bounding the session partition
 * @param timeout positive overall operation timeout ceiling of at most 120 seconds
 */
public record ServerSpec(
        String origin,
        Profile profile,
        Transport transport,
        Identity identity,
        Duration timeout) {

    /**
     * Validates all components and enforces the positive, at-most-120-second timeout ceiling.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code origin} is invalid or {@code timeout} is not
     *     strictly positive and at most 120 seconds
     */
    public ServerSpec {
        ClientChecks.requireOpaqueId(origin, "origin");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(transport, "transport");
        Objects.requireNonNull(identity, "identity");
        ClientChecks.requireBoundedTimeout(timeout);
    }

    /**
     * Returns only the simple type name so partition origins and identities never appear in logs.
     *
     * @return the constant string {@code "ServerSpec"}
     */
    @Override
    public final String toString() {
        return "ServerSpec";
    }
}
