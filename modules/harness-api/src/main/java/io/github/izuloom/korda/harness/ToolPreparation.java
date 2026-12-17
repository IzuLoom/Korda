package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Side-effect-free planner invoked prior to approval and dispatch for mutating or gated tools.
 *
 * <p>The planner runs without effect privileges: it may inspect capability evidence and persist an
 * immutable operation identity, but must never launch processes, write user files, or claim approval.
 *
 * @param <I> decoded tool input type
 */
public interface ToolPreparation<I> {
    /**
     * Produces a verified immutable {@link ToolProposal} binding plan, policy, inputs, ceilings, and safe diff.
     *
     * @param call validated tool call to plan without executing side effects
     * @param context capability-limited read-only execution context
     * @return stage completing with the bounded {@link ToolProposal}, or failing with {@link HarnessException}
     */
    CompletionStage<ToolProposal> prepare(ToolCall<I> call, ToolContext context);
}
