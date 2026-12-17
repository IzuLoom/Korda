package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Capability-limited execution context supplied to {@link ToolPreparation} and {@link ToolHandler}.
 *
 * <p>Handlers cannot obtain host credentials or synthesize grants through this context. Exposed ports
 * ({@link #retrieval()}, {@link #artifacts()}) recheck the attenuated authenticated scope and reject
 * any attempted caller substitution.
 */
public interface ToolContext {
    /**
     * Returns a scoped, attenuated {@link Retrieval} view bound to this tool invocation.
     *
     * @return scoped retrieval capability
     */
    Retrieval retrieval();

    /**
     * Returns a scoped, attenuated {@link Artifacts} view bound to this tool invocation.
     *
     * @return scoped artifacts capability
     */
    Artifacts artifacts();

    /**
     * Returns the attenuated authenticated {@link CallContext} authorized for this tool call.
     *
     * @return attenuated caller context
     */
    CallContext caller();

    /**
     * Reports whether cancellation has been requested for this tool call or its enclosing run.
     *
     * @return {@code true} if cancellation has been requested, {@code false} otherwise
     */
    boolean cancelled();

    /**
     * Returns a completion stage that resolves once when cancellation is requested.
     *
     * @return one-shot cancellation signal stage
     */
    CompletionStage<Void> cancellation();

    /**
     * Emits a best-effort monotonically increasing safe progress update; never serves as an execution receipt.
     *
     * @param sequence nonnegative increasing progress sequence number
     * @param safeMessage non-blank redacted safe status message
     */
    void progress(long sequence, String safeMessage);
}
