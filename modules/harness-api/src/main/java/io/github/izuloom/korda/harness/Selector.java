package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Bounded scan selector for {@link RunStore#snapshot(StoreScope, Selector)}.
 *
 * <p>Rows are scanned in deterministic {@code (table, key)} order matching {@code prefix}, strictly
 * after {@code afterKey} when present, at the requested commit {@code watermark}. Watermark {@code 0}
 * selects the store's latest committed watermark.
 *
 * @param table target store table to scan
 * @param prefix valid UTF-8 key prefix filter (may be empty to scan the entire table)
 * @param afterKey optional exclusive lower key bound for pagination
 * @param watermark nonnegative commit watermark ({@code 0} for latest committed state)
 * @param limit maximum number of rows to return, within {@code [1, 200]}
 */
public record Selector(Table table, String prefix, Optional<String> afterKey, long watermark, int limit) {
    /**
     * Validates non-null components, valid UTF-8 strings, nonnegative {@code watermark}, and {@code limit} in {@code [1, 200]}.
     *
     * @throws NullPointerException if {@code table}, {@code prefix}, or {@code afterKey} is null
     * @throws IllegalArgumentException if strings contain unpaired surrogates, {@code watermark} is negative,
     *         or {@code limit} is outside {@code [1, 200]}
     */
    public Selector {
        Validation.requireNonNull(table, "table");
        Validation.requireUtf8(prefix, "prefix");
        Validation.requireOptional(afterKey, "afterKey");
        afterKey.ifPresent(k -> Validation.requireUtf8(k, "afterKey"));
        Validation.requireNonNegative(watermark, "watermark");
        Validation.requireRange(limit, 1, 200, "limit");
    }
}
