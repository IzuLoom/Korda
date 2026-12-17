package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Immutable model generation parameters validated for finite bounds and strict UTF-8 configuration.
 *
 * @param temperature optional finite nonnegative sampling temperature
 * @param topP optional finite nucleus sampling probability in {@code (0, 1]}
 * @param maxOutputTokens positive upper bound on generated output tokens
 * @param thinkingConfigJson optional non-blank JSON configuration for model thinking
 * @param responseMimeType optional non-blank structured response MIME type
 * @param responseSchemaJson optional non-blank JSON schema constraining structured output
 * @param toolMode non-blank tool calling mode directive
 * @param safetySettings immutable map of safety category keys to threshold values
 */
public record GenerationOptions(
        OptionalDouble temperature,
        OptionalDouble topP,
        int maxOutputTokens,
        Optional<String> thinkingConfigJson,
        Optional<String> responseMimeType,
        Optional<String> responseSchemaJson,
        String toolMode,
        Map<String, String> safetySettings) {

    /** Validates numeric bounds, optional configuration strings, and copies safety settings. */
    public GenerationOptions {
        Validation.requireOptionalDouble(temperature, "temperature");
        if (temperature.isPresent()) {
            double temp = Validation.requireFinite(temperature.getAsDouble(), "temperature");
            if (temp < 0.0) {
                throw new IllegalArgumentException("temperature must be nonnegative");
            }
        }
        Validation.requireOptionalDouble(topP, "topP");
        if (topP.isPresent()) {
            double p = Validation.requireFinite(topP.getAsDouble(), "topP");
            if (p <= 0.0 || p > 1.0) {
                throw new IllegalArgumentException("topP must be in (0, 1]");
            }
        }
        Validation.requirePositive(maxOutputTokens, "maxOutputTokens");
        Validation.requireOptional(thinkingConfigJson, "thinkingConfigJson");
        thinkingConfigJson.ifPresent(v -> Validation.requireNonBlank(v, "thinkingConfigJson"));
        Validation.requireOptional(responseMimeType, "responseMimeType");
        responseMimeType.ifPresent(v -> Validation.requireNonBlank(v, "responseMimeType"));
        Validation.requireOptional(responseSchemaJson, "responseSchemaJson");
        responseSchemaJson.ifPresent(v -> Validation.requireNonBlank(v, "responseSchemaJson"));
        Validation.requireNonBlank(toolMode, "toolMode");
        safetySettings = Validation.copyStringMap(safetySettings, "safetySettings");
    }
}
