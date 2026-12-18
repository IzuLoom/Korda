package io.github.izuloom.korda.sandbox;

/**
 * One requested or normalized sandbox policy requirement on a specific {@link Feature}.
 *
 * <p>The {@code value} is validated against the canonical grammar for {@code feature}. Setting
 * {@code required} to {@code false} requests observation only and never weakens mandatory baseline
 * isolation guarantees.
 *
 * @param feature policy axis
 * @param value canonical feature value
 * @param required {@code true} for a hard admission requirement; {@code false} for an optional request
 */
public record Requirement(Feature feature, String value, boolean required) {

    /**
     * Validates non-null fields and canonical feature value syntax.
     *
     * @throws NullPointerException if {@code feature} or {@code value} is null
     * @throws IllegalArgumentException if {@code value} violates the canonical grammar for {@code feature}
     */
    public Requirement {
        SandboxValidation.requireFeatureValue(feature, value);
    }

    /**
     * Renders this requirement in redacted form.
     *
     * @return {@code "Requirement[redacted]"}
     */
    @Override
    public final String toString() {
        return "Requirement[redacted]";
    }
}
