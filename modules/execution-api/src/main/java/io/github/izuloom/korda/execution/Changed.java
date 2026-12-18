package io.github.izuloom.korda.execution;

import java.util.Objects;

/**
 * Event detail announcing a committed durable {@link Phase} transition from the same journal
 * transaction as the updated snapshot.
 *
 * @param phase newly committed durable execution phase
 */
public record Changed(Phase phase) implements Detail {
    /**
     * Validates that {@code phase} is non-null.
     *
     * @throws NullPointerException if {@code phase} is null
     */
    public Changed {
        Objects.requireNonNull(phase, "phase");
    }

    /**
     * Renders this phase change detail in redacted form.
     *
     * @return {@code "Changed[redacted]"}
     */
    @Override
    public final String toString() {
        return "Changed[redacted]";
    }
}
