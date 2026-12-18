package io.github.izuloom.korda.execution;

import java.util.Objects;

/**
 * Event detail carrying one immutable single-scope resource observation with provenance.
 *
 * @param sample validated resource observation
 */
public record Sampled(ResourceSample sample) implements Detail {
    /**
     * Validates that {@code sample} is non-null.
     *
     * @throws NullPointerException if {@code sample} is null
     */
    public Sampled {
        Objects.requireNonNull(sample, "sample");
    }

    /**
     * Renders this sampled resource detail in redacted form.
     *
     * @return {@code "Sampled[redacted]"}
     */
    @Override
    public final String toString() {
        return "Sampled[redacted]";
    }
}
