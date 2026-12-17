package io.github.izuloom.korda.harness.internal.usage;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Problem;
import java.util.Map;
import java.util.Optional;

/**
 * Factory for safe {@link Problem} descriptors and {@link HarnessException} failures in the usage engine.
 */
public final class UsageProblems {
    private static final String DEFAULT_TRACE_ID = "usage";

    /** Prevents instantiation of this static utility class. */
    private UsageProblems() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Builds a non-retryable {@link Problem} without caller trace context.
     *
     * @param code uppercase ASCII problem code
     * @param message safe diagnostic message without raw user content
     * @return immutable {@link Problem}
     */
    public static Problem problem(String code, String message) {
        return new Problem(code, message, false, Optional.empty(), DEFAULT_TRACE_ID, Map.of());
    }

    /**
     * Builds a {@link Problem} with explicit retryability and detail map.
     *
     * @param code uppercase ASCII problem code
     * @param message safe diagnostic message without raw user content
     * @param retryable whether a read-only or safe retry is permitted
     * @param caller optional caller context providing trace ID
     * @param details allowlisted diagnostic metadata
     * @return immutable {@link Problem}
     */
    public static Problem problem(
            String code,
            String message,
            boolean retryable,
            CallContext caller,
            Map<String, String> details) {
        String traceId = (caller != null) ? caller.traceId() : DEFAULT_TRACE_ID;
        return new Problem(code, message, retryable, Optional.empty(), traceId, details);
    }

    /**
     * Builds a non-retryable {@link HarnessException} without caller trace context.
     *
     * @param code uppercase ASCII problem code
     * @param message safe diagnostic message without raw user content
     * @return new {@link HarnessException}
     */
    public static HarnessException exception(String code, String message) {
        return new HarnessException(problem(code, message));
    }

    /**
     * Builds a non-retryable {@link HarnessException} bound to {@code caller}'s trace ID.
     *
     * @param code uppercase ASCII problem code
     * @param message safe diagnostic message without raw user content
     * @param caller optional caller context
     * @return new {@link HarnessException}
     */
    public static HarnessException exception(String code, String message, CallContext caller) {
        return new HarnessException(problem(code, message, false, caller, Map.of()));
    }

    /**
     * Builds a {@link HarnessException} with explicit retryability, caller trace ID, and safe details.
     *
     * @param code uppercase ASCII problem code
     * @param message safe diagnostic message without raw user content
     * @param retryable whether the operation may safely be retried
     * @param caller optional caller context
     * @param details allowlisted diagnostic details
     * @return new {@link HarnessException}
     */
    public static HarnessException exception(
            String code,
            String message,
            boolean retryable,
            CallContext caller,
            Map<String, String> details) {
        return new HarnessException(problem(code, message, retryable, caller, details));
    }
}
