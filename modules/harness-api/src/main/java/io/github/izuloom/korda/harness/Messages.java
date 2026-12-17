package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Scoped service for appending, reading, paging, revising, and regenerating committed messages.
 *
 * <p>Messages are immutable once committed. Revising creates a sibling message on a new branch;
 * regenerating returns a new branch positioned at the preceding user input without issuing a model
 * call.</p>
 */
public interface Messages {

    /**
     * Appends a new committed message to a branch after verifying the expected head.
     *
     * @param draft the message draft to append
     * @param expectedHead the expected current branch head for compare-and-set
     * @param caller the authenticated caller context
     * @return a completion stage yielding the committed message
     */
    CompletionStage<Message> append(MessageDraft draft, Head expectedHead, CallContext caller);

    /**
     * Fetches a committed message by identifier.
     *
     * @param id the message identifier
     * @param caller the authenticated caller context
     * @return a completion stage yielding the message
     */
    CompletionStage<Message> get(MessageId id, CallContext caller);

    /**
     * Pages through committed messages on a branch in history order.
     *
     * @param branchId the branch identifier
     * @param cursor the pagination cursor, or empty cursor for the first page
     * @param caller the authenticated caller context
     * @return a completion stage yielding a page of messages
     */
    CompletionStage<Page<Message>> page(BranchId branchId, Cursor cursor, CallContext caller);

    /**
     * Creates a revised sibling message on a new branch after verifying the expected branch head.
     *
     * @param edit the message revision specification
     * @param expectedHead the expected source branch head for compare-and-set
     * @param caller the authenticated caller context
     * @return a completion stage yielding the newly committed sibling message
     */
    CompletionStage<Message> revise(MessageEdit edit, Head expectedHead, CallContext caller);

    /**
     * Forks a new branch positioned at the user input preceding the specified message without
     * implicitly submitting a model run.
     *
     * @param id the message identifier to regenerate from
     * @param expectedHead the expected source branch head for compare-and-set
     * @param caller the authenticated caller context
     * @return a completion stage yielding the newly created branch ready for a new run
     */
    CompletionStage<Branch> regenerate(MessageId id, Head expectedHead, CallContext caller);
}
