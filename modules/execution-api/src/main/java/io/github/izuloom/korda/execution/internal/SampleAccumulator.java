package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.ResourceSample;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministic resource sample aggregator implementing counter delta summation across resets and
 * overflows, last-value gauge selection, peak tracking across {@code peakBytes} and
 * {@code rssBytes}, source/scope group splitting, and 24-hour interval capping (XA-I / XA-U).
 */
public final class SampleAccumulator {
    /** Prevents instantiation of this stateless aggregation helper. */
    private SampleAccumulator() {}

    /**
     * Aggregates ordered raw ticks into immutable {@link ResourceSample} summary groups sorted by
     * {@code scope}, {@code source}, and group start order.
     *
     * <p>A group splits whenever {@code scope} or {@code source} changes or adding the next tick's
     * interval would exceed {@code 86,400,000} ms. For monotonic counters, only consecutive
     * nondecreasing known pairs contribute; a decrease (reset) or missing operand breaks only that
     * single pair and resumes from the next known baseline. Any counter whose checked sum overflows
     * {@code long} or has zero valid pairs is reported in {@code missing}. Last-value gauges
     * ({@code rssBytes}, {@code vramBytes}) reflect the final tick of the group and remain missing
     * if absent on that tick. {@code peakBytes} is the maximum observed {@code peakBytes} or
     * {@code rssBytes} across all ticks in the group.
     *
     * @param ticks ordered sequence of observed single-scope ticks
     * @return immutable ordered list of aggregated {@link ResourceSample} groups
     */
    public static List<ResourceSample> aggregate(List<ResourceSample> ticks) {
        Objects.requireNonNull(ticks, "ticks");
        if (ticks.isEmpty()) {
            return List.of();
        }
        List<GroupBuilder> groups = new ArrayList<>();
        GroupBuilder current = null;
        int groupIndex = 0;

        for (ResourceSample tick : ticks) {
            Objects.requireNonNull(tick, "tick");
            long tickMs = tick.interval().toMillis();
            boolean startNew = current == null
                    || !current.scope.equals(tick.scope())
                    || !current.source.equals(tick.source())
                    || current.totalIntervalMs + tickMs > Validation.MAX_DURATION_MILLIS;
            if (startNew) {
                current = new GroupBuilder(tick.scope(), tick.source(), groupIndex++);
                groups.add(current);
            }
            current.accept(tick);
        }

        List<IndexedGroup> built = new ArrayList<>(groups.size());
        for (GroupBuilder gb : groups) {
            built.add(new IndexedGroup(gb.startOrder, gb.build()));
        }
        built.sort(Comparator.comparing((IndexedGroup g) -> g.sample.scope())
                .thenComparing(g -> g.sample.source())
                .thenComparingInt(g -> g.startOrder));

        List<ResourceSample> result = new ArrayList<>(built.size());
        for (IndexedGroup g : built) {
            result.add(g.sample);
        }
        return List.copyOf(result);
    }

    /**
     * Constructs a {@link ResourceSample} from partial observed metric values, placing all
     * remaining canonical metrics into {@code missing}.
     *
     * @param scope opaque scope identifier
     * @param sampledAt UTC sample instant in whole milliseconds
     * @param interval positive whole-millisecond interval
     * @param observed partial map of observed canonical metric values
     * @param source opaque provenance source tag
     * @return validated {@link ResourceSample} partitioning all nine canonical metrics
     */
    public static ResourceSample ofObserved(
            String scope,
            Instant sampledAt,
            Duration interval,
            Map<String, Long> observed,
            String source) {
        Objects.requireNonNull(observed, "observed");
        Map<String, Long> obs = new LinkedHashMap<>();
        Set<String> missing = new LinkedHashSet<>();
        for (String metric : Validation.RESOURCE_METRICS) {
            Long val = observed.get(metric);
            if (val != null) {
                obs.put(metric, val);
            } else {
                missing.add(metric);
            }
        }
        return new ResourceSample(scope, sampledAt, interval, obs, source, missing);
    }

