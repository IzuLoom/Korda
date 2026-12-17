package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Consistent bounded row scan result returned by {@link RunStore#snapshot(StoreScope, Selector)}.
 *
 * <p>Rows are returned in deterministic {@code (table, key)} order as of {@code watermark}, together
 * with the authoritative {@code storeTime} governing lease expiration.
 *
 * @param watermark nonnegative commit watermark at which this snapshot was captured
 * @param rows immutable ordered list of rows matching the selector
 * @param nextKey optional non-blank key to pass as {@link Selector#afterKey()} for the next page
 * @param storeTime authoritative UTC store clock timestamp observed for this snapshot
 */
public record Snapshot(long watermark, List<Row> rows, Optional<String> nextKey, Instant storeTime) {
    /**
     * Validates nonnegative {@code watermark}, non-null components, non-blank {@code nextKey} when present,
     * and defensively copies {@code rows}.
     *
     * @throws NullPointerException if {@code rows}, any row element, {@code nextKey}, or {@code storeTime} is null
     * @throws IllegalArgumentException if {@code watermark} is negative or {@code nextKey} is present and blank
     */
    public Snapshot {
        Validation.requireNonNegative(watermark, "watermark");
        rows = Validation.copyList(rows, "rows");
        Validation.requireOptional(nextKey, "nextKey");
        nextKey.ifPresent(k -> Validation.requireNonBlank(k, "nextKey"));
        Validation.requireNonNull(storeTime, "storeTime");
    }
}
