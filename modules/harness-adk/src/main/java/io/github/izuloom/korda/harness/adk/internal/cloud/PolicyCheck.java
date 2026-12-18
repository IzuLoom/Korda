package io.github.izuloom.korda.harness.adk.internal.cloud;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.adk.Action;
import io.github.izuloom.korda.harness.adk.Decision;
import io.github.izuloom.korda.harness.adk.InputDigest;
import io.github.izuloom.korda.harness.adk.PolicyService;
import io.github.izuloom.korda.harness.adk.Scope;
import io.github.izuloom.korda.harness.adk.Target;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Fail-closed policy gate evaluator wrapping a borrowed {@link PolicyService}.
 *
 * <p>Validates that every returned {@link Decision} is non-null, explicitly allowed, bound to the
 * exact caller {@link Scope#grantRevision()}, and unexpired at evaluation completion. Exceptional
 * stages, null decisions, stale grant revisions, or expired decisions fail closed with
 * {@code DENIED}.</p>
 */
public final class PolicyCheck {
    private final PolicyService policy;
    private final String rootPolicyVersion;
    private final Clock clock;

    /**
     * Constructs a fail-closed policy evaluator.
     *
     * @param policy borrowed host policy service
     * @param rootPolicyVersion immutable root agent version used as policy version
     * @param clock UTC clock used to verify decision and caller deadlines
     */
    public PolicyCheck(PolicyService policy, String rootPolicyVersion, Clock clock) {
        this.policy = AdkChecks.requireNonNull(policy, "policy");
        this.rootPolicyVersion = AdkChecks.requireNonBlank(rootPolicyVersion, "rootPolicyVersion");
        this.clock = AdkChecks.requireNonNull(clock, "clock");
    }

    /** Converts an HNS {@link CallContext} into an ADK {@link Scope}. */
    public static Scope toScope(CallContext caller) {
        AdkChecks.requireNonNull(caller, "caller");
        return new Scope(
                caller.namespace(),
                caller.subject(),
                caller.scopes(),
                caller.grantRevision(),
                caller.deadline());
    }

    /** Returns the immutable root policy version bound to this evaluator. */
    public String policyVersion() {
        return rootPolicyVersion;
    }

    /**
     * Evaluates a local HNS {@link Action#AUTHORIZE} gate and returns {@code true} only on an
     * unexpired, revision-matched allowance.
     */
    public CompletionStage<Boolean> permitsLocal(String operation, String resourceDigest, CallContext caller) {
        Scope scope = toScope(caller);
        InputDigest digest = new InputDigest(resourceDigest, rootPolicyVersion, caller.requestId());
        Target target = new Target(
                operation,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Set.of());
        return evaluate(Action.AUTHORIZE, scope, digest, target)
                .handle((decision, err) -> err == null && decision != null && decision.allowed());
    }

    /**
     * Evaluates a required policy gate, failing closed with {@link HarnessException} when denied,
     * expired, mismatched in grant revision, or errored.
     */
    public CompletionStage<Decision> requireAllowed(
            Action action, Scope scope, InputDigest input, Target target, String traceId) {
        return evaluate(action, scope, input, target).thenCompose(decision -> {
            if (decision.allowed()) {
                return CompletableFuture.completedFuture(decision);
            }
            Problem denial = decision.denial().orElseGet(() ->
                    AdkChecks.failure("DENIED", "Policy denied " + action, false, traceId).problem());
            return CompletableFuture.failedFuture(new HarnessException(denial));
        });
    }

    /**
     * Evaluates {@link PolicyService#evaluate(Action, Scope, InputDigest, Target)} and enforces
     * deadline, grant-revision, and fail-closed normalization.
     */
    public CompletionStage<Decision> evaluate(Action action, Scope scope, InputDigest input, Target target) {
        AdkChecks.requireNonNull(action, "action");
        AdkChecks.requireNonNull(scope, "scope");
        AdkChecks.requireNonNull(input, "input");
        AdkChecks.requireNonNull(target, "target");
        Instant now = clock.instant();
        if (!scope.deadline().isAfter(now)) {
            return CompletableFuture.completedFuture(deniedDecision(scope, now, "DEADLINE", "Caller deadline expired"));
        }
        CompletionStage<Decision> stage;
        try {
            stage = policy.evaluate(action, scope, input, target);
        } catch (Throwable t) {
            return CompletableFuture.completedFuture(deniedDecision(scope, now, "DENIED", "Policy evaluation failed"));
        }
        if (stage == null) {
            return CompletableFuture.completedFuture(deniedDecision(scope, now, "DENIED", "Null policy stage"));
        }
        return stage.handle((decision, err) -> {
            Instant checkedAt = clock.instant();
            if (err != null || decision == null) {
                return deniedDecision(scope, checkedAt, "DENIED", "Policy evaluation error");
            }
            if (!decision.allowed()) {
                return decision;
            }
            if (decision.grantRevision() != scope.grantRevision()) {
                return deniedDecision(scope, checkedAt, "DENIED", "Policy decision grant revision mismatch");
            }
            if (!decision.expiresAt().isAfter(checkedAt)) {
                return deniedDecision(scope, checkedAt, "DENIED", "Policy decision expired");
            }
            if (!scope.deadline().isAfter(checkedAt)) {
                return deniedDecision(scope, checkedAt, "DEADLINE", "Caller deadline expired");
            }
            return decision;
        });
    }

    /** Constructs a synthetic fail-closed denial {@link Decision}. */
    private static Decision deniedDecision(Scope scope, Instant now, String code, String message) {
        Problem problem = AdkChecks.failure(code, message, false, AdkChecks.randomTraceId()).problem();
        return new Decision(false, "fail-closed", scope.grantRevision(), now, Optional.of(problem));
    }
}
