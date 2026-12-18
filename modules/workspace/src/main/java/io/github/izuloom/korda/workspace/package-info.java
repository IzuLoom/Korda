/**
 * Deterministic workspace leases, logical file and blob references, and host-guarded local root
 * resolution for Korda.
 *
 * <p>All public parameters and record components (including collection entries) are non-null. Null
 * arguments fail with {@link NullPointerException}, and malformed values fail with
 * {@link IllegalArgumentException} before any I/O. Operational failures surface as
 * {@link io.github.izuloom.korda.workspace.WorkspaceException} carrying only a stable error code
 * and correlation trace identifier.
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:workspace} to the application and use Java 25 or later.
 * Open a private base with {@link LocalWorkspaces#open} and recover before accepting requests.
 * The example acquires a lease, writes and exports an artifact through a {@link RootPin}, then
 * releases the lease. Replace the demonstration {@link HostGuard} with the platform's guard.
 *
 * <p>Save the following file as {@code consumer/WorkspaceConsumer.java} under the application's Java source root
 * and run {@code consumer.WorkspaceConsumer.main}.
 *
 * {@snippet file="consumer/WorkspaceConsumer.java"}
 */
package io.github.izuloom.korda.workspace;
