package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.AdmissionPolicy;
import io.github.izuloom.korda.execution.ApprovedPlan;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.ExecutionDigests;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionMode;
import io.github.izuloom.korda.execution.ExecutionSpec;
import io.github.izuloom.korda.execution.Phase;
import io.github.izuloom.korda.execution.PlanDecision;
import io.github.izuloom.korda.execution.RuntimeRow;
import java.time.Instant;
import java.util.Objects;

/**
 * Policy and authorization guard verifying operation permissions, mode matching, approval
 * integrity, and pre-intent queued reauthorization without reissuing or double-charging grants.
 */
public final class ApprovalChecks {
    /** Prevents instantiation of this stateless policy helper. */
    private ApprovalChecks() {}

    /**
     * Evaluates an execution specification against {@code policy} after verifying caller deadline
     * and backend trust mode.
     *
     * @param policy host admission policy
     * @param spec validated execution specification
     * @param ctx trusted caller context
     * @param backendMode fixed mode of the bound execution backend
     * @param now current UTC instant
     * @return immutable {@link PlanDecision}
     */
    public static PlanDecision evaluate(
            AdmissionPolicy policy,
            ExecutionSpec spec,
            CallContext ctx,
            ExecutionMode backendMode,
            Instant now) {
        checkDeadline(now, ctx);
        if (spec.mode() != backendMode) {
            throw Errors.of(
                    spec.mode() == ExecutionMode.SANDBOX_REQUIRED
                            ? "ISOLATION_UNAVAILABLE"
                            : "POLICY_REJECTED",
                    ctx.traceId());
        }
        PlanDecision decision = Objects.requireNonNull(
                policy.evaluate(spec, ctx), "policy.evaluate returned null");
        String expectedDigest = ExecutionDigests.spec(spec);
        if (!decision.specDigest().equals(expectedDigest)
                || !decision.workspace().equals(spec.workspace())) {
            throw Errors.of("POLICY_CHANGED", ctx.traceId());
        }
        return decision;
    }

    /**
     * Resolves {@code plan} through the trusted host {@code policy} without consuming the grant,
     * verifying spec digest, workspace binding, and backend trust mode.
     *
     * @param policy host admission policy
     * @param plan caller-presented approval
     * @param ctx trusted caller context
     * @param backendMode fixed mode of the bound execution backend
     * @param now current UTC instant
     * @return verified immutable {@link ExecutionSpec}
     */
    public static ExecutionSpec resolveForSubmit(
            AdmissionPolicy policy,
            ApprovedPlan plan,
            CallContext ctx,
            ExecutionMode backendMode,
            Instant now) {
        checkDeadline(now, ctx);
        ExecutionSpec spec = Objects.requireNonNull(
                policy.resolve(plan, ctx), "policy.resolve returned null");
        if (spec.mode() != backendMode) {
            throw Errors.of(
                    spec.mode() == ExecutionMode.SANDBOX_REQUIRED
                            ? "ISOLATION_UNAVAILABLE"
                            : "POLICY_REJECTED",
                    ctx.traceId());
        }
        String digest = ExecutionDigests.spec(spec);
        if (!digest.equals(plan.specDigest()) || !spec.workspace().equals(plan.workspace())) {
            throw Errors.of("IDEMPOTENCY_CONFLICT", ctx.traceId());
        }
        return spec;
    }

    /**
     * Reauthorizes a claimed pre-intent {@link Phase#QUEUED} row through {@code policy} without
     * charging another grant use, verifying queue/job deadlines and backend mode.
     *
     * @param policy host admission policy
     * @param claimed current fenced {@link Phase#QUEUED} runtime row
     * @param backendMode fixed mode of the bound execution backend
     * @param now current UTC instant
     * @return refreshed live {@link CallContext}
     */
    public static CallContext reauthorizeQueued(
            AdmissionPolicy policy,
            RuntimeRow claimed,
            ExecutionMode backendMode,
            Instant now) {
        Objects.requireNonNull(claimed, "claimed");
        if (claimed.snapshot().phase() != Phase.QUEUED) {
            throw Errors.of("STALE_DECISION", Errors.INTERNAL_TRACE);
        }
        if (claimed.spec().mode() != backendMode) {
            throw Errors.of("POLICY_REJECTED", Errors.INTERNAL_TRACE);
        }
        Instant queueExpiry = claimed.queuedAt().plusMillis(claimed.spec().queueTimeout().toMillis());
        if (!now.isBefore(queueExpiry) || !now.isBefore(claimed.jobDeadline())) {
            throw Errors.of("DEADLINE_EXCEEDED", Errors.INTERNAL_TRACE);
        }
        CallContext refreshed = Objects.requireNonNull(
                policy.reauthorizeQueued(claimed), "policy.reauthorizeQueued returned null");
        if (!now.isBefore(refreshed.deadline())) {
            throw Errors.of("APPROVAL_EXPIRED", refreshed.traceId());
        }
        return refreshed;
    }

    /**
     * Authorizes {@code operation} on {@code id} for {@code ctx} after checking call deadline.
     *
     * @param policy host admission policy
     * @param id target execution identifier
     * @param operation lower-camel Java method name
     * @param ctx trusted caller context
     * @param now current UTC instant
     */
    public static void require(
            AdmissionPolicy policy,
            ExecutionId id,
            String operation,
            CallContext ctx,
            Instant now) {
        checkDeadline(now, ctx);
        policy.require(id, operation, ctx);
    }

    /**
     * Checks that {@code ctx.deadline()} has not elapsed as of {@code now}.
     *
     * @param now current UTC instant
     * @param ctx caller context
     */
    public static void checkDeadline(Instant now, CallContext ctx) {
        if (now.isAfter(ctx.deadline())) {
            throw Errors.of("DEADLINE_EXCEEDED", ctx.traceId());
        }
    }
}
