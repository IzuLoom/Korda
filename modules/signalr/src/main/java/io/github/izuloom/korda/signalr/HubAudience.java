package io.github.izuloom.korda.signalr;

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
}
