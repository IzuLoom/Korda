package io.github.izuloom.korda.execution;

/**
 * Synchronous trusted host policy port governing plan evaluation, approval resolution, queued
 * recovery reauthorization, and per-operation access checks.
 */
public interface AdmissionPolicy {
    /**
     * Evaluates and durably persists a plan decision or denial for {@code spec} under {@code ctx}.
     *
     * @param spec validated execution specification
     * @param ctx trusted caller context
     * @return immutable {@link PlanDecision}
     */
    PlanDecision evaluate(ExecutionSpec spec, CallContext ctx);

    /**
     * Verifies {@code plan} against the authoritative decision store without consuming the grant
     * and returns the exact bound {@link ExecutionSpec}.
     *
     * @param plan caller-presented approved plan
     * @param ctx trusted caller context
     * @return immutable stored {@link ExecutionSpec}
     */
    ExecutionSpec resolve(ApprovedPlan plan, CallContext ctx);

    /**
     * Reauthorizes a claimed pre-intent {@link Phase#QUEUED} row through the trusted host decision
     * store without charging another grant use, returning equal-or-narrower live authority.
     *
     * @param claimed current fenced {@link Phase#QUEUED} runtime row
     * @return refreshed live {@link CallContext} with unchanged replay identity
     */
    CallContext reauthorizeQueued(RuntimeRow claimed);

    /**
     * Authorizes {@code ctx} to perform {@code operation} (the lower-camel Java method name) on
     * execution {@code id} prior to any disclosure or state mutation.
     *
     * @param id target execution identifier
     * @param operation lower-camel Java method name being invoked
     * @param ctx trusted caller context
     */
    void require(ExecutionId id, String operation, CallContext ctx);
}
