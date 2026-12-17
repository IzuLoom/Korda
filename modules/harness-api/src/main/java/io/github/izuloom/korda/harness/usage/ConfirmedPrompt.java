package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;

/**
 * Last provider-confirmed prompt token count retained for capacity diagnostics.
 *
 * @param model pinned model reference for the confirmed prompt
 * @param requestDigest canonical digest of the confirmed request
 * @param tokens confirmed prompt token count
 * @param confirmedAt UTC timestamp when the prompt count was confirmed
 */
public record ConfirmedPrompt(
        ModelRef model,
        String requestDigest,
        Count tokens,
        Instant confirmedAt) {
    /** Validates non-null components and non-blank request digest. */
    public ConfirmedPrompt {
        Validation.requireNonNull(model, "model");
        Validation.requireNonBlank(requestDigest, "requestDigest");
        Validation.requireNonNull(tokens, "tokens");
        Validation.requireNonNull(confirmedAt, "confirmedAt");
    }
}
