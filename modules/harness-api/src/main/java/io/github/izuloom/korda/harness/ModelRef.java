package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Explicit immutable reference to a publisher-qualified, version-pinned model.
 *
 * @param publisher non-blank model publisher identifier
 * @param name non-blank model name
 * @param version non-blank explicit model version string
 */
public record ModelRef(
        String publisher,
        String name,
        String version) {

    /** Validates non-blank publisher, name, and explicit version synchronously. */
    public ModelRef {
        Validation.requireNonBlank(publisher, "publisher");
        Validation.requireNonBlank(name, "name");
        Validation.requireNonBlank(version, "version");
    }
}
