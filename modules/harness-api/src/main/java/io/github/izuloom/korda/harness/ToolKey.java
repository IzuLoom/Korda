package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Immutable composite key uniquely identifying a registered tool by local namespace, exact name, and version.
 *
 * @param namespace non-blank local tool namespace
 * @param name non-blank exact tool name within {@code namespace}
 * @param version non-blank exact tool version
 */
public record ToolKey(String namespace, String name, String version) {
    /**
     * Validates that {@code namespace}, {@code name}, and {@code version} are non-blank UTF-8 strings.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any component is blank or contains unpaired surrogates
     */
    public ToolKey {
        Validation.requireNonBlank(namespace, "namespace");
        Validation.requireNonBlank(name, "name");
        Validation.requireNonBlank(version, "version");
    }
}
