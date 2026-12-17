package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Immutable trusted partition key isolating {@link RunStore} rows and event streams by tenant, subject, and application.
 *
 * <p>No store read or write may cross a {@code StoreScope} boundary.
 *
 * @param namespace non-blank tenant or isolation namespace
 * @param subject non-blank authenticated subject identifier
 * @param app non-blank application identifier
 */
public record StoreScope(String namespace, String subject, String app) {
    /**
     * Validates that {@code namespace}, {@code subject}, and {@code app} are non-blank UTF-8 strings.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any component is blank or contains unpaired surrogates
     */
    public StoreScope {
        Validation.requireNonBlank(namespace, "namespace");
        Validation.requireNonBlank(subject, "subject");
        Validation.requireNonBlank(app, "app");
    }
}
