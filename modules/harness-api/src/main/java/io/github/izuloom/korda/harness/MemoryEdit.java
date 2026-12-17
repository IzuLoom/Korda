package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Compare-and-set edit request replacing the content of an existing memory entry.
 *
 * @param id the memory identifier to update
 * @param expectedRevision the expected nonnegative revision for optimistic concurrency
 * @param replacement the validated replacement memory draft
 */
public record MemoryEdit(
        MemoryId id,
        long expectedRevision,
        MemoryDraft replacement) {

    /** Validates non-null fields and nonnegative expected revision synchronously. */
    public MemoryEdit {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
        Validation.requireNonNull(replacement, "replacement");
    }
}
