package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable page of authorized manifests ordered by unsigned ASCII endpoint tuple, paired with
 * exactly one opaque continuation cursor or terminal watch cursor.
 *
 * @param entries 0..100 authorized manifests sorted strictly ascending by endpoint identity
 * @param next opaque pagination cursor for intermediate pages, absent on the terminal page
 * @param watchCursor opaque watch cursor on the terminal page bound to the snapshot cut, absent on
 *     intermediate pages
 */
public record CatalogPage(List<Manifest> entries, Optional<String> next, Optional<String> watchCursor) {
    /**
     * Snapshots entries immutably, verifies sorted endpoint order and limit ceiling, and requires
     * exactly one valid opaque cursor.
     *
     * @throws NullPointerException if any component or list element is null
     * @throws IllegalArgumentException if entries exceed 100, are unsorted or duplicate an
     *     endpoint, or cursor presence/syntax is invalid
     */
    public CatalogPage {
        Objects.requireNonNull(entries, "entries");
        Objects.requireNonNull(next, "next");
        Objects.requireNonNull(watchCursor, "watchCursor");
        entries = List.copyOf(entries);
        if (entries.size() > FieldLimits.MAX_CATALOG_PAGE_LIMIT) {
            throw new IllegalArgumentException("CatalogPage entries must not exceed 100");
        }
        Endpoint previous = null;
        for (Manifest manifest : entries) {
            Endpoint current = manifest.instance();
            if (previous != null && FieldLimits.compareEndpoints(previous, current) >= 0) {
                throw new IllegalArgumentException("CatalogPage entries must be strictly ordered by endpoint");
            }
            previous = current;
        }
        if (next.isPresent() == watchCursor.isPresent()) {
            throw new IllegalArgumentException("CatalogPage must carry exactly one of next or watchCursor");
        }
        next.ifPresent(token -> FieldLimits.requirePlainId(token, "next"));
        watchCursor.ifPresent(token -> FieldLimits.requirePlainId(token, "watchCursor"));
    }

    /**
     * Returns a sanitized type-name representation omitting manifest entries and opaque cursors.
     *
     * @return {@code "CatalogPage"}
     */
    @Override
    public final String toString() {
        return "CatalogPage";
    }
}
