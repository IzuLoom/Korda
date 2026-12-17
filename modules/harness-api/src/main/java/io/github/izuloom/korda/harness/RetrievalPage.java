package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Immutable page of retrieved hits, per-source availability problems, and an optional continuation cursor.
 *
 * <p>Partial source failures are surfaced in {@code unavailable} without hiding authorized hits from
 * healthy sources.
 *
 * @param hits immutable ordered list of authorized retrieval hits
 * @param unavailable immutable map from unavailable source references to safe {@link Problem} diagnostics
 * @param next optional continuation cursor for fetching subsequent hits, empty when exhausted
 */
public record RetrievalPage(List<Hit> hits, Map<SourceRef, Problem> unavailable, Optional<Cursor> next) {
    /**
     * Defensively copies {@code hits} and {@code unavailable} and validates non-null {@code next}.
     *
     * @throws NullPointerException if {@code hits}, {@code unavailable}, {@code next}, or any element/entry is null
     */
    public RetrievalPage {
        hits = Validation.copyList(hits, "hits");
        unavailable = Validation.copyMap(unavailable, "unavailable");
        Validation.requireOptional(next, "next");
    }
}
