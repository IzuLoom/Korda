package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Authorization and partitioning scope for memory entries.
 *
 * <p>The {@code subject} field is redacted by {@link #toString()}.</p>
 *
 * @param namespace non-blank tenancy or partition namespace
 * @param subject non-blank owning subject identifier
 * @param collection non-blank memory collection name
 */
public record MemoryScope(
        String namespace,
        String subject,
        String collection) {

    /** Validates non-blank namespace, subject, and collection synchronously. */
    public MemoryScope {
        Validation.requireNonBlank(namespace, "namespace");
        Validation.requireNonBlank(subject, "subject");
        Validation.requireNonBlank(collection, "collection");
    }

    /**
     * Returns a redacted diagnostic representation that omits the subject identifier.
     *
     * @return a redacted string summary of this memory scope
     */
    @Override
    public final String toString() {
        return "MemoryScope[namespace=" + namespace
                + ", subject=<redacted>"
                + ", collection=" + collection + "]";
    }
}
