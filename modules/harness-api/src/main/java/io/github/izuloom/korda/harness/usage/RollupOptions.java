package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Query options governing descendant inclusion, snapshot watermark, and half-open time filtering.
 *
 * <p>When both {@code from} and {@code to} are present, {@code to} must not precede {@code from};
 * filtering evaluates the half-open interval {@code [from, to)} against each attempt's original
 * {@link CallTimings#submittedAt()}.</p>
 *
 * @param includeChildren whether descendant runs are included via physical fact set union
 * @param asOfSeq optional nonnegative ledger sequence watermark; empty selects current committed head
 * @param from optional inclusive UTC lower bound on attempt submission time
 * @param to optional exclusive UTC upper bound on attempt submission time
 */
public record RollupOptions(
        boolean includeChildren,
        OptionalLong asOfSeq,
        Optional<Instant> from,
        Optional<Instant> to) {
    /** Validates non-null optionals, nonnegative watermark, and valid half-open time ordering. */
    public RollupOptions {
        Validation.requireOptionalLong(asOfSeq, "asOfSeq");
        if (asOfSeq.isPresent()) {
            Validation.requireNonNegative(asOfSeq.getAsLong(), "asOfSeq");
        }
        Validation.requireOptional(from, "from");
        Validation.requireOptional(to, "to");
        if (from.isPresent() && to.isPresent() && to.get().isBefore(from.get())) {
            throw new IllegalArgumentException("to must not be before from");
        }
    }
}
