package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Stable, deterministic identifier for a physical usage fact or logical blind-spot gap.
 *
 * @param value case-sensitive ASCII identifier (1 to 128 characters, typically lowercase SHA-256 hex)
 */
public record UsageFactId(String value) {
    /** Validates that the fact identifier is a non-null ASCII identifier. */
    public UsageFactId {
        Validation.requireId(value, "value");
    }
}
