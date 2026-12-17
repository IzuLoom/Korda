package io.github.izuloom.korda.harness;

import java.util.Map;
import java.util.concurrent.CompletionStage;

/**
 * Scoped asynchronous retrieval service for planning, executing, merging, reranking, and citing grounded sources.
 *
 * <p>Source version, transfer permission, and caller authorization are enforced both before search and
 * before disclosure. Implementations are thread-safe and reauthorize every call using {@link CallContext}.
 */
public interface Retrieval {
    /**
     * Authorizes candidate sources and produces an immutable retrieval plan for {@code query}.
     *
     * @param query the retrieval query specification
     * @param caller authenticated call context used to authorize sources and transfer policy
     * @return stage completing with the authorized {@link RetrievalPlan}, or failing with {@link HarnessException}
     */
    CompletionStage<RetrievalPlan> plan(QuerySpec query, CallContext caller);

    /**
     * Executes the initial retrieval page for an authorized {@code plan}.
     *
     * @param plan previously authorized retrieval plan
     * @param caller authenticated call context revalidated prior to search and disclosure
     * @return stage completing with the first {@link RetrievalPage}, or failing with {@link HarnessException}
     */
    CompletionStage<RetrievalPage> retrieve(RetrievalPlan plan, CallContext caller);

    /**
     * Fetches a subsequent retrieval page using a continuation cursor previously issued by this service.
     *
     * @param plan the originating retrieval plan
     * @param after continuation cursor issued by a prior page from this service
     * @param caller authenticated call context revalidated prior to disclosure
     * @return stage completing with the next {@link RetrievalPage}, or failing with {@link HarnessException}
     */
    CompletionStage<RetrievalPage> next(RetrievalPlan plan, Cursor after, CallContext caller);

    /**
     * Authorizes and fuses terminal retrieval pages from multiple named streams using reciprocal rank fusion.
     *
     * @param plan retrieval plan carrying original scope, authorized sources, and {@code topK}
     * @param streams map from unique stream names to their terminal {@link RetrievalPage} results
     * @param caller authenticated call context revalidated before and after fusion
     * @return stage completing with the merged {@link RetrievalPage}, or failing with {@link HarnessException}
     */
    CompletionStage<RetrievalPage> merge(RetrievalPlan plan, Map<String, RetrievalPage> streams, CallContext caller);

    /**
     * Reranks hits in {@code page} according to an authorized {@link RankingPolicy}.
     *
     * @param page candidate retrieval page to rerank
     * @param policy ranking policy specifying strategy version, optional reranker model, and output {@code topK}
     * @param caller authenticated call context authorizing the ranking strategy and any model metering
     * @return stage completing with the reranked {@link RetrievalPage}, or failing with {@link HarnessException}
     */
    CompletionStage<RetrievalPage> rerank(RetrievalPage page, RankingPolicy policy, CallContext caller);

    /**
     * Produces a verified immutable {@link Citation} for an authorized retrieval {@link Hit}.
     *
     * @param hit the authorized hit to cite
     * @param caller authenticated call context revalidated before emitting the citation
     * @return stage completing with the grounded {@link Citation}, or failing with {@link HarnessException}
     */
    CompletionStage<Citation> cite(Hit hit, CallContext caller);
}
