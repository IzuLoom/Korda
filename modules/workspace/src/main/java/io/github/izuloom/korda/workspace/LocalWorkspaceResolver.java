package io.github.izuloom.korda.workspace;

import java.util.concurrent.CompletionStage;

/**
 * Target-local resolver that pins an active workspace lease under exclusive host quiescence before
 * exposing controlled directory and file channel operations.
 */
public interface LocalWorkspaceResolver {
    /**
     * Validates the live lease snapshot, authority attenuation, exclusive mutation fence, and
     * recorded root identities before returning an owned {@link RootPin}.
     * Close the delivered pin after closing its channels. If cancellation or a timeout wins
     * before delivery, the resolver closes the undelivered pin and keeps the lease intact.
     *
     * @param lease active lease snapshot whose mapping digest and expiry must remain current
     * @param ctx call context attenuating the lease's original authority
     * @return stage completing with an owned {@link RootPin} or failing with {@link WorkspaceException}
     * @throws NullPointerException if {@code lease} or {@code ctx} is null
     */
    CompletionStage<RootPin> pin(WorkspaceLease lease, CallContext ctx);
}
