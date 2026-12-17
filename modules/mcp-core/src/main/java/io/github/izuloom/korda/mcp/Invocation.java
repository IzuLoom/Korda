package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ValueChecks;
import java.util.Objects;

/**
 * Immutable server-side invocation context pairing an authenticated {@link Identity}, server-issued
 * opaque correlation references, and the exact {@link ToolRequest}.
 *
 * <p>No bearer credential or ambient thread-local context is carried by this value.
 *
 * @param identity host-authenticated caller identity
 * @param requestRef server-generated opaque request reference matching {@code [A-Za-z0-9_-]{1,128}}
 * @param traceId opaque trace identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param request exact tool request bound to this invocation
 */
public record Invocation(
        Identity identity,
        String requestRef,
        String traceId,
        ToolRequest request) {

    /**
     * Validates that all invocation components are non-null and correlation references are valid
     * opaque ASCII identifiers.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code requestRef} or {@code traceId} is malformed
     */
    public Invocation {
        Objects.requireNonNull(identity, "identity");
        ValueChecks.requireOpaqueId(requestRef, "requestRef");
        ValueChecks.requireOpaqueId(traceId, "traceId");
        Objects.requireNonNull(request, "request");
    }

    /**
     * Returns only the simple type name so invocation metadata and arguments never leak in diagnostics.
     *
     * @return the constant string {@code "Invocation"}
     */
    @Override
    public final String toString() {
        return "Invocation";
    }
}
