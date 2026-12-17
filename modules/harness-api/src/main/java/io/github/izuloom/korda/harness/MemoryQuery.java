package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Scoped search query over stored memories with cursor pagination and bounded page size.
 *
 * <p>The raw {@code query} string is redacted by {@link #toString()} to avoid leaking user content
 * in diagnostics.</p>
 *
 * @param scope the target memory scope
 * @param query UTF-8 search query string
 * @param cursor the pagination cursor, or empty cursor for the first page
 * @param limit maximum number of items to return, in the inclusive range {@code [1, 200]}
 */
public record MemoryQuery(
        MemoryScope scope,
        String query,
        Cursor cursor,
        int limit) {

    /** Validates scope, UTF-8 query text, cursor, and page limit bounds synchronously. */
    public MemoryQuery {
        Validation.requireNonNull(scope, "scope");
        Validation.requireUtf8(query, "query");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireRange(limit, 1, 200, "limit");
    }

    /**
     * Returns a redacted diagnostic representation that omits the raw search query text.
     *
     * @return a redacted string summary of this memory query
     */
    @Override
    public final String toString() {
        return "MemoryQuery[scope=" + scope
                + ", query=<redacted>"
                + ", cursor=" + cursor
                + ", limit=" + limit + "]";
    }
}
