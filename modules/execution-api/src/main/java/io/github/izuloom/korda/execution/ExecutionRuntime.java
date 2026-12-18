package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Coordinator;
import java.time.Duration;
import java.util.concurrent.CompletionStage;

/**
 * Callable execution coordinator combining {@link ExecutionService}, {@link OutputReader}, and
 * controlled lifecycle draining without owning injected host services.
 */
public interface ExecutionRuntime extends ExecutionService, OutputReader, AutoCloseable {
    /**
     * Validates the backend and host services, verifies bounded control-lane capacity, starts
     * journal recovery, and returns an open {@link ExecutionRuntime}.
     *
     * @param backend execution backend matching one fixed {@link ExecutionMode}
     * @param host borrowed host service ports, clocks, executors, and capacity bounds
     * @return opened {@link ExecutionRuntime}
     * @throws NullPointerException if {@code backend} or {@code host} is null
     * @throws ExecutionException if startup capacity probe or initial recovery fails
     */
    static ExecutionRuntime open(ExecutionBackend backend, HostServices host) {
        return Coordinator.open(backend, host);
    }

    /**
     * Seals new admission, waits up to {@code grace} (0 to 30,000 ms), requests cancellation of
     * active work, persists unresolved state, and completes after settlement or with
     * {@code UNKNOWN}. Repeated calls join the first drain.
     *
     * @param grace drain wait duration in whole milliseconds ({@code 0..30000} ms)
     * @return stage completing when drain settles
     */
    CompletionStage<Void> drain(Duration grace);

    /**
     * Idempotently drains this runtime with a 30-second grace bound on a management thread while
     * leaving all borrowed host services open.
     */
    @Override
    void close();
}
