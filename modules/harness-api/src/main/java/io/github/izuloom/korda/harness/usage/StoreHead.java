package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Durable partition head state reported by {@link UsageStore#head(String)}.
 *
 * <p>Invariants: {@code schemaVersion >= 1} and {@code 0 <= acknowledged <= committed}.</p>
 *
 * @param schemaVersion positive storage schema version (version {@code 1} for USG-01)
 * @param durable whether the backing store provides crash-durable persistence
 * @param committed highest durably committed sequence watermark ({@code 0} when empty)
 * @param acknowledged highest contiguously acknowledged delivery watermark ({@code <= committed})
 */
public record StoreHead(
        int schemaVersion,
        boolean durable,
        long committed,
        long acknowledged) {
    /** Validates positive schema version and watermark ordering {@code 0 <= acknowledged <= committed}. */
    public StoreHead {
        Validation.requirePositive(schemaVersion, "schemaVersion");
        Validation.requireNonNegative(committed, "committed");
        Validation.requireNonNegative(acknowledged, "acknowledged");
        if (acknowledged > committed) {
            throw new IllegalArgumentException("acknowledged must not exceed committed");
        }
    }
}
