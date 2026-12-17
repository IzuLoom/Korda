package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Asynchronous execution handler invoked strictly after durable intent and grant consumption.
 *
 * <p>A handler receives only a capability-limited {@link ToolContext} and cannot obtain host credentials
 * or synthesize approval grants. Recovery never re-invokes a handler for an unresolved intent.
 *
 * @param <I> decoded tool input type
 * @param <O> structured tool output type
 */
public interface ToolHandler<I, O> {
    /**
     * Executes the authorized tool call within the bounds of {@code call.deadline()} and {@code context}.
     *
     * @param call immutable validated tool call carrying decoded input and canonical digest
     * @param context capability-limited execution context
     * @return stage completing with a bounded {@link ToolResult}, or failing with {@link HarnessException}
     */
    CompletionStage<ToolResult<O>> invoke(ToolCall<I> call, ToolContext context);
}
