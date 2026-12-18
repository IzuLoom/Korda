package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.workspace.WorkspaceLease;
import java.util.concurrent.CompletionStage;

/**
 * Backend process launch and recovery SPI implemented by concrete execution runners outside this
 * API module.
 *
 * <p>Operations are fenced by a target-scoped {@code intentId}. {@link #recover(String)} must never
 * create a new process.
 */
public interface ExecutionBackend {
    /**
     * Returns the constant {@link ExecutionMode} supported by this backend.
     *
     * @return fixed {@link ExecutionMode}
     */
    ExecutionMode mode();

    /**
     * Launches a single process after durable intent publication under {@code intentId}.
     *
     * @param spec immutable approved execution specification
     * @param lease live workspace lease bound to {@code spec.workspace()}
     * @param intentId durable target-scoped launch intent identifier
     * @param ctx live authorized call context
     * @return stage completing with the live {@link Running} process handle
     */
    CompletionStage<Running> start(
            ExecutionSpec spec, WorkspaceLease lease, String intentId, CallContext ctx);

    /**
     * Inspects or safely reattaches to an already created process identified by {@code intentId}
     * without ever launching a new process.
     *
     * @param intentId durable target-scoped launch intent identifier
     * @return stage completing with the verified {@link Recovery} evidence
     */
    CompletionStage<Recovery> recover(String intentId);
}
