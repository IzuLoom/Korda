package io.github.izuloom.korda.mcp;

import java.util.concurrent.CompletionStage;

/**
 * Host authorization policy separating synchronous lookup visibility from asynchronous
 * per-invocation execution grants.
 *
 * <p>Implementations must be safe for overlapping concurrent callbacks. Visibility alone never
 * grants execution authority; exceptions, null stages or decisions, and expired identities must
 * always fail closed.
 */
public interface ToolPolicy {

    /**
     * Evaluates a synchronous, bounded, local visibility predicate before catalog listing or lookup.
     *
     * @param identity non-null authenticated caller identity
     * @param key non-null pinned tool key under consideration
     * @return {@code true} only if {@code key} may be disclosed to {@code identity}
     * @throws NullPointerException if {@code identity} or {@code key} is null
     */
    public boolean visible(Identity identity, ToolKey key);

    /**
     * Asynchronously evaluates execution authorization immediately before tool dispatch against the
     * current identity, deadline, pinned key, schema version, and exact arguments.
     *
     * @param invocation non-null invocation candidate to authorize
     * @return non-null completion stage resolving to a non-null {@link Decision}
     * @throws NullPointerException if {@code invocation} is null
     */
    public CompletionStage<Decision> authorize(Invocation invocation);
}
