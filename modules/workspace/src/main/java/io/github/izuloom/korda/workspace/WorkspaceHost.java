package io.github.izuloom.korda.workspace;

import java.util.concurrent.CompletionStage;

/**
 * Exclusive local owner of a private workspace base directory, durable lease journals, and root
 * resolution lifecycle.
 *
 * <p>Callers must complete {@link #recover()} before calling {@link #sessions(CallContext)} or
 * {@link #resolver()}. Closing is idempotent, seals new work, closes active pins, waits for
 * outstanding I/O on the management thread, and releases the exclusive base file lock.
 */
public interface WorkspaceHost extends AutoCloseable {
    /**
     * Creates an authority-bound, thread-safe {@link Workspaces} facade after successful recovery.
     *
     * @param authority trusted session authority context
     * @return session facade bound to {@code authority}
     * @throws NullPointerException if {@code authority} is null
     * @throws IllegalStateException if {@link #recover()} has not succeeded yet
     * @throws WorkspaceException with {@code CLOSED} or {@code STORE_UNAVAILABLE} if the host is closed or sealed
     */
    Workspaces sessions(CallContext authority);

    /**
     * Returns the local resolver bound to this host while the host is open and recovered.
     *
     * @return local workspace resolver
     * @throws IllegalStateException if {@link #recover()} has not succeeded yet
     * @throws WorkspaceException with {@code CLOSED} or {@code STORE_UNAVAILABLE} if the host is closed or sealed
     */
    LocalWorkspaceResolver resolver();

    /**
     * Runs serialized startup recovery, rebuilding indexes, revoking stale active leases, and
     * sealing unresolved slots.
     *
     * <p>Concurrent callers share the first recovery stage. Repeated calls after a successful
     * recovery complete immediately without invalidating newly acquired leases.
     *
     * @return stage completing when the host enters the open state or failing with {@link WorkspaceException}
     */
    CompletionStage<Void> recover();

    /**
     * Closes the host idempotently, sealing issuance, invalidating and closing active pins, waiting
     * for outstanding I/O on the calling management thread, and releasing the base file lock.
     */
    @Override
    void close();
}
