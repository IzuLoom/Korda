package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Map;

/**
 * Immutable map of token vector field names to their aggregated {@link FieldSubtotal} values.
 *
 * @param fields immutable ordered map keyed by {@link TokenVector} scalar field names
 */
public record UsageTotals(Map<String, FieldSubtotal> fields) {
    /** Validates non-blank field names and defensively copies the field subtotal map. */
    public UsageTotals {
        fields = Validation.copyOrderedMap(fields, "fields");
        for (String key : fields.keySet()) {
            Validation.requireNonBlank(key, "fields key");
        }
    }
}
