package io.github.izuloom.korda.device.internal;

import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Verdict;

import java.util.Objects;

/**
 * Pure DEV-C01 authorization, deadline attenuation, revocation fencing and downstream issuance
 * postcondition rules.
 */
public final class GrantRules {
    /** Maximum single-call budget from authenticated receipt under DEV-C01 (60 seconds). */
    public static final long MAX_CALL_BUDGET_MS = 60_000L;

    /** Prevents instantiation of this stateless rule utility. */
    private GrantRules() {}

    /**
     * Computes the effective attenuated UTC deadline bounded by the caller's deadline, 60-second
     * call budget from {@code nowMs}, principal validity, decision expiry and active lease expiry.
     *
     * @param nowMs current authoritative UTC epoch milliseconds
     * @param options invocation call options
     * @param principal verified invoking principal
     * @param decision policy authorization decision
     * @param lease active target ownership lease
     * @return effective UTC deadline in milliseconds, which may be {@code <= nowMs} if expired
     */
    public static long effectiveDeadlineMs(
            long nowMs, CallOptions options, Principal principal, Decision decision, Lease lease) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(decision, "decision");
        Objects.requireNonNull(lease, "lease");
        long budgetLimit = nowMs > Long.MAX_VALUE - MAX_CALL_BUDGET_MS
                ? Long.MAX_VALUE
                : nowMs + MAX_CALL_BUDGET_MS;
        long bound = Math.min(options.deadlineMs(), budgetLimit);
        bound = Math.min(bound, principal.validUntilMs());
        bound = Math.min(bound, decision.expiresMs());
        bound = Math.min(bound, lease.expiresMs());
        return bound;
    }

    /**
     * Computes the positive remaining call budget in milliseconds, or throws a sanitized
     * {@link DeviceException} if the effective deadline has already passed.
     *
     * @param nowMs current authoritative UTC epoch milliseconds
     * @param options invocation call options
     * @param principal verified invoking principal
     * @param decision policy authorization decision
     * @param lease active target ownership lease
     * @return strictly positive remaining milliseconds
     * @throws DeviceException with {@code DEADLINE_EXCEEDED} if remaining time is {@code <= 0}
     */
    public static long requireRemainingBudgetMs(
            long nowMs, CallOptions options, Principal principal, Decision decision, Lease lease) {
        long remaining = effectiveDeadlineMs(nowMs, options, principal, decision, lease) - nowMs;
        if (remaining <= 0L) {
            throw new DeviceException(new Problem(
                    "DEADLINE_EXCEEDED",
                    "Effective invocation deadline expired",
                    false,
                    0L,
                    options.traceId()));
        }
        return remaining;
    }

    /**
     * Verifies that the principal, revocation fence, lease, policy version and decision admit
     * execution at {@code nowMs}. Fails closed on any mismatch, expiry or non-{@link Verdict#ALLOW}
     * verdict.
     *
     * @param principal verified invoking principal
     * @param currentRevocationVersion current authoritative revocation fence for this principal
     * @param currentPolicyVersion current authoritative policy version
     * @param lease active owner lease
     * @param decision policy decision evaluated for this invocation
     * @param options invocation call options
     * @param nowMs current authoritative UTC epoch milliseconds
     * @throws DeviceException with {@code ACCESS_DENIED}, {@code APPROVAL_REQUIRED} or
     *     {@code DEADLINE_EXCEEDED} if admission is prohibited
     */
    public static void requireAdmissible(
            Principal principal,
            long currentRevocationVersion,
            String currentPolicyVersion,
            Lease lease,
            Decision decision,
            CallOptions options,
            long nowMs) {
        Objects.requireNonNull(principal, "principal");
        FieldLimits.requirePlainId(currentPolicyVersion, "currentPolicyVersion");
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(decision, "decision");
        Objects.requireNonNull(options, "options");
        String traceId = options.traceId();
        if (principal.revocationVersion() < currentRevocationVersion) {
            throw new DeviceException(new Problem(
                    "ACCESS_DENIED", "Principal revocation version is stale", false, 0L, traceId));
        }
        if (nowMs >= principal.validUntilMs()) {
            throw new DeviceException(new Problem(
                    "ACCESS_DENIED", "Principal credential expired", false, 0L, traceId));
        }
        if (nowMs >= lease.expiresMs()) {
            throw new DeviceException(new Problem(
                    "OFFLINE", "Target lease expired", true, FieldLimits.DEFAULT_RETRY_AFTER_MS, traceId));
        }
        if (!currentPolicyVersion.equals(decision.policyVersion())) {
            throw new DeviceException(new Problem(
                    "ACCESS_DENIED", "Decision policy version is stale", false, 0L, traceId));
        }
        if (nowMs >= decision.expiresMs()) {
            throw new DeviceException(new Problem(
                    "ACCESS_DENIED", "Authorization decision expired", false, 0L, traceId));
        }
        if (decision.verdict() == Verdict.APPROVAL_REQUIRED) {
            throw new DeviceException(new Problem(
                    "APPROVAL_REQUIRED", "Explicit approval required before execution", false, 0L, traceId));
        }
        if (decision.verdict() != Verdict.ALLOW) {
            throw new DeviceException(new Problem(
                    "ACCESS_DENIED", "Policy denied invocation", false, 0L, traceId));
        }
        requireRemainingBudgetMs(nowMs, options, principal, decision, lease);
    }

    /**
     * Validates downstream {@link CallOptions} postconditions for {@link DeviceAuthorizer#issueDownstream}.
     *
     * <p>Requires the requested distinct {@code downstreamRequestId}, preserved idempotency key and
     * trace ID, a distinct fresh grant reference and no deadline extension past the effective bound.
     *
     * @param original upstream dispatch
     * @param downstream emitted downstream call options
     * @param expectedDownstreamRequestId owner-generated downstream attempt identifier
     * @param maxDeadlineMs maximum permitted UTC deadline ceiling
     * @throws IllegalArgumentException if any downstream attenuation postcondition is violated
     */
    public static void verifyDownstreamPostconditions(
            Dispatch original,
            CallOptions downstream,
            String expectedDownstreamRequestId,
            long maxDeadlineMs) {
        Objects.requireNonNull(original, "original");
        Objects.requireNonNull(downstream, "downstream");
        FieldLimits.requirePlainId(expectedDownstreamRequestId, "expectedDownstreamRequestId");
        CallOptions upstream = original.options();
        if (expectedDownstreamRequestId.equals(upstream.requestId())) {
            throw new IllegalArgumentException("Downstream requestId must differ from upstream requestId");
        }
        if (!expectedDownstreamRequestId.equals(downstream.requestId())) {
            throw new IllegalArgumentException("Downstream options must carry the requested downstreamRequestId");
        }
        if (!upstream.idempotencyKey().equals(downstream.idempotencyKey())) {
            throw new IllegalArgumentException("Downstream options must preserve idempotencyKey");
        }
        if (!upstream.traceId().equals(downstream.traceId())) {
            throw new IllegalArgumentException("Downstream options must preserve traceId");
        }
        if (upstream.grantRef().equals(downstream.grantRef())) {
            throw new IllegalArgumentException("Downstream options must carry a fresh attenuated grantRef");
        }
        if (downstream.deadlineMs() > maxDeadlineMs) {
            throw new IllegalArgumentException("Downstream deadline must not widen effective deadline");
        }
    }
}
