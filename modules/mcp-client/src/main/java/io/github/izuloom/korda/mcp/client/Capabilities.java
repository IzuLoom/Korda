package io.github.izuloom.korda.mcp.client;

import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.client.internal.ClientChecks;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable snapshot of the negotiated MCP protocol profile and exact wire method names advertised
 * by a connected peer.
 *
 * <p>Unknown optional methods never grant access, and an empty method set permits no feature calls.
 *
 * @param profile negotiated protocol profile
 * @param methods unmodifiable set of supported exact wire method names
 */
public record Capabilities(Profile profile, Set<String> methods) {

    /**
     * Validates {@code profile} and snapshots {@code methods} into an immutable set after verifying
     * each wire method name.
     *
     * @throws NullPointerException if {@code profile}, {@code methods}, or any element is null
     * @throws IllegalArgumentException if any wire method name is blank or malformed
     */
    public Capabilities {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(methods, "methods");
        Set<String> snapshot = Set.copyOf(methods);
        for (String method : snapshot) {
            ClientChecks.requireWireMethodName(method);
        }
        methods = snapshot;
    }

    /**
     * Returns only the simple type name so capability metadata stays redacted in generic logs.
     *
     * @return the constant string {@code "Capabilities"}
     */
    @Override
    public final String toString() {
        return "Capabilities";
    }
}
