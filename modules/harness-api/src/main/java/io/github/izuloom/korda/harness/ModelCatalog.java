package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Scoped service for discovering models, verifying model capabilities, and pinning branch model
 * selections between runs.
 *
 * <p>Mandatory operations require a fresh authoritative model check. Branch model selection is
 * owned by the coordinator and validated against history, tool capabilities, and cache compatibility.</p>
 */
public interface ModelCatalog {

    /**
     * Lists authorized model cards matching the supplied location and required-feature filter.
     *
     * @param filter the model filter specifying location, required features, and page limit
     * @param cursor the pagination cursor, or empty cursor for the first page
     * @param caller the authenticated caller context
     * @return a completion stage yielding a page of matching model cards
     */
    CompletionStage<Page<ModelCard>> list(ModelFilter filter, Cursor cursor, CallContext caller);

    /**
     * Describes a specific model version from the catalog.
     *
     * @param model the explicit model reference
     * @param caller the authenticated caller context
     * @return a completion stage yielding the model card
     */
    CompletionStage<ModelCard> describe(ModelRef model, CallContext caller);

    /**
     * Refreshes authoritative metadata and capability checks for a specific model version.
     *
     * @param model the explicit model reference
     * @param caller the authenticated caller context
     * @return a completion stage yielding the refreshed model card
     */
    CompletionStage<ModelCard> refresh(ModelRef model, CallContext caller);

    /**
     * Evaluates whether a model selection and its required features are supported for the caller.
     *
     * @param selection the model selection to verify
     * @param caller the authenticated caller context
     * @return a completion stage yielding the authoritative model check
     */
    CompletionStage<ModelCheck> check(ModelSelection selection, CallContext caller);

    /**
     * Pins a verified model selection onto a branch between runs using compare-and-set head checking.
     *
     * @param branch the branch identifier to update
     * @param selection the verified model selection
     * @param expectedHead the expected branch head for compare-and-set
     * @param caller the authenticated caller context
     * @return a completion stage yielding the updated branch head
     */
    CompletionStage<Head> select(BranchId branch, ModelSelection selection, Head expectedHead, CallContext caller);
}
