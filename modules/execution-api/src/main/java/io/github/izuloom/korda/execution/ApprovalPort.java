package io.github.izuloom.korda.execution;

import java.util.concurrent.CompletionStage;

/**
 * Trusted policy port issuing authenticated {@link ApprovedPlan} grants strictly from stored
 * positive {@link PlanDecision} records.
 */
public interface ApprovalPort {
    /**
     * Issues or returns the live identical {@link ApprovedPlan} for a stored positive plan
     * decision under {@code ctx}, rejecting denials, expiries, and mismatches without side effects.
     *
     * @param planId stored positive plan identifier
     * @param ctx trusted caller context
     * @return stage completing with the host-issued {@link ApprovedPlan}
     */
    CompletionStage<ApprovedPlan> approve(String planId, CallContext ctx);
}
