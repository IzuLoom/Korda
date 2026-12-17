package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

/**
 * Verified caller identity scoped to a trusted tenant with UTC validity limit and revocation
 * fence version.
 *
 * @param tenant tenant identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param subject subject identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param validUntilMs positive UTC validity limit in milliseconds
 * @param revocationVersion nonnegative monotonic revocation fence version
 */
public record Principal(String tenant, String subject, long validUntilMs, long revocationVersion) {
    /**
     * Validates tenant and subject IDs, positive validity timestamp and nonnegative revocation
     * version.
     *
     * @throws NullPointerException if {@code tenant} or {@code subject} is null
     * @throws IllegalArgumentException if identifiers are invalid, {@code validUntilMs <= 0}, or
     *     {@code revocationVersion < 0}
     */
    public Principal {
        FieldLimits.requirePlainId(tenant, "tenant");
        FieldLimits.requirePlainId(subject, "subject");
        FieldLimits.requirePositiveLong(validUntilMs, "validUntilMs");
        FieldLimits.requireNonNegativeLong(revocationVersion, "revocationVersion");
    }

    /**
     * Returns a sanitized type-name representation omitting tenant and subject identities.
     *
     * @return {@code "Principal"}
     */
    @Override
    public final String toString() {
        return "Principal";
    }
}
