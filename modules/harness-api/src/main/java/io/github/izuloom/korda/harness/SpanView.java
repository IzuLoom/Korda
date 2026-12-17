package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * Redacted telemetry span view exported by {@link Traces#export(TraceQuery, Cursor, CallContext)}.
 *
 * <p>External telemetry carries identifiers, allowlisted numeric metrics, and redacted status outcomes
 * only — never raw user prompts, tool arguments, or model text.
 *
 * @param spanId non-blank span identifier
 * @param operation non-blank allowlisted operation name
 * @param correlation structured session, run, model call, tool call, and execution correlation IDs
 * @param startedAt UTC instant when the span started
 * @param endedAt optional UTC instant when the span ended (must not precede {@code startedAt})
 * @param outcome optional non-blank allowlisted outcome classification
 * @param metrics immutable map of allowlisted non-blank metric names to {@code long} measurements
 */
public record SpanView(
        String spanId,
        String operation,
        TraceLink correlation,
        Instant startedAt,
        Optional<Instant> endedAt,
        Optional<String> outcome,
        Map<String, Long> metrics) {
    /**
     * Validates non-null components, non-blank strings, chronological {@code endedAt}, and defensively copies {@code metrics}.
     *
     * @throws NullPointerException if any component, metric key, or metric value is null
     * @throws IllegalArgumentException if strings or metric keys are blank, or {@code endedAt} precedes {@code startedAt}
     */
    public SpanView {
        Validation.requireNonBlank(spanId, "spanId");
        Validation.requireNonBlank(operation, "operation");
        Validation.requireNonNull(correlation, "correlation");
        Validation.requireNonNull(startedAt, "startedAt");
        Validation.requireOptional(endedAt, "endedAt");
        endedAt.ifPresent(end -> {
            if (end.isBefore(startedAt)) {
                throw new IllegalArgumentException("endedAt must not precede startedAt");
            }
        });
        Validation.requireOptional(outcome, "outcome");
        outcome.ifPresent(o -> Validation.requireNonBlank(o, "outcome"));
        metrics = Validation.copyMap(metrics, "metrics");
        for (String key : metrics.keySet()) {
            Validation.requireNonBlank(key, "metrics key");
        }
    }
}
