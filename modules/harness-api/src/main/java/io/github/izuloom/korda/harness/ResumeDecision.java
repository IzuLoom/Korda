package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Result of an explicit run resumption request via {@link Runs#resume(ResumeRequest, CallContext)}.
 *
 * <p>Reports whether resumption succeeded, is unsupported, requires effect reconciliation, or
 * encountered an optimistic concurrency conflict, along with the observed run revision.
 *
 * @param status outcome classification of the resume attempt
 * @param revision nonnegative run revision observed or committed
 * @param reason optional non-blank safe diagnostic explanation when resumption does not proceed
 */
public record ResumeDecision(ResumeStatus status, long revision, Optional<String> reason) {
    /**
     * Validates non-null {@code status}, nonnegative {@code revision}, and non-blank {@code reason} when present.
     *
     * @throws NullPointerException if {@code status} or {@code reason} is null
     * @throws IllegalArgumentException if {@code revision} is negative or {@code reason} is present and blank
     */
    public ResumeDecision {
        Validation.requireNonNull(status, "status");
        Validation.requireNonNegative(revision, "revision");
        Validation.requireOptional(reason, "reason");
        reason.ifPresent(r -> Validation.requireNonBlank(r, "reason"));
    }
}
