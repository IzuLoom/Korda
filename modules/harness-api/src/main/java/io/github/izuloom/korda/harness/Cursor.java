package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Opaque pagination or event-stream continuation cursor.
 *
 * <p>An empty string selects the initial authorized page or stream origin; otherwise the value must
 * be an unpadded base64url string of at most 512 bytes. A cursor never grants authorization.</p>
 *
 * @param value the empty origin sentinel or unpadded base64url token of at most 512 bytes
 */
public record Cursor(String value) {

    /** Validates that the cursor is empty or unpadded base64url within 512 bytes. */
    public Cursor {
        Validation.requireCursor(value);
    }
}
