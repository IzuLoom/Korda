package io.github.izuloom.korda.execution;

import java.util.concurrent.CompletionStage;

/**
 * Primary asynchronous execution service contract covering planning, approved submission,
 * inspection, read-only attachment, cancellation, and reconciliation.
 *
 * <p>Operational failures complete the returned {@link CompletionStage} exceptionally with
 * {@link ExecutionException}. Cancelling a returned stage never stops the underlying execution.
 */
public interface ExecutionService {
    /**
     * Evaluates and persists an execution specification decision or denial under {@code ctx}.
     *
     * @param spec validated execution specification
     * @param ctx trusted caller context
     * @return stage completing with the immutable {@link PlanDecision}
     */
    CompletionStage<PlanDecision> plan(ExecutionSpec spec, CallContext ctx);

    /**
     * Verifies a host-issued approval, atomically reserves an execution slot, and returns the
     * unique handle (or an observer-only handle for an authorized duplicate).
     *
     * @param plan approved plan issued by {@link ApprovalPort}
     * @param ctx trusted caller context
     * @return stage completing with the {@link ExecutionHandle}
     */
    CompletionStage<ExecutionHandle> submit(ApprovedPlan plan, CallContext ctx);

    /**
     * Returns an authorized atomic snapshot of the execution identified by {@code id}.
     *
     * @param id target execution identifier
     * @param ctx trusted caller context
     * @return stage completing with the latest {@link ExecutionSnapshot}
     */
    CompletionStage<ExecutionSnapshot> inspect(ExecutionId id, CallContext ctx);

    /**
     * Creates an observation-only handle for {@code id} with an immutable replay floor at
     * {@code after} and no standard input writer authority.
     *
     * @param id target execution identifier
     * @param after authorized replay floor cursor
     * @param ctx trusted caller context
     * @return stage completing with an observation-only {@link ExecutionHandle}
     */
    CompletionStage<ExecutionHandle> attach(ExecutionId id, Cursor after, CallContext ctx);

    /**
     * Durably records a cancellation request and returns its proven target status and revision.
     *
     * @param id target execution identifier
     * @param req cancellation reason and grace window
     * @param ctx trusted caller context
     * @return stage completing with the {@link CancelAck}
     */
    CompletionStage<CancelAck> cancel(ExecutionId id, CancelRequest req, CallContext ctx);

    /**
     * Rechecks target process, cleanup, and receipt evidence for {@code id} without ever launching
     * a replacement process.
     *
     * @param id target execution identifier
     * @param ctx trusted caller context
     * @return stage completing with the verified {@link Reconciliation}
     */
    CompletionStage<Reconciliation> reconcile(ExecutionId id, CallContext ctx);
}
