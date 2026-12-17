package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Composite primary key addressing a single row in a {@link RunStore} partition.
 *
 * <p>Scanner reads order rows deterministically by {@code (table, key)}.
 *
 * @param table logical store table containing the row
 * @param key non-blank UTF-8 row key within {@code table}
 */
public record RowKey(Table table, String key) {
    /**
     * Validates non-null {@code table} and non-blank {@code key}.
     *
     * @throws NullPointerException if {@code table} or {@code key} is null
     * @throws IllegalArgumentException if {@code key} is blank or contains unpaired surrogates
     */
    public RowKey {
        Validation.requireNonNull(table, "table");
        Validation.requireNonBlank(key, "key");
    }
}
