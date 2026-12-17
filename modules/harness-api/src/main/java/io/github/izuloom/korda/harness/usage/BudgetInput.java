package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Pure input specification for {@link BudgetCalculator#calculate(BudgetInput)}.
 *
 * @param modelRef pinned model reference
 * @param branchHead branch head associated with the request
 * @param inputLimit documented input limit count
 * @param outputLimit documented output limit count
 * @param combinedLimit documented combined input-plus-output limit count
 * @param sharedWindowRequired whether the provider requires combined window evidence for exact admission
 * @param reservedOutput output tokens reserved for model generation
 * @param safetyMargin safety margin tokens withheld from available input capacity
 * @param preparedInput measured or estimated token count of the prepared request
 * @param lastConfirmedPrompt optional prior confirmed prompt for diagnostic comparison
 * @param components immutable list of context components
 * @param requestDigest canonical digest of the prepared request being evaluated
 * @param measuredDigest canonical digest of the request that produced {@code preparedInput}
 * @param snapshotTime UTC timestamp of the budget evaluation
 * @param hardLimit whether missing official bounds or inexact measurements must fail admission
 */
public record BudgetInput(
        ModelRef modelRef,
        Head branchHead,
        Count inputLimit,
        Count outputLimit,
        Count combinedLimit,
        boolean sharedWindowRequired,
        long reservedOutput,
        long safetyMargin,
        Count preparedInput,
        Optional<ConfirmedPrompt> lastConfirmedPrompt,
        List<ContextComponent> components,
        String requestDigest,
        String measuredDigest,
        Instant snapshotTime,
        boolean hardLimit) {
    /** Validates non-null components, non-blank digests, and defensively copies {@code components}. */
    public BudgetInput {
        Validation.requireNonNull(modelRef, "modelRef");
        Validation.requireNonNull(branchHead, "branchHead");
        Validation.requireNonNull(inputLimit, "inputLimit");
        Validation.requireNonNull(outputLimit, "outputLimit");
        Validation.requireNonNull(combinedLimit, "combinedLimit");
        Validation.requireNonNull(preparedInput, "preparedInput");
        Validation.requireOptional(lastConfirmedPrompt, "lastConfirmedPrompt");
        components = Validation.copyList(components, "components");
        Validation.requireNonBlank(requestDigest, "requestDigest");
        Validation.requireNonBlank(measuredDigest, "measuredDigest");
        Validation.requireNonNull(snapshotTime, "snapshotTime");
    }
}
