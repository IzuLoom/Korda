package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Individual context item contributing to a prepared request snapshot and its capacity budget.
 *
 * @param kind non-blank component kind (for example system, history, tool, attachment, or overhead)
 * @param refId non-blank stable reference identifier for the component
 * @param estimatedTokens estimated or measured token count for this component
 * @param modality non-blank content modality label
 * @param included whether this component is included in the prepared request
 * @param truncation optional truncation description when content was trimmed
 * @param sourceVersion non-blank version or digest of the source content
 * @param measurementMethod non-blank label describing how tokens were estimated or measured
 * @param cacheCoverage optional reference indicating cache coverage without duplicating tokens
 */
public record ContextComponent(
        String kind,
        String refId,
        Count estimatedTokens,
        String modality,
        boolean included,
        Optional<String> truncation,
        String sourceVersion,
        String measurementMethod,
        Optional<String> cacheCoverage) {
    /** Validates non-null and non-blank component metadata. */
    public ContextComponent {
        Validation.requireNonBlank(kind, "kind");
        Validation.requireNonBlank(refId, "refId");
        Validation.requireNonNull(estimatedTokens, "estimatedTokens");
        Validation.requireNonBlank(modality, "modality");
        Validation.requireOptional(truncation, "truncation");
        if (truncation.isPresent()) {
            Validation.requireNonBlank(truncation.get(), "truncation");
        }
        Validation.requireNonBlank(sourceVersion, "sourceVersion");
        Validation.requireNonBlank(measurementMethod, "measurementMethod");
        Validation.requireOptional(cacheCoverage, "cacheCoverage");
        if (cacheCoverage.isPresent()) {
            Validation.requireNonBlank(cacheCoverage.get(), "cacheCoverage");
        }
    }
}
