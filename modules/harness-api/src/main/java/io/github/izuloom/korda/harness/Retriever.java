package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Source-level asynchronous retrieval SPI invoked by {@link Retrieval} implementations.
 *
 * <p>Accepts an empty {@link Cursor} at initial entry and a source-issued continuation cursor on
 * subsequent pages. Implementations must recheck caller authorization and source freshness on every search.
 */
public interface Retriever {
    /**
     * Searches the underlying source for hits matching {@code query}, resuming after {@code after}.
     *
     * @param query validated query specification
     * @param after empty cursor for the first page, or a continuation cursor issued by this retriever
     * @param caller authenticated call context used to authorize source access and disclosure
     * @return stage completing with a {@link RetrievalPage}, or failing with {@link HarnessException}
     */
    CompletionStage<RetrievalPage> search(QuerySpec query, Cursor after, CallContext caller);
}
