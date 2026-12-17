package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Case-sensitive domain identifier for a logical model call within a run.
 *
 * @param value the identifier string (1 to 128 ASCII letters, digits, underscore, or hyphen)
 */
public record ModelCallId(String value) {

    /** Validates that the identifier matches the domain ID grammar. */
    public ModelCallId {
        Validation.requireId(value, "value");
    }
}
