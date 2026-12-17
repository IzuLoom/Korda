package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Pure request-scoped context capacity prediction produced by {@link BudgetCalculator}.
 *
 * <p>Capacity applies exclusively to the pinned {@code requestDigest} and is completely independent
 * of historical session or run usage totals.</p>
 *
 * @param modelRef pinned target model reference
 * @param branchHead branch head bound to the context snapshot
 * @param inputLimit documented input token limit for the model
 * @param outputLimit documented output token limit for the model
 * @param combinedLimit documented combined input-plus-output window limit, never inferred
 * @param reservedOutput nonnegative output token reservation
 * @param safetyMargin nonnegative safety margin tokens withheld from input capacity
 * @param preparedInput measured or estimated input token count for this request
 * @param lastConfirmedPrompt optional prior confirmed prompt for diagnostic comparison
 * @param remainingInput computed remaining input capacity, or {@code UNKNOWN} when indeterminate
 * @param overflow computed overflow above admissible budget, or {@code UNKNOWN} when indeterminate
 * @param components immutable ordered list of context components
 * @param requestDigest canonical digest of the prepared request
 * @param snapshotTime UTC timestamp of the capacity snapshot
 * @param confidence precision level of the computed budget
 */
public record ContextBudget(
        ModelRef modelRef,
        Head branchHead,
        Count inputLimit,
        Count outputLimit,
        Count combinedLimit,
        long reservedOutput,
        long safetyMargin,
        Count preparedInput,
        Optional<ConfirmedPrompt> lastConfirmedPrompt,
        Count remainingInput,
        Count overflow,
        List<ContextComponent> components,
        String requestDigest,
        Instant snapshotTime,
        Confidence confidence) {
    /** Validates non-null components, nonnegative reserves, and defensively copies {@code components}. */
    public ContextBudget {
        Validation.requireNonNull(modelRef, "modelRef");
        Validation.requireNonNull(branchHead, "branchHead");
        Validation.requireNonNull(inputLimit, "inputLimit");
        Validation.requireNonNull(outputLimit, "outputLimit");
        Validation.requireNonNull(combinedLimit, "combinedLimit");
        Validation.requireNonNegative(reservedOutput, "reservedOutput");
        Validation.requireNonNegative(safetyMargin, "safetyMargin");
        Validation.requireNonNull(preparedInput, "preparedInput");
        Validation.requireOptional(lastConfirmedPrompt, "lastConfirmedPrompt");
        Validation.requireNonNull(remainingInput, "remainingInput");
        Validation.requireNonNull(overflow, "overflow");
        components = Validation.copyList(components, "components");
        Validation.requireNonBlank(requestDigest, "requestDigest");
        Validation.requireNonNull(snapshotTime, "snapshotTime");
        Validation.requireNonNull(confidence, "confidence");
    }
}
