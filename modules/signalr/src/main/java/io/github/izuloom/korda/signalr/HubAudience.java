package io.github.izuloom.korda.signalr;

import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable recipient selector for outbound SignalR messages within a single hub endpoint path.
 *
 * @param kind selection mode determining how {@code ids} are interpreted
 * @param ids immutable set of target identifiers, empty if and only if {@code kind} is {@link Kind#ALL}
 * @param excludedConnectionIds immutable set of connection identifiers excluded after selection
 */
public record HubAudience(Kind kind, Set<String> ids, Set<String> excludedConnectionIds) {

    /**
     * Audience selection categories supported by {@link HubAudience}.
     */
    public enum Kind {
        /** Selects all connected clients on the endpoint. */
        ALL,
        /** Selects the union of specified logical connection identifiers. */
        CONNECTIONS,
        /** Selects the union of connections belonging to specified user identifiers. */
        USERS,
        /** Selects the union of connections belonging to specified group names. */
        GROUPS
    }

    /**
     * Validates non-null components and elements first, snapshots sets in iteration order, and enforces kind-specific
     * identifier bounds. Connection IDs are opaque nonempty Unicode scalar strings. User IDs and group names
     * require 1 to 256 UTF-8 bytes and must contain no control characters.
     *
     * @throws NullPointerException if {@code kind}, {@code ids}, {@code excludedConnectionIds}, or any element is null
     * @throws IllegalArgumentException if {@code ids} emptiness or any identifier violates SR-API constraints
     */
    public HubAudience {
        Objects.requireNonNull(kind, "kind");
        ids = ValueChecks.copyNonNullStringSet(ids, "ids");
        excludedConnectionIds = ValueChecks.copyNonNullStringSet(excludedConnectionIds, "excludedConnectionIds");
        ValueChecks.validateAudience(kind, ids, excludedConnectionIds);
    }

    /**
     * Returns a redacted string representation omitting all target and excluded identifiers.
     *
     * @return redacted representation
     */
    @Override
    public String toString() {
        return "HubAudience[kind=" + kind + ", idCount=" + ids.size()
                + ", excludedCount=" + excludedConnectionIds.size() + "]";
    }
}
