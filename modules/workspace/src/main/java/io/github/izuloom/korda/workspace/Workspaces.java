package io.github.izuloom.korda.workspace;

import java.time.Duration;
import java.util.concurrent.CompletionStage;

/**
 * Authority-bound, thread-safe asynchronous facade for managing workspace leases on one host.
 *
 * <p>Methods never block the caller thread and return thread-safe {@link CompletionStage}
 * instances whose operational failures surface as {@link WorkspaceException}. Cancelling a
 * returned observer stage never cancels or releases an in-flight reservation.
 */
public interface Workspaces {
    /**
     * Authorizes, reserves, journals, creates area roots, and activates a new workspace generation.
     *
     * @param request validated acquisition request
     * @param ctx call context attenuating the bound session authority
     * @return stage completing with the active {@link WorkspaceLease} or failing with {@link WorkspaceException}
     * @throws NullPointerException if {@code request} or {@code ctx} is null
     */
    CompletionStage<WorkspaceLease> acquire(WorkspaceRequest request, CallContext ctx);

    /**
     * Projects the current authorized mapping, effective grants, and expiry for an active workspace.
     *
     * @param ref workspace identity and generation to inspect
     * @param ctx call context attenuating the bound session authority
     * @return stage completing with the {@link WorkspaceView} or failing with {@link WorkspaceException}
     * @throws NullPointerException if {@code ref} or {@code ctx} is null
     */
    CompletionStage<WorkspaceView> describe(WorkspaceRef ref, CallContext ctx);

    /**
     * Extends an active lease once per replay key, capped by both session authority and call deadline.
     *
     * @param id active lease lookup token
     * @param ttl requested whole-millisecond TTL in {@code [1000, 86400000]}
     * @param ctx call context attenuating the bound session authority
     * @return stage completing with a new {@link WorkspaceLease} snapshot or failing with {@link WorkspaceException}
     * @throws NullPointerException if {@code id}, {@code ttl}, or {@code ctx} is null
     * @throws IllegalArgumentException if {@code ttl} violates whole-millisecond bounds
     */
    CompletionStage<WorkspaceLease> renew(LeaseId id, Duration ttl, CallContext ctx);

    /**
     * Releases or quarantines a lease using the session's bound authority and joins any prior
     * disposition on authorized retry.
     *
     * @param id lease lookup token
     * @param mode requested release disposition ({@link ReleaseMode#DISCARD} or {@link ReleaseMode#QUARANTINE})
     * @return stage completing with {@link ReleaseResult} or failing with {@link WorkspaceException}
     * @throws NullPointerException if {@code id} or {@code mode} is null
     */
    CompletionStage<ReleaseResult> release(LeaseId id, ReleaseMode mode);
}
