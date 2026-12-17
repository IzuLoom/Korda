package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Case-sensitive domain identifier for a physical model or execution attempt.
 *
 * @param value the identifier string (1 to 128 ASCII letters, digits, underscore, or hyphen)
 */
public record AttemptId(String value) {

    /** Validates that the identifier matches the domain ID grammar. */
    public AttemptId {
        Validation.requireId(value, "value");
    }
}
