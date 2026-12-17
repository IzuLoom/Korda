package io.github.izuloom.korda.harness;

import java.time.Instant;
import java.util.concurrent.CompletionStage;

/**
 * Scoped service for storing, querying, correcting, forgetting, and purging long-term memories.
 *
 * <p>Memory grants are independent of chat history. Mutations require a current scope and expected
 * version. Forget and purge revoke access immediately before scheduling asynchronous cleanup.</p>
 */
public interface Memories {

    /**
     * Stores a new memory entry under the authorized scope.
     *
     * @param draft the memory draft specifying scope, text, provenance, consent, and expiry
     * @param caller the authenticated caller context
     * @return a completion stage yielding the committed memory record
     */
    CompletionStage<Memory> put(MemoryDraft draft, CallContext caller);

    /**
     * Fetches the exact authorized current version of a memory record.
     *
     * @param id the memory identifier
     * @param caller the authenticated caller context
     * @return a completion stage yielding the memory record
     */
    CompletionStage<Memory> get(MemoryId id, CallContext caller);

    /**
     * Searches authorized memories matching the supplied scoped query.
     *
     * @param query the memory search query, cursor, and page limit
     * @param caller the authenticated caller context
     * @return a completion stage yielding a page of matching memories
     */
    CompletionStage<Page<Memory>> find(MemoryQuery query, CallContext caller);

    /**
     * Lists authorized memories within a memory scope.
     *
     * @param scope the target memory scope
     * @param cursor the pagination cursor, or empty cursor for the first page
     * @param caller the authenticated caller context
     * @return a completion stage yielding a page of memories
     */
    CompletionStage<Page<Memory>> list(MemoryScope scope, Cursor cursor, CallContext caller);

    /**
     * Replaces an existing memory entry after verifying its expected revision.
     *
     * @param edit the memory edit containing identifier, expected revision, and replacement draft
     * @param caller the authenticated caller context
     * @return a completion stage yielding the updated memory record
     */
    CompletionStage<Memory> correct(MemoryEdit edit, CallContext caller);

    /**
     * Revokes access to a memory entry immediately and records pending asynchronous invalidations.
     *
     * @param id the memory identifier to forget
     * @param expectedRevision the expected nonnegative revision for compare-and-set
     * @param caller the authenticated caller context
     * @return a completion stage yielding the purge receipt
     */
    CompletionStage<PurgeReceipt> forget(MemoryId id, long expectedRevision, CallContext caller);

    /**
     * Revokes and schedules cleanup for all authorized memories expired on or before {@code through}.
     *
     * @param through the inclusive UTC expiry cutoff instant
     * @param caller the authenticated caller context
     * @return a completion stage yielding the purge receipt
     */
    CompletionStage<PurgeReceipt> purgeExpired(Instant through, CallContext caller);
}
