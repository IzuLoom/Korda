package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Objects;

/**
 * Policy authorization decision binding a {@link Verdict} to a policy version, expiry and opaque
 * host decision reference.
 *
 * @param verdict policy verdict ({@link Verdict#ALLOW}, {@link Verdict#DENY} or
 *     {@link Verdict#APPROVAL_REQUIRED})
 * @param policyVersion policy identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param expiresMs positive absolute UTC epoch expiry in milliseconds
 * @param decisionRef opaque decision identifier matching {@code [A-Za-z0-9_-]{1,128}}
 */
public record Decision(Verdict verdict, String policyVersion, long expiresMs, String decisionRef) {
    /**
     * Validates non-null verdict, identifier syntax and positive UTC expiry.
     *
     * @throws NullPointerException if {@code verdict}, {@code policyVersion} or {@code decisionRef}
     *     is null
     * @throws IllegalArgumentException if identifiers violate DEV-C01 syntax or
     *     {@code expiresMs <= 0}
     */
    public Decision {
        Objects.requireNonNull(verdict, "verdict");
        FieldLimits.requirePlainId(policyVersion, "policyVersion");
        FieldLimits.requirePositiveLong(expiresMs, "expiresMs");
        FieldLimits.requirePlainId(decisionRef, "decisionRef");
    }

    /**
     * Returns a sanitized type-name representation omitting policy and decision references.
     *
     * @return {@code "Decision"}
     */
    @Override
    public final String toString() {
        return "Decision";
    }
}
