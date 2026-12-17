package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;
import java.util.Optional;

/**
 * Immutable usage record for a single physical provider attempt.
 *
 * @param scope originating usage scope including session, run, and model call
 * @param modelCallId logical model call identifier owning this attempt
 * @param attemptId unique physical attempt identifier allocated prior to provider send
 * @param providerResponseId optional provider-assigned response identifier
 * @param operation provider operation category
 * @param purpose functional purpose attributed at invocation time
 * @param requestedModel model reference requested by the caller
 * @param resolvedModel optional concrete model version resolved by the provider
 * @param projectRef non-blank cloud project or account reference
 * @param location non-blank provider region or location
 * @param status execution lifecycle status, independent of count completeness
 * @param tokenVector normalized token accounting vector for this attempt
 * @param timings observed timestamps and monotonic durations
 * @param rawRef optional auditor-protected raw usage artifact reference
 * @param revision nonnegative fact revision ({@code 0} for provisional, {@code >= 1} for definitive)
 * @param coverage coverage classification of this attempt's usage evidence
 * @param reasons immutable list of non-blank diagnostic or coverage reason strings
 */
public record AttemptUsage(
        UsageScope scope,
        ModelCallId modelCallId,
        AttemptId attemptId,
        Optional<String> providerResponseId,
        Operation operation,
        Purpose purpose,
        ModelRef requestedModel,
        Optional<ModelRef> resolvedModel,
        String projectRef,
        String location,
        AttemptStatus status,
        TokenVector tokenVector,
        CallTimings timings,
        Optional<RawUsageRef> rawRef,
        long revision,
        Coverage coverage,
        List<String> reasons) {
    /** Validates non-null fields, nonnegative revision, non-blank strings, and copies {@code reasons}. */
    public AttemptUsage {
        Validation.requireNonNull(scope, "scope");
        Validation.requireNonNull(modelCallId, "modelCallId");
        Validation.requireNonNull(attemptId, "attemptId");
        Validation.requireOptional(providerResponseId, "providerResponseId");
        if (providerResponseId.isPresent()) {
            Validation.requireNonBlank(providerResponseId.get(), "providerResponseId");
        }
        Validation.requireNonNull(operation, "operation");
        Validation.requireNonNull(purpose, "purpose");
        Validation.requireNonNull(requestedModel, "requestedModel");
        Validation.requireOptional(resolvedModel, "resolvedModel");
        Validation.requireNonBlank(projectRef, "projectRef");
        Validation.requireNonBlank(location, "location");
        Validation.requireNonNull(status, "status");
        Validation.requireNonNull(tokenVector, "tokenVector");
        Validation.requireNonNull(timings, "timings");
        Validation.requireOptional(rawRef, "rawRef");
        Validation.requireNonNegative(revision, "revision");
        Validation.requireNonNull(coverage, "coverage");
        reasons = Validation.copyList(reasons, "reasons");
        for (String reason : reasons) {
            Validation.requireNonBlank(reason, "reasons element");
        }
    }
}
