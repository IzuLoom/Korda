package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.usage.ContextBudget;
import java.util.concurrent.CompletionStage;

/**
 * Scoped service for previewing, composing, counting, truncating, compacting, and inspecting
 * immutable request context snapshots.
 *
 * <p>Previews are local and never executable as run inputs; Cloud counting and compaction are
 * authorized and metered independently.</p>
 */
public interface ContextService {

    /**
     * Composes a non-executable local preview snapshot for inspection and estimation.
     *
     * @param query the context query specifying inputs and policy
     * @param caller the authenticated caller context
     * @return a completion stage yielding the preview context snapshot
     */
    CompletionStage<ContextSnapshot> preview(ContextQuery query, CallContext caller);

    /**
     * Composes and stores an executable context snapshot bound to the caller's current grants.
     *
     * @param query the context query specifying inputs and policy
     * @param caller the authenticated caller context
     * @return a completion stage yielding the composed context snapshot
     */
    CompletionStage<ContextSnapshot> compose(ContextQuery query, CallContext caller);

    /**
     * Measures the token budget of an existing context snapshot.
     *
     * @param id the context snapshot identifier
     * @param caller the authenticated caller context
     * @return a completion stage yielding the measured context budget
     */
    CompletionStage<ContextBudget> count(SnapshotId id, CallContext caller);

    /**
     * Produces a truncated context snapshot by dropping lowest-priority optional material according
     * to the supplied policy.
     *
     * @param id the source context snapshot identifier
     * @param policy the policy governing truncation limits
     * @param caller the authenticated caller context
     * @return a completion stage yielding the truncated context snapshot
     */
    CompletionStage<ContextSnapshot> truncate(SnapshotId id, ContextPolicy policy, CallContext caller);

    /**
     * Compacts a context snapshot through the configured driver and recounts its budget.
     *
     * @param id the source context snapshot identifier
     * @param policy the policy governing compaction
     * @param caller the authenticated caller context
     * @return a completion stage yielding the compacted context snapshot
     */
    CompletionStage<ContextSnapshot> compact(SnapshotId id, ContextPolicy policy, CallContext caller);

    /**
     * Retrieves an existing context snapshot after reauthorizing the caller.
     *
     * @param id the context snapshot identifier
     * @param caller the authenticated caller context
     * @return a completion stage yielding the context snapshot
     */
    CompletionStage<ContextSnapshot> inspect(SnapshotId id, CallContext caller);
}
