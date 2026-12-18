package io.github.izuloom.korda.execution;

import java.util.List;

/**
 * Synchronous fenced resource telemetry port capturing per-execution process/job samples and
 * returning aggregated summaries with explicit reset, overflow, and missing-dimension accounting.
 */
public interface ResourceObserver {
    /**
     * Records or replays the sample at monotonic {@code sampleOrd} (starting at 1 per epoch) under
     * live fence {@code writerEpoch} bound strictly to {@code id} and {@code view}.
     *
     * @param id owning execution identifier
     * @param writerEpoch live fencing epoch of the active owner
     * @param sampleOrd strictly positive per-epoch sequential sample ordinal
     * @param view verified target-side process snapshot
     * @return immutable {@link ResourceSample}
     */
    ResourceSample sample(ExecutionId id, long writerEpoch, long sampleOrd, ProcessView view);

    /**
     * Returns immutable aggregated resource summary groups for {@code id} ordered by scope, source,
     * and segment start without fabricating missing or reset-invalidated usage.
     *
     * @param id target execution identifier
     * @return immutable ordered list of aggregated {@link ResourceSample} groups
     */
    List<ResourceSample> summary(ExecutionId id);
}
