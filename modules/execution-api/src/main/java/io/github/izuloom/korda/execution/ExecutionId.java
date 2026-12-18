package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;

/**
 * Stable caller-assigned process-effect identifier scoped to one concrete target.
 *
 * <p>An execution ID is distinct from request, plan, and grant IDs; reusing a retired ID can never
 * authorize a second process start.
 *
 * @param value identifier string matching {@code [A-Za-z0-9_-]{1,128}}
 */
public record ExecutionId(String value) {
    /**
     * Validates the execution identifier grammar and length.
     *
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} violates the 1..128 ASCII identifier grammar
     */
    public ExecutionId {
        Validation.requireId(value, "value");
    }

    /**
     * Renders this execution identifier in redacted form.
     *
     * @return {@code "ExecutionId[redacted]"}
     */
    @Override
    public final String toString() {
        return "ExecutionId[redacted]";
    }
}
