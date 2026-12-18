package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable single-scope resource observation covering all nine canonical resource metrics across
 * disjoint {@code observations} and {@code missing} sets.
 *
 * <p>Absent metrics are listed explicitly in {@code missing} and are never fabricated as zero.
 *
 * @param scope opaque scope tag identifying the measured process or job boundary
 * @param sampledAt UTC sample instant in whole milliseconds
 * @param interval positive whole-millisecond measurement interval ({@code 1..86400000} ms)
 * @param observations immutable map of observed canonical metric names to nonnegative measurements
 * @param source opaque provenance tag identifying the telemetry source
 * @param missing immutable set of canonical metric names unavailable in this observation
 */
public record ResourceSample(
        String scope,
        Instant sampledAt,
        Duration interval,
        Map<String, Long> observations,
        String source,
        Set<String> missing) {
    /**
     * Validates scope, source, timestamps, nonnegative metric values, and exact disjoint partition
     * of the nine canonical resource metric names across {@code observations} and {@code missing}.
     *
     * @throws NullPointerException if any component, key, or value is null
     * @throws IllegalArgumentException if metrics are unknown, overlapping, incomplete, or negative
     */
    public ResourceSample {
        Validation.requireOpaqueToken(scope, "scope");
        Validation.requireWholeMillis(sampledAt, "sampledAt");
        Validation.requireDuration(
                interval, "interval", Validation.MIN_DURATION_MILLIS, Validation.MAX_DURATION_MILLIS);
        Objects.requireNonNull(observations, "observations");
        Validation.requireOpaqueToken(source, "source");
        Objects.requireNonNull(missing, "missing");

        Map<String, Long> copiedObs = new LinkedHashMap<>(observations.size());
        for (Map.Entry<String, Long> entry : observations.entrySet()) {
            Objects.requireNonNull(entry, "observation entry");
            String metric = Objects.requireNonNull(entry.getKey(), "metric name");
            Long value = Objects.requireNonNull(entry.getValue(), "metric value");
            if (!Validation.RESOURCE_METRICS.contains(metric)) {
                throw new IllegalArgumentException("unknown resource metric: " + metric);
            }
            if (value < 0L) {
                throw new IllegalArgumentException("resource metric value must be nonnegative");
            }
            copiedObs.put(metric, value);
        }

        Set<String> copiedMissing = new LinkedHashSet<>(missing.size());
        for (String metric : missing) {
            Objects.requireNonNull(metric, "missing metric");
            if (!Validation.RESOURCE_METRICS.contains(metric)) {
                throw new IllegalArgumentException("unknown missing resource metric: " + metric);
            }
            if (copiedObs.containsKey(metric)) {
                throw new IllegalArgumentException("metric cannot appear in both observations and missing");
            }
            copiedMissing.add(metric);
        }

        if (copiedObs.size() + copiedMissing.size() != Validation.RESOURCE_METRICS.size()) {
            throw new IllegalArgumentException(
                    "observations and missing must partition all nine canonical resource metrics");
        }
        observations = Collections.unmodifiableMap(copiedObs);
        missing = Collections.unmodifiableSet(copiedMissing);
    }

    /**
     * Renders this resource sample in redacted form.
     *
     * @return {@code "ResourceSample[redacted]"}
     */
    @Override
    public final String toString() {
        return "ResourceSample[redacted]";
    }
}
