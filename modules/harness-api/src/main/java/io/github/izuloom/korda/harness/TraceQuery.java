package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Optional;

/**
 * Time-bounded query filter for exporting redacted telemetry spans via {@link Traces#export(TraceQuery, Cursor, CallContext)}.
 *
 * <p>The {@code to} upper bound must not precede {@code from}.
 *
 * @param sessionId required session identifier scoping exported spans
 * @param runId optional run identifier narrowing exported spans to a single run
 * @param from UTC lower time bound
 * @param to UTC upper time bound, greater than or equal to {@code from}
 */
public record TraceQuery(SessionId sessionId, Optional<RunId> runId, Instant from, Instant to) {
    /**
     * Validates non-null components and verifies that {@code to} does not precede {@code from}.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code to} is before {@code from}
     */
    public TraceQuery {
        Validation.requireNonNull(sessionId, "sessionId");
        Validation.requireOptional(runId, "runId");
        Validation.requireNonNull(from, "from");
        Validation.requireNonNull(to, "to");
        if (to.isBefore(from)) {
            throw new IllegalArgumentException("to must not precede from");
        }
    }
}
