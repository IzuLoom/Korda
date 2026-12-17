package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Case-sensitive durable identifier for a composed, truncated, or compacted {@link ContextSnapshot}.
 *
 * <p>Valid values consist of 1 to 128 ASCII letters, digits, underscores, or hyphens. Generated
 * identifiers carry at least 128 random bits.
 *
 * @param value validated ASCII identifier string
 */
public record SnapshotId(String value) {
    /**
     * Validates that {@code value} conforms to the HNS-01 domain identifier grammar.
     *
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is empty, longer than 128 characters, or contains invalid characters
     */
    public SnapshotId {
        Validation.requireId(value, "value");
    }
}
