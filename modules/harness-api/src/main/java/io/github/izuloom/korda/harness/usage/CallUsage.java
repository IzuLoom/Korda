package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;
import java.util.Optional;

/**
 * Aggregated usage view for a single logical model call across all its physical attempts.
 *
 * <p>The selected result does not replace or erase failed or retried attempts.</p>
 *
 * @param modelCallId logical model call identifier
 * @param runId originating run identifier
 * @param agentId non-blank originating agent identifier
 * @param purpose functional purpose attributed to the call
 * @param attempts immutable ordered list of physical attempt identifiers
 * @param selectedResult optional adopted physical attempt identifier
 * @param knownUsage confirmed scalar usage totals across physical attempts
 * @param missingAttempts nonnegative count of unresolved physical attempts lacking confirmation
 */
public record CallUsage(
        ModelCallId modelCallId,
        RunId runId,
        String agentId,
        Purpose purpose,
        List<AttemptId> attempts,
        Optional<AttemptId> selectedResult,
        UsageTotals knownUsage,
        long missingAttempts) {
    /** Validates non-null fields, non-blank agent ID, nonnegative missing attempts, and copies {@code attempts}. */
    public CallUsage {
        Validation.requireNonNull(modelCallId, "modelCallId");
        Validation.requireNonNull(runId, "runId");
        Validation.requireNonBlank(agentId, "agentId");
        Validation.requireNonNull(purpose, "purpose");
        attempts = Validation.copyList(attempts, "attempts");
        Validation.requireOptional(selectedResult, "selectedResult");
        Validation.requireNonNull(knownUsage, "knownUsage");
        Validation.requireNonNegative(missingAttempts, "missingAttempts");
    }
}
