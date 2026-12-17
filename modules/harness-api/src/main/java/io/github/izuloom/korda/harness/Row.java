package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Versioned immutable row persisted in a {@link RunStore}.
 *
 * <p>Row payloads are encoded as canonical UTF-8 JSON. An empty {@code canonicalJson} represents a
 * tombstone deletion marker. Payload text is redacted in {@link #toString()}.
 *
 * @param key composite table and string key uniquely identifying this row within a partition
 * @param revision nonnegative row revision; revision {@code 0} denotes an absent row
 * @param schemaVersion nonnegative wire schema version of the row payload
 * @param canonicalJson optional canonical UTF-8 JSON payload, or empty for a tombstone
 */
public record Row(RowKey key, long revision, int schemaVersion, Optional<String> canonicalJson) {
    /**
     * Validates non-null components, nonnegative {@code revision} and {@code schemaVersion}, and UTF-8 {@code canonicalJson}.
     *
     * @throws NullPointerException if {@code key} or {@code canonicalJson} is null
     * @throws IllegalArgumentException if {@code revision} or {@code schemaVersion} is negative,
     *         or if {@code canonicalJson} is present and contains unpaired surrogates
     */
    public Row {
        Validation.requireNonNull(key, "key");
        Validation.requireNonNegative(revision, "revision");
        Validation.requireNonNegative(schemaVersion, "schemaVersion");
        Validation.requireOptional(canonicalJson, "canonicalJson");
        canonicalJson.ifPresent(json -> Validation.requireUtf8(json, "canonicalJson"));
    }

    /**
     * Returns a diagnostic string with any canonical JSON payload redacted.
     *
     * @return safe string representation omitting raw row JSON
     */
    @Override
    public final String toString() {
        return "Row[key=" + key
                + ", revision=" + revision
                + ", schemaVersion=" + schemaVersion
                + ", canonicalJson=" + (canonicalJson.isPresent() ? "<redacted>" : "Optional.empty") + "]";
    }
}
