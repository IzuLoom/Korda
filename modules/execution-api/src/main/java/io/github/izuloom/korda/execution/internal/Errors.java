package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.Problem;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;

/**
 * Internal factory helpers for constructing sanitized {@link io.github.izuloom.korda.execution.ExecutionException}
 * instances without leaking raw causes, paths, or caller payloads.
 */
public final class Errors {
    /** Default trace identifier used when no caller context is available. */
    public static final String INTERNAL_TRACE = "internal";

    /** Prevents instantiation of this stateless helper. */
    private Errors() {}

    /**
     * Builds a non-retryable sanitized {@link io.github.izuloom.korda.execution.ExecutionException}.
     *
     * @param code recognized execution error code
     * @param traceId validated trace identifier
     * @return sanitized execution exception
     */
    public static io.github.izuloom.korda.execution.ExecutionException of(String code, String traceId) {
        return io.github.izuloom.korda.execution.ExecutionException.of(
                new Problem(code, code, false, Optional.empty(), safeTrace(traceId), Map.of()));
    }

    /**
     * Builds a sanitized {@link io.github.izuloom.korda.execution.ExecutionException} with allowlisted
     * detail entries.
     *
     * @param code recognized execution error code
     * @param traceId validated trace identifier
     * @param details allowlisted details map
     * @return sanitized execution exception
     */
    public static io.github.izuloom.korda.execution.ExecutionException withDetails(
            String code, String traceId, Map<String, String> details) {
        return io.github.izuloom.korda.execution.ExecutionException.of(
                new Problem(code, code, false, Optional.empty(), safeTrace(traceId), details));
    }

    /**
     * Builds an {@code OUTPUT_GAP} exception carrying validated channel and offset details.
     *
     * @param channel affected output channel
     * @param offset requested byte offset
     * @param traceId validated trace identifier
     * @return sanitized {@code OUTPUT_GAP} exception
     */
    public static io.github.izuloom.korda.execution.ExecutionException outputGap(
            Channel channel, long offset, String traceId) {
        return withDetails(
                "OUTPUT_GAP",
                traceId,
                Map.of("channel", channel.name(), "offset", Long.toString(Math.max(0L, offset))));
    }

    /**
     * Builds a retryable {@code BUSY} exception with the supplied retry hint.
     *
     * @param traceId validated trace identifier
     * @param retryAfter bounded retry hint (1..60000 ms)
     * @return sanitized retryable {@code BUSY} exception
     */
    public static io.github.izuloom.korda.execution.ExecutionException busy(
            String traceId, Duration retryAfter) {
        return io.github.izuloom.korda.execution.ExecutionException.of(
                new Problem("BUSY", "BUSY", true, Optional.of(retryAfter), safeTrace(traceId), Map.of()));
    }

    /**
     * Builds a retryable {@code UNAVAILABLE} exception with an optional retry hint.
     *
     * @param traceId validated trace identifier
     * @param retryAfter optional bounded retry hint
     * @return sanitized retryable {@code UNAVAILABLE} exception
     */
    public static io.github.izuloom.korda.execution.ExecutionException unavailable(
            String traceId, Optional<Duration> retryAfter) {
        return io.github.izuloom.korda.execution.ExecutionException.of(
                new Problem("UNAVAILABLE", "UNAVAILABLE", true, retryAfter, safeTrace(traceId), Map.of()));
    }

    /**
     * Converts any thrown failure into a sanitized {@link io.github.izuloom.korda.execution.ExecutionException},
     * preserving an existing {@code ExecutionException} or mapping unexpected failures to
     * {@code fallbackCode}.
     *
     * @param error thrown error or wrapped completion failure
     * @param fallbackCode recognized fallback error code
     * @param traceId correlation trace identifier
     * @return sanitized execution exception
     */
    public static io.github.izuloom.korda.execution.ExecutionException sanitize(
            Throwable error, String fallbackCode, String traceId) {
        Throwable root = unwrap(error);
        if (root instanceof io.github.izuloom.korda.execution.ExecutionException ee) {
            return io.github.izuloom.korda.execution.ExecutionException.of(ee.problem());
        }
        if ("UNAVAILABLE".equals(fallbackCode)) {
            return unavailable(traceId, Optional.of(Duration.ofSeconds(1)));
        }
        return of(fallbackCode, traceId);
    }

    /**
     * Unwraps nested {@link CompletionException} and {@link ExecutionException} wrappers.
     *
     * @param error candidate throwable
     * @return unwrapped root throwable
     */
    public static Throwable unwrap(Throwable error) {
        Throwable current = Objects.requireNonNull(error, "error");
        while ((current instanceof CompletionException
                || current instanceof java.util.concurrent.ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /**
     * Ensures a non-null validated trace identifier, falling back to {@link #INTERNAL_TRACE}.
     *
     * @param traceId candidate trace identifier
     * @return valid trace identifier
     */
    private static String safeTrace(String traceId) {
        if (traceId == null || traceId.isEmpty() || traceId.length() > Validation.MAX_ID_LENGTH) {
            return INTERNAL_TRACE;
        }
        try {
            return Validation.requireId(traceId, "traceId");
        } catch (IllegalArgumentException ex) {
            return INTERNAL_TRACE;
        }
    }
}
