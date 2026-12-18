package io.github.izuloom.korda.mcp.server;

import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.server.internal.ServerChecks;
import io.github.izuloom.korda.mcp.server.internal.http.ServletEndpoint;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;
import java.util.function.Function;

/**
 * Optional Jakarta Servlet 6.1.0 mounting entry point for exposing an {@link McpServerBuilder} on
 * one exact absolute HTTP route with async dispatch enabled.
 *
 * <p>This is the sole public class in {@code mcp-server} linking provided-scope Jakarta Servlet
 * API classes; plain stdio servers never load this class.
 */
public final class ServletMount {

    /** Prevents instantiation of this static Servlet mounting utility. */
    private ServletMount() {
        throw new UnsupportedOperationException("ServletMount cannot be instantiated");
    }

    /**
     * Consumes an unused {@code builder} and mounts one authenticated MCP endpoint on {@code path}
     * within {@code context} before Servlet initialization completes.
     *
     * <p>Rejects duplicate routes, already-consumed builders, already-started Servlet contexts,
     * malformed or wildcard paths, and shared legacy HTTP mounts carrying non-isolated resources
     * or prompts without exposing any accepting endpoint on failure.
     *
     * @param builder unused server builder owning the catalog
     * @param profile exact MCP protocol profile ({@link Profile#MODERN_20260728} or
     *     {@link Profile#LEGACY_20251125})
     * @param path exact absolute Servlet route without wildcards, query, or fragment
     * @param context target Jakarta Servlet context prior to initialization
     * @param authenticatedIdentity per-request host authenticator resolving a verified
     *     {@link Identity} or returning {@code null} / throwing to refuse unauthenticated requests
     * @return active {@link RunningServer} handle
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code path} is malformed or contains wildcards/query/fragment
     * @throws IllegalStateException if {@code builder} was already consumed, {@code path} is already
     *     mapped, or {@code context} is already started
     * @throws McpFailure if catalog limits or isolation constraints are violated
     */
    public static RunningServer mount(
            McpServerBuilder builder,
            Profile profile,
            String path,
            ServletContext context,
            Function<HttpServletRequest, Identity> authenticatedIdentity) {
        Objects.requireNonNull(builder, "builder");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(authenticatedIdentity, "authenticatedIdentity");
        ServerChecks.requireExactServletPath(path);

        builder.consumeForServletMount();
        String traceId = ServerChecks.randomHex128();
        try {
            builder.registry().configureEndpointMode(profile, true, traceId);
            return ServletEndpoint.mount(
                    builder.registry(),
                    profile,
                    path,
                    context,
                    authenticatedIdentity,
                    builder.executor(),
                    builder.clock(),
                    traceId);
        } catch (IllegalStateException | IllegalArgumentException | McpFailure e) {
            builder.registry().markClosed();
            throw e;
        } catch (Throwable t) {
            builder.registry().markClosed();
            throw new IllegalStateException("Failed to mount MCP Servlet endpoint", t);
        }
    }
}
