package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Duration;

/**
 * Execution safety and resource limits enforced across a run and its descendants.
 *
 * <p>HNS-01 default limits are 16 model calls, 32 tool calls, 4 parallel tools, 1 MiB output bytes,
 * and a 300-second timeout. All numeric bounds and the timeout duration must be strictly positive.
 *
 * @param maxModelCalls positive maximum number of model calls permitted
 * @param maxToolCalls positive maximum number of tool calls permitted
 * @param maxParallelTools positive maximum number of concurrently executing tool calls
 * @param outputBytes positive maximum cumulative output byte budget
 * @param timeout positive monotonic wall-clock timeout for the run
 */
public record RunLimits(
        int maxModelCalls,
        int maxToolCalls,
        int maxParallelTools,
        long outputBytes,
        Duration timeout) {
    /**
     * Validates that all numeric limits and {@code timeout} are strictly positive.
     *
     * @throws NullPointerException if {@code timeout} is null
     * @throws IllegalArgumentException if any limit or {@code timeout} is zero or negative
     */
    public RunLimits {
        Validation.requirePositive(maxModelCalls, "maxModelCalls");
        Validation.requirePositive(maxToolCalls, "maxToolCalls");
        Validation.requirePositive(maxParallelTools, "maxParallelTools");
        Validation.requirePositive(outputBytes, "outputBytes");
        Validation.requirePositiveDuration(timeout, "timeout");
    }
}
