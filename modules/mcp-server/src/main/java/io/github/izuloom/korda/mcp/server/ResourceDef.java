package io.github.izuloom.korda.mcp.server;

import io.github.izuloom.korda.mcp.server.internal.ServerChecks;
import java.net.URI;

/**
 * Immutable definition of an explicitly registered plain-text MCP resource served under an
 * absolute {@code korda:} URI.
 *
 * @param uri registered absolute {@code korda:} URI without userinfo or fragment
 * @param name case-sensitive MCP name matching {@code [A-Za-z0-9_.-]{1,128}}
 * @param mediaType exact MIME media type, which must be {@code text/plain}
 */
public record ResourceDef(URI uri, String name, String mediaType) {

    /**
     * Validates that {@code uri} is an explicit absolute {@code korda:} URI, {@code name} is a
     * valid MCP name, and {@code mediaType} equals {@code text/plain}.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if the URI scheme/shape, name, or media type is invalid
     */
    public ResourceDef {
        ServerChecks.requireKordaResourceUri(uri);
        ServerChecks.requireMcpName(name, "name");
        ServerChecks.requireTextPlainMediaType(mediaType);
    }

    /**
     * Returns only the simple type name so resource URIs and labels never appear in generic logs.
     *
     * @return the constant string {@code "ResourceDef"}
     */
    @Override
    public final String toString() {
        return "ResourceDef";
    }
}
