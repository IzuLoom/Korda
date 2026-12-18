package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Privileged keyset page returned from one bounded pending-job or due-outbox scan sweep.
 *
 * @param <T> element type carried by this page
 * @param values immutable list of non-null values in strictly increasing ordinal order
 * @param next optional nonempty unpadded base64url continuation token (absent whenever {@code values} is empty)
 */
public record JournalPage<T>(List<T> values, Optional<String> next) {
    /**
     * Validates non-null values, nonempty base64url continuation when present, and absent
     * continuation when {@code values} is empty, defensively copying {@code values}.
     *
     * @throws NullPointerException if {@code values}, {@code next}, or any element is null
     * @throws IllegalArgumentException if {@code next} is malformed or present on an empty page
     */
    public JournalPage {
        Objects.requireNonNull(values, "values");
        Objects.requireNonNull(next, "next");
        List<T> copy = new ArrayList<>(values.size());
        for (T element : values) {
            copy.add(Objects.requireNonNull(element, "page element"));
        }
        values = List.copyOf(copy);
        if (next.isPresent()) {
            if (values.isEmpty()) {
                throw new IllegalArgumentException("empty page must have absent next continuation");
            }
            Validation.requireBase64Url(next.get(), "next", false);
        }
    }

    /**
     * Renders this journal page in redacted form.
     *
     * @return {@code "JournalPage[redacted]"}
     */
    @Override
    public final String toString() {
        return "JournalPage[redacted]";
    }
}
