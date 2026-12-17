package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;

/**
 * Opaque workspace lease lookup token rendered as 64 lowercase hexadecimal digits.
 *
 * <p>Lease identifiers are freshly generated at the target during acquisition. Possession of a
 * {@code LeaseId} alone confers no authority.
 *
 * @param value 64 lowercase hexadecimal digits
 */
public record LeaseId(String value) {
    /**
     * Validates that {@code value} is exactly 64 lowercase hexadecimal digits.
     *
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is not 64 lowercase hex characters
     */
    public LeaseId {
        SegmentRules.requireHex64(value, "value");
    }

    /**
     * Renders this lease identifier in redacted form without leaking the token value.
     *
     * @return {@code "LeaseId[redacted]"}
     */
    @Override
    public final String toString() {
        return "LeaseId[redacted]";
    }
}
