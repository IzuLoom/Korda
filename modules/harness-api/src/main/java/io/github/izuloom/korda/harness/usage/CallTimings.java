package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * Observed UTC timestamps and nonnegative monotonic durations for a single physical attempt.
 *
 * <p>Explicit zero durations and an absent {@code firstVisibleText} timestamp are valid even on
 * confirmed calls.</p>
 *
 * @param submittedAt UTC timestamp when the attempt was submitted
 * @param requestStartedAt optional UTC timestamp when network request dispatch started
 * @param firstChunk optional UTC timestamp when the first response chunk arrived
 * @param firstVisibleText optional UTC timestamp when the first visible text token arrived
 * @param lastChunk optional UTC timestamp when the last response chunk arrived
 * @param finishedAt optional UTC timestamp when the attempt reached a terminal state
 * @param providerLatency optional nonnegative provider round-trip duration
 * @param queueTime nonnegative local queue wait duration
 * @param approvalTime nonnegative approval wait duration
 * @param toolWall nonnegative elapsed tool wall-clock duration
 * @param executionRefs immutable set of non-blank external execution reference identifiers
 */
public record CallTimings(
        Instant submittedAt,
        Optional<Instant> requestStartedAt,
        Optional<Instant> firstChunk,
        Optional<Instant> firstVisibleText,
        Optional<Instant> lastChunk,
        Optional<Instant> finishedAt,
        Optional<Duration> providerLatency,
        Duration queueTime,
        Duration approvalTime,
        Duration toolWall,
        Set<String> executionRefs) {
    /** Validates non-null timestamps, nonnegative durations, and defensively copies {@code executionRefs}. */
    public CallTimings {
        Validation.requireNonNull(submittedAt, "submittedAt");
        Validation.requireOptional(requestStartedAt, "requestStartedAt");
        Validation.requireOptional(firstChunk, "firstChunk");
        Validation.requireOptional(firstVisibleText, "firstVisibleText");
        Validation.requireOptional(lastChunk, "lastChunk");
        Validation.requireOptional(finishedAt, "finishedAt");
        Validation.requireOptional(providerLatency, "providerLatency");
        if (providerLatency.isPresent()) {
            Validation.requireNonNegativeDuration(providerLatency.get(), "providerLatency");
        }
        Validation.requireNonNegativeDuration(queueTime, "queueTime");
        Validation.requireNonNegativeDuration(approvalTime, "approvalTime");
        Validation.requireNonNegativeDuration(toolWall, "toolWall");
        executionRefs = Validation.copySet(executionRefs, "executionRefs");
        for (String ref : executionRefs) {
            Validation.requireNonBlank(ref, "executionRefs element");
        }
    }
}
