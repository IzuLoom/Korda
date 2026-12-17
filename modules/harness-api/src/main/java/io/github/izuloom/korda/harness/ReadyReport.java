package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Map;
import java.util.Set;

/**
 * Startup readiness report produced when {@link Harness#start()} completes.
 *
 * <p>Summarizes the store durability mode, active capability names, any optional capabilities that
 * failed initialization, and the active store schema version.
 *
 * @param durability durability guarantee of the configured run store
 * @param enabled immutable set of non-blank capability names enabled for this harness instance
 * @param failed immutable map from non-blank capability names to safe startup {@link Problem} details
 * @param schemaVersion nonnegative store schema version observed at startup
 */
public record ReadyReport(
        Durability durability,
        Set<String> enabled,
        Map<String, Problem> failed,
        int schemaVersion) {
    /**
     * Validates non-null components, non-blank capability keys, nonnegative {@code schemaVersion}, and defensively copies collections.
     *
     * @throws NullPointerException if {@code durability}, {@code enabled}, {@code failed}, or any element/entry is null
     * @throws IllegalArgumentException if any capability name is blank or {@code schemaVersion} is negative
     */
    public ReadyReport {
        Validation.requireNonNull(durability, "durability");
        enabled = Validation.copySet(enabled, "enabled");
        for (String name : enabled) {
            Validation.requireNonBlank(name, "enabled element");
        }
        failed = Validation.copyMap(failed, "failed");
        for (String name : failed.keySet()) {
            Validation.requireNonBlank(name, "failed key");
        }
        Validation.requireNonNegative(schemaVersion, "schemaVersion");
    }
}
