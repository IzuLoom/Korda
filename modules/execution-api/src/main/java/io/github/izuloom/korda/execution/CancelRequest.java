package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Duration;

/**
 * Request to cancel an execution with a sanitized uppercase reason code and bounded cooperative
 * grace duration.
 *
 * @param reason uppercase reason code matching {@code [A-Z][A-Z0-9_]{0,63}}
 * @param grace cooperative grace duration in whole milliseconds ({@code 0..30000} ms)
 */
public record CancelRequest(String reason, Duration grace) {
    /**
     * Validates the reason code grammar and grace duration bounds ({@code 0..30000} ms).
     *
     * @throws NullPointerException if {@code reason} or {@code grace} is null
     * @throws IllegalArgumentException if {@code reason} or {@code grace} violates contract bounds
     */
    public CancelRequest {
        Validation.requireProblemCode(reason, "reason");
        Validation.requireDuration(grace, "grace", 0L, Validation.MAX_GRACE_MILLIS);
    }

    /**
     * Renders this cancellation request in redacted form.
     *
     * @return {@code "CancelRequest[redacted]"}
     */
    @Override
    public final String toString() {
        return "CancelRequest[redacted]";
    }
}
