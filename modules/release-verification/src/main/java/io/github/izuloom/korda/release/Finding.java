package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * One sanitized verification or gate discrepancy finding.
 *
 * <p>Uses a stable REL-1.1 discrepancy {@code code}, sanitized bounded {@code expected} and
 * {@code actual} facts, and an optional nonnegative logical operation {@code index} (absent for
 * matrix or infrastructure discrepancies). Arbitrary raw exception text must not be embedded.
 * Instances are immutable and thread-safe, with standard component-based {@code equals},
 * {@code hashCode}, and {@code toString}.
 *
 * @param code stable discrepancy code matching REL-1.1 identifier syntax
 * @param expected sanitized bounded expected fact
 * @param actual sanitized bounded actual fact
 * @param index optional nonnegative operation index (absent for non-operation findings)
 */
public record Finding(String code, String expected, String actual, OptionalLong index) {

    /**
     * Validates discrepancy code, bounded Unicode facts, and optional nonnegative index.
     *
     * @param code stable discrepancy code
     * @param expected sanitized expected fact
     * @param actual sanitized actual fact
     * @param index optional nonnegative operation index
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code code} is malformed, strings exceed 64 KiB UTF-8
     *     or contain invalid surrogates, or {@code index} is negative
     */
    public Finding {
        Validation.requireIdentifier(code, "code");
        Validation.requireBoundedUnicode(expected, "expected");
        Validation.requireBoundedUnicode(actual, "actual");
        Objects.requireNonNull(index, "index");
        if (index.isPresent() && index.getAsLong() < 0L) {
            throw new IllegalArgumentException("index must be nonnegative: " + index.getAsLong());
        }
    }
}
