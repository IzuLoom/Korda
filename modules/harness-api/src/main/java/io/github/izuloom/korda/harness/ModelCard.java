package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.OptionalLong;

/**
 * Model capability and token-window descriptor returned by {@link ModelCatalog}.
 *
 * <p>Absent limits remain empty rather than guessed; combined window limits are reported separately
 * from input and output limits.</p>
 *
 * @param model the explicit model reference
 * @param inputLimit optional positive maximum input token limit
 * @param outputLimit optional positive maximum output token limit
 * @param combinedLimit optional positive combined input-plus-output token limit
 * @param check the authoritative model capability check accompanying this card
 */
public record ModelCard(
        ModelRef model,
        OptionalLong inputLimit,
        OptionalLong outputLimit,
        OptionalLong combinedLimit,
        ModelCheck check) {

    /** Validates non-null components and positive optional token limits synchronously. */
    public ModelCard {
        Validation.requireNonNull(model, "model");
        Validation.requireOptionalLong(inputLimit, "inputLimit");
        if (inputLimit.isPresent()) {
            Validation.requirePositive(inputLimit.getAsLong(), "inputLimit");
        }
        Validation.requireOptionalLong(outputLimit, "outputLimit");
        if (outputLimit.isPresent()) {
            Validation.requirePositive(outputLimit.getAsLong(), "outputLimit");
        }
        Validation.requireOptionalLong(combinedLimit, "combinedLimit");
        if (combinedLimit.isPresent()) {
            Validation.requirePositive(combinedLimit.getAsLong(), "combinedLimit");
        }
        Validation.requireNonNull(check, "check");
    }
}
