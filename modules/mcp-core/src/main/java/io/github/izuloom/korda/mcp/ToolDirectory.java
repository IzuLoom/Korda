package io.github.izuloom.korda.mcp;

import java.util.Optional;

/**
 * Local, read-only tool catalog view operating on immutable revisions without network I/O.
 *
 * <p>Concurrent reads capture an immutable catalog revision. {@link #listFor(Identity, Optional)}
 * filters visibility before sorting by ASCII tool name and paginating, while
 * {@link #resolve(Identity, ToolKey)} requires full key equality and current visibility.
 */
public interface ToolDirectory {

    /**
     * Returns one filtered, ASCII-sorted page of visible tools for {@code identity}.
     *
     * <p>An empty {@code cursor} begins traversal. Stale, foreign, malformed, or expired cursors
     * fail with {@link McpFailure} carrying code {@code BAD_CURSOR}.
     *
     * @param identity non-null authenticated caller identity
     * @param cursor non-null optional opaque continuation cursor
     * @return non-null immutable page of visible {@link ToolDef} entries
     * @throws NullPointerException if {@code identity} or {@code cursor} is null
     * @throws McpFailure with code {@code BAD_CURSOR} if {@code cursor} is invalid, stale, foreign,
     *     or expired
     */
    public Page<ToolDef> listFor(Identity identity, Optional<String> cursor);

    /**
     * Resolves a single tool by exact {@link ToolKey} equality under current caller visibility.
     *
     * <p>Returns {@link Optional#empty()} identically for missing and inaccessible tools so hidden
     * entries are never disclosed.
     *
     * @param identity non-null authenticated caller identity
     * @param key non-null pinned tool key
     * @return non-null optional containing the visible definition, or empty if absent or hidden
     * @throws NullPointerException if {@code identity} or {@code key} is null
     */
    public Optional<ToolDef> resolve(Identity identity, ToolKey key);
}
