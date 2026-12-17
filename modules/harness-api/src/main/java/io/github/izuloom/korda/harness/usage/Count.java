package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Immutable token or capacity quantity paired with its epistemic state and provenance.
 *
 * <p>{@link CountState#UNKNOWN} and {@link CountState#NOT_APPLICABLE} forbid a numeric value and
 * require a non-blank explanatory reason. All other states require a nonnegative numeric value,
 * preserving explicit zero.</p>
 *
 * @param value optional nonnegative quantity; absent only for {@code UNKNOWN} and {@code NOT_APPLICABLE}
 * @param state epistemic classification of the quantity
 * @param source non-blank identifier of the measurement or derivation source
 * @param asOf UTC timestamp when the count was observed or derived
 * @param reason optional explanatory reason; required and non-blank for {@code UNKNOWN} and {@code NOT_APPLICABLE}
 */
public record Count(
        OptionalLong value,
        CountState state,
        String source,
        Instant asOf,
        Optional<String> reason) {
    /** Validates non-null components and state-dependent value and reason invariants. */
    public Count {
        Validation.requireOptionalLong(value, "value");
        Validation.requireNonNull(state, "state");
        Validation.requireNonBlank(source, "source");
        Validation.requireNonNull(asOf, "asOf");
        Validation.requireOptional(reason, "reason");
        if (reason.isPresent()) {
            Validation.requireNonBlank(reason.get(), "reason");
        }
        if (state == CountState.UNKNOWN || state == CountState.NOT_APPLICABLE) {
            if (value.isPresent()) {
                throw new IllegalArgumentException("Count with state " + state + " must not have a value");
            }
            if (reason.isEmpty()) {
                throw new IllegalArgumentException("Count with state " + state + " requires a reason");
            }
        } else {
            if (value.isEmpty()) {
                throw new IllegalArgumentException("Count with state " + state + " requires a value");
            }
            Validation.requireNonNegative(value.getAsLong(), "value");
        }
    }
}
