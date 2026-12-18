package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;

/**
 * Nonempty resource policy bound paired with an explicit enforcement requirement flag.
 *
 * <p>Dimension-specific grammar is validated when attached to a {@link ResourceRequest}.
 *
 * @param value nonempty opaque bound value (1 to 256 UTF-8 bytes, no controls)
 * @param required {@code true} if inability to enforce this bound must refuse execution
 */
public record Bound(String value, boolean required) {
    /**
     * Validates that {@code value} is a nonempty opaque token without control characters.
     *
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is empty, too long, or contains controls
     */
    public Bound {
        Validation.requireOpaqueToken(value, "value");
    }

    /**
     * Renders this bound in redacted form.
     *
     * @return {@code "Bound[redacted]"}
     */
    @Override
    public final String toString() {
        return "Bound[redacted]";
    }
}
