package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;
import java.util.Optional;

/**
 * Immutable page of authorized query results with an optional continuation cursor and snapshot sequence.
 *
 * <p>Pages hold at most 200 items, defensively copied on construction. An empty {@code next} cursor
 * indicates stream exhaustion. Access filtering is applied before the page limit is enforced.
 *
 * @param <T> the item type contained in the page
 * @param items immutable list of authorized items, at most 200 elements
 * @param next optional opaque continuation cursor for fetching the next page
 * @param snapshotSeq nonnegative store snapshot sequence at which this page was produced
 */
public record Page<T>(List<T> items, Optional<Cursor> next, long snapshotSeq) {
    /**
     * Validates non-null components, enforces the 200-item upper bound, and defensively copies {@code items}.
     *
     * @throws NullPointerException if {@code items}, any element of {@code items}, or {@code next} is null
     * @throws IllegalArgumentException if {@code items} exceeds 200 elements or {@code snapshotSeq} is negative
     */
    public Page {
        items = Validation.copyList(items, "items");
        if (items.size() > 200) {
            throw new IllegalArgumentException("items must contain at most 200 elements");
        }
        Validation.requireOptional(next, "next");
        Validation.requireNonNegative(snapshotSeq, "snapshotSeq");
    }
}
