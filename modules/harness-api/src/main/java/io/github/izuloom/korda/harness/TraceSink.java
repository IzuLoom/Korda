package io.github.izuloom.korda.harness;

import java.time.Instant;

/**
 * Trusted nonblocking telemetry sink SPI recording allowlisted span operations, links, metrics, and outcomes.
 *
 * <p>Implementations allowlist metric keys and outcomes, ignore duplicate {@link #end(String, String, Instant)}
 * calls for the same span, and never block execution. Telemetry loss cannot invalidate usage facts or
 * trigger any new side effect.
 */
public interface TraceSink {
    /**
     * Starts a new span for an allowlisted operation and returns its opaque span identifier.
     *
     * @param operation non-blank allowlisted operation name
     * @param correlation initial correlation identifiers for the span
     * @param startedAt UTC start timestamp
     * @return non-blank opaque span identifier
     */
    String startSpan(String operation, TraceLink correlation, Instant startedAt);

    /**
     * Associates additional correlation identifiers with an active span.
     *
     * @param spanId span identifier returned by {@link #startSpan(String, TraceLink, Instant)}
     * @param correlation correlation identifiers to link to the span
     */
    void link(String spanId, TraceLink correlation);

    /**
     * Records an allowlisted numeric metric measurement on an active span.
     *
     * @param spanId span identifier returned by {@link #startSpan(String, TraceLink, Instant)}
     * @param metric non-blank allowlisted metric key
     * @param value numeric metric value
     */
    void record(String spanId, String metric, long value);

    /**
     * Completes a span with an allowlisted outcome and UTC end timestamp; duplicate ends are ignored.
     *
     * @param spanId span identifier returned by {@link #startSpan(String, TraceLink, Instant)}
     * @param outcome non-blank allowlisted outcome classification
     * @param endedAt UTC end timestamp
     */
    void end(String spanId, String outcome, Instant endedAt);
}
