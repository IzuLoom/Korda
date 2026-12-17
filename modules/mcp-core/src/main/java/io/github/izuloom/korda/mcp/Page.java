package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ValueChecks;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable ordered page of items returned by an MCP directory or listing operation.
 *
 * <p>Callers must supply immutable {@code T} values. Construction snapshots {@code items} into an
 * unmodifiable list and validates that any present continuation cursor is a non-empty opaque ASCII
 * token. An empty {@code next} cursor terminates traversal.
 *
 * @param <T> immutable item type carried by this page
 * @param items ordered non-null immutable items; may be empty
 * @param next optional non-empty opaque continuation cursor matching {@code [A-Za-z0-9_-]{1,128}}
 */
public record Page<T>(List<T> items, Optional<String> next) {

    /**
     * Snapshots {@code items} into an unmodifiable list and validates any present cursor token.
     *
     * @throws NullPointerException if {@code items}, any list element, or {@code next} is null
     * @throws IllegalArgumentException if a present cursor is empty or malformed
     */
    public Page {
        Objects.requireNonNull(items, "items");
        items = List.copyOf(items);
        Objects.requireNonNull(next, "next");
        if (next.isPresent()) {
            ValueChecks.requireOpaqueId(next.get(), "next");
        }
    }

    /**
     * Returns only the simple type name so page items and cursor tokens never leak in diagnostics.
     *
     * @return the constant string {@code "Page"}
     */
    @Override
    public final String toString() {
        return "Page";
    }
}
