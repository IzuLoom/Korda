package io.github.izuloom.korda.execution;

import java.util.Objects;

/**
 * Event detail carrying a sanitized typed operational failure without changing process state on its
 * own.
 *
 * @param problem sanitized operational failure descriptor
 */
public record Fault(Problem problem) implements Detail {
    /**
     * Validates that {@code problem} is non-null.
     *
     * @throws NullPointerException if {@code problem} is null
     */
    public Fault {
        Objects.requireNonNull(problem, "problem");
    }

    /**
     * Renders this fault detail in redacted form.
     *
     * @return {@code "Fault[redacted]"}
     */
    @Override
    public final String toString() {
        return "Fault[redacted]";
    }
}
