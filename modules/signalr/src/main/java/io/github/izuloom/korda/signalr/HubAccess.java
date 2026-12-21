package io.github.izuloom.korda.signalr;

import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import java.util.Objects;

/**
 * Explicit application-supplied authorization policy evaluated for hub connections, invocations, and refreshes.
 * Implementations must be thread-safe, bounded and nonblocking. The server treats a thrown exception as denial.
 */
public interface HubAccess {

    /**
     * Evaluates whether a connection attempt to {@code path} by {@code identity} is permitted.
     *
     * @param path registered hub path
     * @param identity verified caller identity
     * @return {@code true} to allow the connection, {@code false} to deny
     */
    boolean allowConnection(String path, HubIdentity identity);

    /**
     * Evaluates whether {@code call} is permitted to invoke the canonical registered {@code target}.
     *
     * @param call current invocation context carrying the authorized identity snapshot
     * @param target canonical registered target name
     * @return {@code true} to allow invocation binding and execution, {@code false} to deny
     */
    boolean allowInvocation(HubCall call, String target);

    /**
     * Evaluates whether a credential refresh on {@code path} may transition from {@code previous} to {@code proposed}.
     * The default implementation requires both identities to be authenticated with identical issuer, tenant, subject,
     * user identifier, and claims.
     *
     * @param path registered hub path
     * @param previous current verified identity
     * @param proposed replacement verified identity
     * @return {@code true} to accept the replacement identity, {@code false} to reject
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if the path violates the endpoint syntax
     */
    default boolean allowRefresh(String path, HubIdentity previous, HubIdentity proposed) {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(previous, "previous");
        Objects.requireNonNull(proposed, "proposed");
        ValueChecks.requireEndpointPath(path);
        return previous.authenticated()
                && proposed.authenticated()
                && previous.issuer().equals(proposed.issuer())
                && previous.tenant().equals(proposed.tenant())
                && previous.subject().equals(proposed.subject())
                && previous.userId().equals(proposed.userId())
                && previous.claims().equals(proposed.claims());
    }
}
