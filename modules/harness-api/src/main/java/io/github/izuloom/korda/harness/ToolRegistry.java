package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Registry managing typed {@link RegisteredTool} bindings and scoped {@link ToolSummary} listings.
 *
 * <p>The trusted host instance accepts synchronous registration before {@link #freeze()} and rejects
 * duplicate keys or post-freeze registration with {@link IllegalStateException}. {@link #resolve(ToolKey, CallContext)}
 * fails with {@link IllegalStateException} before freeze and performs live grant filtering after freeze.
 * The user-facing {@link Harness#tools()} facade exposes {@link #list(Cursor, CallContext)} only and rejects
 * mutation, freeze, and resolve calls with {@link SecurityException}.
 */
public interface ToolRegistry {
    /**
     * Synchronously registers a validated typed {@link RegisteredTool} binding before {@link #freeze()}.
     *
     * @param <I> decoded tool input type
     * @param <O> encoded tool output type
     * @param binding validated tool definition, optional preparation, and handler binding
     */
    <I, O> void register(RegisteredTool<I, O> binding);

    /**
     * Atomically and idempotently freezes this registry so no further tools may be registered and resolution is enabled.
     */
    void freeze();

    /**
     * Resolves a single typed tool binding after freeze subject to live caller grant filtering.
     *
     * @param key exact tool namespace, name, and version key
     * @param caller authenticated call context used for live grant filtering
     * @return stage completing with the authorized {@link RegisteredTool}, or failing with {@link HarnessException}
     */
    CompletionStage<RegisteredTool<?, ?>> resolve(ToolKey key, CallContext caller);

    /**
     * Shorthand for registering a {@link Effect#READ} tool with {@link ApprovalMode#NEVER} and no preparation.
     *
     * @param <I> decoded tool input type
     * @param <O> encoded tool output type
     * @param definition read-only, non-gated tool definition
     * @param handler execution handler paired strictly with {@code definition}
     */
    <I, O> void register(ToolDefinition<I, O> definition, ToolHandler<I, O> handler);

    /**
     * Lists authorized {@link ToolSummary} projections visible to {@code caller} starting after {@code cursor}.
     *
     * @param cursor empty cursor for the first page, or a scope-bound continuation cursor
     * @param caller authenticated call context used to filter visible tools
     * @return stage completing with a {@link Page} of {@link ToolSummary} projections
     */
    CompletionStage<Page<ToolSummary>> list(Cursor cursor, CallContext caller);
}