    /**
     * Converts a single raw tick into a boundary-safe {@link ResourceSample} where any counter that
     * reset relative to {@code previous} is marked missing on that tick while preserving the new
     * baseline externally.
     *
     * @param previous prior tick in the same scope and source, or {@code null} for a fresh baseline
     * @param current newly observed tick
     * @return sanitized {@link ResourceSample} suitable for event emission
     */
    public static ResourceSample markResetBoundary(ResourceSample previous, ResourceSample current) {
        Objects.requireNonNull(current, "current");
        if (previous == null
                || !previous.scope().equals(current.scope())
                || !previous.source().equals(current.source())) {
            return current;
        }
        Map<String, Long> obs = new LinkedHashMap<>(current.observations());
        Set<String> missing = new LinkedHashSet<>(current.missing());
        for (String counter : Validation.COUNTER_METRICS) {
            Long prevVal = previous.observations().get(counter);
            Long currVal = obs.get(counter);
            if (prevVal != null && currVal != null && currVal < prevVal) {
                obs.remove(counter);
                missing.add(counter);
            }
        }
        return new ResourceSample(
                current.scope(), current.sampledAt(), current.interval(), obs, current.source(), missing);
    }

    /** Associates a built summary group with its original emission order for stable sorting. */
    private record IndexedGroup(int startOrder, ResourceSample sample) {}

    /** Per-metric state tracking consecutive nondecreasing counter deltas across ticks. */
    private static final class CounterState {
        private Long previous;
        private long sum;
        private int validPairs;
        private boolean overflowed;

        /** Creates an empty counter accumulator. */
        private CounterState() {}

        /** Consumes one tick's optional counter reading. */
        private void accept(Long reading) {
            if (reading == null) {
                previous = null;
                return;
            }
            if (previous != null) {
                if (reading >= previous) {
                    long delta = reading - previous;
                    try {
                        sum = Math.addExact(sum, delta);
                        validPairs++;
                    } catch (ArithmeticException ex) {
                        overflowed = true;
                    }
                }
            }
            previous = reading;
        }

        /** Returns the aggregated nonnegative counter delta, or {@code null} if unavailable. */
        private Long result() {
            return (!overflowed && validPairs > 0) ? sum : null;
        }
    }

    /** Mutable accumulator for one contiguous {@code (scope, source)} summary segment. */
    private static final class GroupBuilder {
        private final String scope;
        private final String source;
        private final int startOrder;
        private final Map<String, CounterState> counters = new LinkedHashMap<>();
        private long totalIntervalMs;
        private Instant lastSampledAt;
        private Long lastRssBytes;
        private Long lastVramBytes;
        private Long maxPeakBytes;

        /** Initializes a new segment group for {@code scope} and {@code source}. */
        private GroupBuilder(String scope, String source, int startOrder) {
            this.scope = scope;
            this.source = source;
            this.startOrder = startOrder;
            for (String metric : Validation.COUNTER_METRICS) {
                counters.put(metric, new CounterState());
            }
        }

        /** Incorporates one ordered tick into this segment group. */
        private void accept(ResourceSample tick) {
            totalIntervalMs = Math.addExact(totalIntervalMs, tick.interval().toMillis());
            lastSampledAt = tick.sampledAt();
            Map<String, Long> obs = tick.observations();
            for (Map.Entry<String, CounterState> entry : counters.entrySet()) {
                entry.getValue().accept(obs.get(entry.getKey()));
            }
            lastRssBytes = obs.get("rssBytes");
            lastVramBytes = obs.get("vramBytes");
            updatePeak(obs.get("peakBytes"));
            updatePeak(obs.get("rssBytes"));
        }

        /** Updates the running peak byte watermark when {@code candidate} is present. */
        private void updatePeak(Long candidate) {
            if (candidate != null && (maxPeakBytes == null || candidate > maxPeakBytes)) {
                maxPeakBytes = candidate;
            }
        }

        /** Finalizes the immutable aggregated {@link ResourceSample} for this group. */
        private ResourceSample build() {
            Map<String, Long> obs = new LinkedHashMap<>();
            for (Map.Entry<String, CounterState> entry : counters.entrySet()) {
                Long val = entry.getValue().result();
                if (val != null) {
                    obs.put(entry.getKey(), val);
                }
            }
            if (lastRssBytes != null) {
                obs.put("rssBytes", lastRssBytes);
            }
            if (maxPeakBytes != null) {
                obs.put("peakBytes", maxPeakBytes);
            }
            if (lastVramBytes != null) {
                obs.put("vramBytes", lastVramBytes);
            }
            return ofObserved(scope, lastSampledAt, Duration.ofMillis(totalIntervalMs), obs, source);
        }
    }
}
