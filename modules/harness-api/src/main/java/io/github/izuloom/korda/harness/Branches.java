package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Scoped service for creating, listing, selecting, inspecting, and comparing session branches.
 *
 * <p>All operations reauthorize the caller context on every invocation.</p>
 */
public interface Branches {

    /**
     * Forks a new branch at the specified committed message after verifying the expected head.
     *
     * @param at the message identifier at which to fork
     * @param expectedHead the expected head of the source branch for compare-and-set verification
     * @param caller the authenticated caller context
     * @return a completion stage yielding the newly created branch
     */
    CompletionStage<Branch> fork(MessageId at, Head expectedHead, CallContext caller);

    /**
     * Lists authorized branches belonging to a session.
     *
     * @param sessionId the owning session identifier
     * @param cursor the pagination cursor, or empty cursor for the first page
     * @param caller the authenticated caller context
     * @return a completion stage yielding a page of branches
     */
    CompletionStage<Page<Branch>> list(SessionId sessionId, Cursor cursor, CallContext caller);

    /**
     * Updates the session's preferred selected branch without mutating branch history.
     *
     * @param branchId the branch identifier to select
     * @param expectedRevision the expected nonnegative session revision for compare-and-set
     * @param caller the authenticated caller context
     * @return a completion stage yielding the selected branch
     */
    CompletionStage<Branch> select(BranchId branchId, long expectedRevision, CallContext caller);

    /**
     * Returns the current committed head of a branch.
     *
     * @param branchId the branch identifier
     * @param caller the authenticated caller context
     * @return a completion stage yielding the branch head
     */
    CompletionStage<Head> head(BranchId branchId, CallContext caller);

    /**
     * Compares two branches and returns their common ancestor and unique message suffixes.
     *
     * @param left the left branch identifier
     * @param right the right branch identifier
     * @param caller the authenticated caller context
     * @return a completion stage yielding the branch diff
     */
    CompletionStage<BranchDiff> compare(BranchId left, BranchId right, CallContext caller);
}
