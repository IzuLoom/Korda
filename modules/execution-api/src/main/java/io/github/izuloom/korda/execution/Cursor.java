package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;

/**
 * Opaque unpadded base64url position token scoping event replay to one subject, scope digest,
 * execution, sequence, retention epoch, and expiry.
 *
 * <p>An empty cursor starts at the original first event only while no history has been pruned.
 *
 * @param value unpadded base64url string of 0 to 512 characters
 */
public record Cursor(String value) {
    /**
     * Validates unpadded base64url syntax and the 512-character maximum length.
     *
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} exceeds 512 characters or contains non-base64url characters
     */
    public Cursor {
        Validation.requireBase64Url(value, "value", true);
    }

    /**
     * Renders this cursor in redacted form without exposing opaque token bytes.
     *
     * @return {@code "Cursor[redacted]"}
     */
    @Override
    public final String toString() {
        return "Cursor[redacted]";
    }
}
