package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;
import java.util.Set;

/**
 * Filter criteria and page limit for listing authorized sessions via {@link Sessions#list(SessionFilter, Cursor, CallContext)}.
 *
 * <p>Page {@code limit} is bounded to {@code [1, 200]}. Access filtering is applied prior to pagination.
 *
 * @param app optional non-blank application identifier filter
 * @param states immutable set of session lifecycle states to include (empty selects implementation default)
 * @param limit maximum number of sessions per page, within {@code [1, 200]}
 */
public record SessionFilter(Optional<String> app, Set<SessionState> states, int limit) {
    /**
     * Validates non-null components, non-blank {@code app} when present, {@code limit} in {@code [1, 200]},
     * and defensively copies {@code states}.
     *
     * @throws NullPointerException if {@code app}, {@code states}, or any element of {@code states} is null
     * @throws IllegalArgumentException if {@code app} is present and blank or {@code limit} is outside {@code [1, 200]}
     */
    public SessionFilter {
        Validation.requireOptional(app, "app");
        app.ifPresent(a -> Validation.requireNonBlank(a, "app"));
        states = Validation.copySet(states, "states");
        Validation.requireRange(limit, 1, 200, "limit");
    }
}
