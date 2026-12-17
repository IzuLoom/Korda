package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Scoped asynchronous service for creating, querying, and managing session lifecycles.
 *
 * <p>Creating a session allocates an empty default branch. Archiving bars writes, deleting hides content
 * and schedules irreversible purge, and restoring succeeds only before purge completes. Every operation
 * reauthorizes {@link CallContext}.
 */
public interface Sessions {
    /**
     * Creates a new active session and allocates its empty default branch.
     *
     * @param spec application name, initial title, and host-supplied retention duration
     * @param caller authenticated call context owning the new session
     * @return stage completing with the created {@link Session}, or failing with {@link HarnessException}
     */
    CompletionStage<Session> create(SessionSpec spec, CallContext caller);

    /**
     * Reads an authorized session by identifier.
     *
     * @param id durable session identifier
     * @param caller authenticated call context
     * @return stage completing with the {@link Session}, or failing with {@link HarnessException}
     */
    CompletionStage<Session> get(SessionId id, CallContext caller);

    /**
     * Lists authorized sessions matching {@code filter} starting after {@code cursor}.
     *
     * @param filter optional app filter, state set, and page limit
     * @param cursor empty cursor for the first page, or a scope-bound continuation cursor
     * @param caller authenticated call context
     * @return stage completing with a {@link Page} of matching {@link Session} records
     */
    CompletionStage<Page<Session>> list(SessionFilter filter, Cursor cursor, CallContext caller);

    /**
     * Renames a session using optimistic concurrency on its revision; {@code change.title()} must be present.
     *
     * @param change session identifier, expected revision, and replacement non-blank title
     * @param caller authenticated call context
     * @return stage completing with the updated {@link Session}, or failing with {@link HarnessException}
     */
    CompletionStage<Session> rename(SessionChange change, CallContext caller);

    /**
     * Transitions an active session to {@link SessionState#ARCHIVED}, barring further writes.
     *
     * @param change session identifier and expected revision (with empty title)
     * @param caller authenticated call context
     * @return stage completing with the archived {@link Session}, or failing with {@link HarnessException}
     */
    CompletionStage<Session> archive(SessionChange change, CallContext caller);

    /**
     * Marks a session {@link SessionState#DELETED}, hiding content and scheduling purge.
     *
     * @param change session identifier and expected revision (with empty title)
     * @param caller authenticated call context
     * @return stage completing with the deleted {@link Session}, or failing with {@link HarnessException}
     */
    CompletionStage<Session> delete(SessionChange change, CallContext caller);

    /**
     * Restores an archived or deleted session prior to irreversible purge.
     *
     * @param change session identifier and expected revision (with empty title)
     * @param caller authenticated call context
     * @return stage completing with the restored {@link Session}, or failing with {@link HarnessException}
     */
    CompletionStage<Session> restore(SessionChange change, CallContext caller);
}
