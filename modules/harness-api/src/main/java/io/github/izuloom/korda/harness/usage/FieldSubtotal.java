package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Aggregated scalar subtotal for one token vector dimension with participation and problem metadata.
 *
 * <p>Checked 64-bit arithmetic overflow leaves {@code value} empty and populates {@code problem}
 * with {@code ARITHMETIC_OVERFLOW} without corrupting sibling fields.</p>
 *
 * @param value optional nonnegative sum of known participants; empty if unavailable or overflowed
 * @param known nonnegative count of participants contributing a known value (including explicit zero)
 * @param missing nonnegative count of applicable participants with unknown or conflicting values
 * @param inapplicable nonnegative count of participants for which this field was not applicable
 * @param problem optional problem descriptor such as {@code ARITHMETIC_OVERFLOW}
 */
public record FieldSubtotal(
        OptionalLong value,
        long known,
        long missing,
        long inapplicable,
        Optional<Problem> problem) {
    /** Validates nonnegative counters, optional nonnegative value, and non-null problem optional. */
    public FieldSubtotal {
        Validation.requireOptionalLong(value, "value");
        if (value.isPresent()) {
            Validation.requireNonNegative(value.getAsLong(), "value");
        }
        Validation.requireNonNegative(known, "known");
        Validation.requireNonNegative(missing, "missing");
        Validation.requireNonNegative(inapplicable, "inapplicable");
        Validation.requireOptional(problem, "problem");
    }
}
