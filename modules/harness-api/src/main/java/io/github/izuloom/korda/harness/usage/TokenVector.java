package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Normalized token accounting vector for a single model attempt or correction.
 *
 * <p>Overlapping dimensions such as {@code cachedInput} and {@code byModality} are preserved
 * without double-counting, and {@code derivedTotal} is kept strictly separate from
 * {@code providerTotal}.</p>
 *
 * @param input total input token count including any cached subset
 * @param cachedInput cached subset of input tokens
 * @param uncachedInput derived uncached input tokens ({@code input - cachedInput}) when valid
 * @param candidateOutput total candidate output tokens across all candidates
 * @param reasoning provider-reported reasoning or thoughts token count
 * @param providerToolPrompt provider-reported tool-use prompt token count
 * @param providerTotal authoritative provider-reported total token count
 * @param derivedTotal derived sum of the four primary summands when {@code providerTotal} is absent
 * @param byModality nested map of dimension name to modality label to token count
 * @param trafficType optional provider traffic classification
 * @param firstHopPromptTokenCount optional nonnegative first-hop prompt token count
 * @param discrepancies immutable list of stable discrepancy codes observed during normalization
 */
public record TokenVector(
        Count input,
        Count cachedInput,
        Count uncachedInput,
        Count candidateOutput,
        Count reasoning,
        Count providerToolPrompt,
        Count providerTotal,
        Count derivedTotal,
        Map<String, Map<String, Count>> byModality,
        Optional<String> trafficType,
        OptionalLong firstHopPromptTokenCount,
        List<String> discrepancies) {
    /** Validates all counts, optional fields, and creates immutable defensive copies. */
    public TokenVector {
        Validation.requireNonNull(input, "input");
        Validation.requireNonNull(cachedInput, "cachedInput");
        Validation.requireNonNull(uncachedInput, "uncachedInput");
        Validation.requireNonNull(candidateOutput, "candidateOutput");
        Validation.requireNonNull(reasoning, "reasoning");
        Validation.requireNonNull(providerToolPrompt, "providerToolPrompt");
        Validation.requireNonNull(providerTotal, "providerTotal");
        Validation.requireNonNull(derivedTotal, "derivedTotal");
        byModality = Validation.copyNestedStringMap(byModality, "byModality");
        Validation.requireOptional(trafficType, "trafficType");
        if (trafficType.isPresent()) {
            Validation.requireNonBlank(trafficType.get(), "trafficType");
        }
        Validation.requireOptionalLong(firstHopPromptTokenCount, "firstHopPromptTokenCount");
        if (firstHopPromptTokenCount.isPresent()) {
            Validation.requireNonNegative(firstHopPromptTokenCount.getAsLong(), "firstHopPromptTokenCount");
        }
        discrepancies = Validation.copyList(discrepancies, "discrepancies");
        for (String code : discrepancies) {
            Validation.requireNonBlank(code, "discrepancies element");
        }
    }
}
