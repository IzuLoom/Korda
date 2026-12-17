/**
 * Deterministic workspace leases, logical file and blob references, and host-guarded local root
 * resolution for Korda.
 *
 * <p>All public parameters and record components (including collection entries) are non-null. Null
 * arguments fail with {@link NullPointerException}, and malformed values fail with
 * {@link IllegalArgumentException} before any I/O. Operational failures surface as
 * {@link io.github.izuloom.korda.workspace.WorkspaceException} carrying only a stable error code
 * and correlation trace identifier.
 */
package io.github.izuloom.korda.workspace;
