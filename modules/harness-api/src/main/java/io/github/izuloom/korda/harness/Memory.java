package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;

/**
 * Committed versioned memory record.
 *
 * @param id the unique memory identifier
 * @param value the validated memory draft payload
 * @param version nonnegative monotonically increasing version number
 * @param updatedAt UTC instant when this version was committed
 */
public record Memory(
        MemoryId id,
        MemoryDraft value,
        long version,
        Instant updatedAt) {

    /** Validates non-null components and nonnegative version synchronously. */
    public Memory {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(value, "value");
        Validation.requireNonNegative(version, "version");
        Validation.requireNonNull(updatedAt, "updatedAt");
    }
}
