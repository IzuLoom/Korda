package io.github.izuloom.korda.harness;

/**
 * Lifecycle state of a harness {@link Session}.
 *
 * <p>Archiving bars further writes; deleting hides content and schedules irreversible purge;
 * restoring succeeds only before {@link #PURGED}.
 */
public enum SessionState {
    /** Session is open for reads, writes, branching, and run admission. */
    ACTIVE,
    /** Session is read-only; writes and new runs are barred until restored. */
    ARCHIVED,
    /** Session content is hidden and scheduled for asynchronous purge, but still restorable. */
    DELETED,
    /** Session content has been irreversibly purged and cannot be restored. */
    PURGED
}
