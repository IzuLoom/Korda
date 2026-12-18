package io.github.izuloom.korda.mcp.client;

import io.github.izuloom.korda.mcp.client.internal.ClientChecks;

/**
 * Caller-selected supervised child-process target identified by an opaque preapproved descriptor
 * identifier.
 *
 * <p>No executable path, shell command, or argument string is accepted here; only the host's
 * injected {@link McpProcessSupervisor} resolves the approved executable, arguments, limits, and
 * isolation.
 *
 * @param approvedSpecId opaque preapproved descriptor identifier matching {@code [A-Za-z0-9_-]{1,128}}
 */
public record ChildTarget(String approvedSpecId) implements Transport {

    /**
     * Validates that {@code approvedSpecId} is a well-formed opaque identifier.
     *
     * @throws NullPointerException if {@code approvedSpecId} is null
     * @throws IllegalArgumentException if {@code approvedSpecId} is empty, too long, or contains
     *     disallowed characters
     */
    public ChildTarget {
        ClientChecks.requireOpaqueId(approvedSpecId, "approvedSpecId");
    }

    /**
     * Returns only the simple type name so approved descriptor identifiers do not leak into logs.
     *
     * @return the constant string {@code "ChildTarget"}
     */
    @Override
    public final String toString() {
        return "ChildTarget";
    }
}
