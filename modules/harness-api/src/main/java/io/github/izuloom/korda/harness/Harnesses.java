package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.data.RetrievalPipeline;
import io.github.izuloom.korda.harness.internal.run.DefaultHarness;
import io.github.izuloom.korda.harness.internal.store.MemoryRunStore;
import io.github.izuloom.korda.harness.internal.tool.FrozenRegistry;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Public factory entry points for assembling a standalone {@link Harness}, creating a host
 * {@link ToolRegistry}, constructing an ephemeral in-memory {@link RunStore}, and fusing
 * authorized terminal retrieval streams.
 *
 * <p>All factories validate arguments synchronously without performing I/O or taking ownership
 * of borrowed host clocks, executors, stores, or service ports.</p>
 */
public final class Harnesses {
    /** Prevents instantiation of this static factory class. */
    private Harnesses() {
        throw new UnsupportedOperationException("Static factory class");
    }

    /**
     * Creates a new mutable host {@link ToolRegistry} that may receive bindings until frozen at startup.
     *
     * @return a fresh host {@link ToolRegistry}
     */
    public static ToolRegistry registry() {
        return new FrozenRegistry();
    }

    /**
     * Creates a serializable per-partition copy-on-write {@link Durability#EPHEMERAL} in-memory {@link RunStore}.
     *
     * <p>Borrowed {@code clock} and {@code worker} resources remain host-owned and are never closed.</p>
     *
     * @param clock authoritative UTC store clock for commit timestamps and lease expiry
     * @param worker borrowed executor for asynchronous store operations
     * @return an ephemeral in-memory {@link RunStore}
     * @throws NullPointerException if {@code clock} or {@code worker} is null
     */
    public static RunStore memoryStore(Clock clock, Executor worker) {
        Validation.requireNonNull(clock, "clock");
        Validation.requireNonNull(worker, "worker");
        return new MemoryRunStore(clock, worker);
    }

    /**
     * Deterministically fuses already-authorized terminal retrieval stream pages using exact RRF60
     * reciprocal-rank scoring, unsigned UTF-8 tuple tie-breaking, and nearest-even binary64 projection.
     *
     * @param plan authorized retrieval plan binding allowed sources and {@code topK}
     * @param streams map of host-approved ranked stream names to terminal {@link RetrievalPage} instances
     * @return fused {@link RetrievalPage} trimmed to {@code plan.query().topK()} with no continuation cursor
     * @throws NullPointerException if {@code plan}, {@code streams}, or any stream entry is null
     * @throws IllegalArgumentException if stream names, scores, directions, or continuation cursors are invalid
     * @throws HarnessException on {@code SOURCE_CONFLICT}, {@code DENIED}, or {@code LIMIT}
     */
    public static RetrievalPage fuse(RetrievalPlan plan, Map<String, RetrievalPage> streams) {
        Validation.requireNonNull(plan, "plan");
        Validation.requireNonNull(streams, "streams");
        return RetrievalPipeline.fuse(plan, streams);
    }

    /**
     * Opens a new standalone {@link Harness} bound to borrowed {@code ports} and a trusted {@code driver}.
     *
     * <p>Performs synchronous argument validation only and no I/O; call {@link Harness#start()} to initialize.</p>
     *
     * @param ports borrowed service ports, store, clock, and executor
     * @param driver trusted agent driver coordinating policy checks and run execution
     * @return a new {@link Harness} in {@link HarnessState#NEW} state
     * @throws NullPointerException if {@code ports} or {@code driver} is null
     */
    public static Harness open(EnginePorts ports, AgentDriver driver) {
        Validation.requireNonNull(ports, "ports");
        Validation.requireNonNull(driver, "driver");
        return new DefaultHarness(ports, driver);
    }
}
