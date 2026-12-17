package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Set;

/**
 * Immutable model selection binding an explicit {@link ModelRef}, {@link GenerationOptions}, and
 * required {@link ModelFeature} flags for a run or branch.
 *
 * @param model the explicit versioned model reference
 * @param options the validated generation options
 * @param required immutable set of model features required for execution
 */
public record ModelSelection(
        ModelRef model,
        GenerationOptions options,
        Set<ModelFeature> required) {

    /** Validates non-null components and defensively copies required features synchronously. */
    public ModelSelection {
        Validation.requireNonNull(model, "model");
        Validation.requireNonNull(options, "options");
        required = Validation.copySet(required, "required");
    }
}
