package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Instant;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * Authoritative process termination evidence distinguishing natural exit code, termination signal,
 * effective stop intervention, and deadline cause.
 *
 * @param exitCode optional exit code (mutually exclusive with {@code signal})
 * @param signal optional positive termination signal (mutually exclusive with {@code exitCode})
 * @param timedOut {@code true} if an effective deadline caused termination
 * @param stopped {@code true} if an effective cancellation or stop intervention caused termination
 * @param endedAt UTC process end instant in whole milliseconds
 */
public record ExitFact(
        OptionalInt exitCode,
        OptionalInt signal,
        boolean timedOut,
        boolean stopped,
        Instant endedAt) {
    /**
     * Validates non-null fields, mutual exclusion of {@code exitCode} and {@code signal}, positive
     * signal number when present, and whole-millisecond {@code endedAt}.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if both {@code exitCode} and {@code signal} are present, signal is nonpositive, or timestamp precision fails
     */
    public ExitFact {
        Objects.requireNonNull(exitCode, "exitCode");
        Objects.requireNonNull(signal, "signal");
        if (signal.isPresent() && signal.getAsInt() <= 0) {
            throw new IllegalArgumentException("signal must be positive");
        }
        if (exitCode.isPresent() && signal.isPresent()) {
            throw new IllegalArgumentException("exitCode and signal are mutually exclusive");
        }
        Validation.requireWholeMillis(endedAt, "endedAt");
    }

    /**
     * Renders this exit fact in redacted form.
     *
     * @return {@code "ExitFact[redacted]"}
     */
    @Override
    public final String toString() {
        return "ExitFact[redacted]";
    }
}
