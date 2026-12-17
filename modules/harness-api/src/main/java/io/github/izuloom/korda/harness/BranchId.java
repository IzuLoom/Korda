package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Case-sensitive domain identifier for a conversation branch within a session.
 *
 * @param value the identifier string (1 to 128 ASCII letters, digits, underscore, or hyphen)
 */
public record BranchId(String value) {

    /** Validates that the identifier matches the domain ID grammar. */
    public BranchId {
        Validation.requireId(value, "value");
    }
}
