package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * Safe structured domain failure descriptor carried by {@link HarnessException} and run events.
 *
 * <p>Codes are stable uppercase ASCII identifiers defined by HNS-01 and USG-01; unknown codes are
 * preserved verbatim with {@code retryable} defaulting to {@code false}. Problem details must never
 * contain raw user content or secrets.
 *
 * @param code stable uppercase ASCII problem code
 * @param message non-blank human-safe diagnostic summary
 * @param retryable whether the caller may safely retry the failed operation
 * @param retryAfter optional positive backoff delay before retrying
 * @param traceId non-blank correlation trace identifier
 * @param details immutable map of safe diagnostic metadata entries
 */
public record Problem(
        String code,
        String message,
        boolean retryable,
        Optional<Duration> retryAfter,
        String traceId,
        Map<String, String> details) {
    /**
     * Validates all components, ensures any present {@code retryAfter} is positive, and defensively copies {@code details}.
     *
     * @throws NullPointerException if any required component or map key/value is null
     * @throws IllegalArgumentException if {@code code} is not a valid uppercase code, {@code message} or {@code traceId}
     *         is blank, {@code retryAfter} is non-positive, or {@code details} contains blank keys or invalid UTF-8
     */
    public Problem {
        Validation.requireCode(code, "code");
        Validation.requireNonBlank(message, "message");
        Validation.requireOptional(retryAfter, "retryAfter");
        retryAfter.ifPresent(d -> Validation.requirePositiveDuration(d, "retryAfter"));
        Validation.requireNonBlank(traceId, "traceId");
        details = Validation.copyStringMap(details, "details");
    }
}
