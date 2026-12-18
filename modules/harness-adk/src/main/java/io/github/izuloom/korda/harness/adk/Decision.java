package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import io.github.izuloom.korda.harness.Problem;
import java.time.Instant;
import java.util.Optional;

/**
 * Immutable policy authorization decision returned by {@link PolicyService}.
 *
 * <p>An allowance ({@code allowed == true}) must omit {@code denial}; a denial
 * ({@code allowed == false}) must supply a safe structured {@link Problem} in {@code denial}.
 * Callers verify that {@code grantRevision} matches the active {@link Scope#grantRevision()} and
 * that {@code expiresAt} has not passed before performing the gated action.</p>
 *
 * @param allowed {@code true} only when the action is explicitly permitted
 * @param policyDigest non-blank immutable digest identifying the evaluated policy version
 * @param grantRevision nonnegative caller grant revision bound to this decision
 * @param expiresAt UTC expiration timestamp after which this decision must not be honored
 * @param denial optional safe {@link Problem} required when {@code allowed} is {@code false} and
 *     forbidden when {@code allowed} is {@code true}
 */
public record Decision(
        boolean allowed,
        String policyDigest,
        long grantRevision,
        Instant expiresAt,
        Optional<Problem> denial) {

    /**
     * Validates decision fields and enforces consistency between {@code allowed} and {@code denial}.
     *
     * @throws NullPointerException if any reference component is null
     * @throws IllegalArgumentException if {@code policyDigest} is blank, {@code grantRevision} is
     *     negative, or {@code allowed} contradicts {@code denial.isPresent()}
     */
    public Decision {
        AdkChecks.requireNonBlank(policyDigest, "policyDigest");
        AdkChecks.requireNonNegative(grantRevision, "grantRevision");
        AdkChecks.requireNonNull(expiresAt, "expiresAt");
        AdkChecks.requireOptional(denial, "denial");
        if (allowed && denial.isPresent()) {
            throw new IllegalArgumentException("Allowed Decision must not carry a denial Problem");
        }
        if (!allowed && denial.isEmpty()) {
            throw new IllegalArgumentException("Denied Decision must carry a safe denial Problem");
        }
    }
}
