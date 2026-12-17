package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Duration;

/**
 * Immutable creation parameters for a new harness session via {@link Sessions#create(SessionSpec, CallContext)}.
 *
 * <p>Retention is host-supplied and must be strictly positive.
 *
 * @param app non-blank application identifier
 * @param title non-blank initial session title
 * @param retention positive host-supplied retention duration
 */
public record SessionSpec(String app, String title, Duration retention) {
    /**
     * Validates non-blank {@code app} and {@code title}, and positive {@code retention}.
     *
     * @throws NullPointerException if {@code app}, {@code title}, or {@code retention} is null
     * @throws IllegalArgumentException if {@code app} or {@code title} is blank, or {@code retention} is zero or negative
     */
    public SessionSpec {
        Validation.requireNonBlank(app, "app");
        Validation.requireNonBlank(title, "title");
        Validation.requirePositiveDuration(retention, "retention");
    }
}
