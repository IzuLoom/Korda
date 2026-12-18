package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Sanitized structured operational failure descriptor carrying a stable uppercase code, safe
 * message, retryability metadata, trace identifier, and bounded details.
 *
 * <p>No credentials, raw host paths, argv values, or control characters may appear in a problem.
 *
 * @param code uppercase error code matching {@code [A-Z][A-Z0-9_]{0,63}}
 * @param message safe diagnostic message (1 to 512 UTF-8 bytes, no controls)
 * @param retryable whether bounded same-key retry is permitted
 * @param retryAfter optional retry hint (1 to 60000 ms, permitted only when {@code retryable} is true)
 * @param traceId correlation trace identifier
 * @param details immutable map of up to 16 safe detail entries
 */
public record Problem(
        String code,
        String message,
        boolean retryable,
        Optional<Duration> retryAfter,
        String traceId,
        Map<String, String> details) {
    /**
     * Validates code, message, retry hint consistency, trace identifier, and details map.
     *
     * @throws NullPointerException if any component or map key/value is null
     * @throws IllegalArgumentException if any bound, grammar, or retry hint invariant is violated
     */
    public Problem {
        Validation.requireProblemCode(code, "code");
        Validation.requireBoundedText(message, "message", 1, Validation.MAX_PROBLEM_MESSAGE_BYTES);
        Objects.requireNonNull(retryAfter, "retryAfter");
        if (retryAfter.isPresent()) {
            if (!retryable) {
                throw new IllegalArgumentException("retryAfter requires retryable=true");
            }
            Validation.requireDuration(
                    retryAfter.get(), "retryAfter", Validation.MIN_DURATION_MILLIS, Validation.MAX_RETRY_AFTER_MILLIS);
        }
        Validation.requireId(traceId, "traceId");
        details = Validation.validateAndCopyProblemDetails(details);
    }

    /**
     * Renders this problem in redacted form without exposing message or detail values.
     *
     * @return {@code "Problem[redacted]"}
     */
    @Override
    public final String toString() {
        return "Problem[redacted]";
    }
}
