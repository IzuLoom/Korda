package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.run.Coordinator;

/**
 * Bounded coordinator owning platform worker threads, global worker permits, exclusive resource
 * locks, and per-scenario {@link ReleaseContext} lifetimes for one verified execution identity.
 *
 * <p>{@link #open(ScenarioKey)} may be called concurrently for distinct keys selected by the plan.
 * Each returned context belongs to its opening thread. {@link #close()} is idempotent, stops new
 * admissions, closes all remaining contexts, and releases owned executors while preserving the
 * first failure and suppressing subsequent errors.
 */
public interface ScenarioRunner extends AutoCloseable {

    /**
     * Validates policy, plan, identity, host worker roots, and sink, then creates a new bounded
     * scenario runner.
     *
     * <p>Recomputes the protected policy digest before checking the plan and worker roots.
     * Validates that {@code input.fixtureRoot()} is an existing non-symlink directory and that
     * {@code input.outputRoot()} is a distinct, empty, non-symlink directory before permitting any
     * scenario admission.
     *
     * @param policy protected release policy
     * @param plan normalized release plan matching {@code policy}
     * @param id protected execution identity matching {@code policy} and {@code plan}
     * @param input host-supplied immutable fixture root, private empty output root, environment
     *     digest, and tool version
     * @param sink concurrency-safe evidence sink retained by the caller
     * @return new open {@code ScenarioRunner} owning its bounded worker pool
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if policy/plan/identity bindings, preflight bounds, or
     *     worker roots fail validation
     */
    static ScenarioRunner create(
            Policy policy, ReleasePlan plan, Identity id, WorkerInput input, EvidenceSink sink) {
        return Coordinator.create(policy, plan, id, input, sink);
    }

    /**
     * Opens one {@link ReleaseContext} for a scenario key selected in the runner's plan.
     *
     * @param key required scenario key present in the resolved plan
     * @return new context owned by the calling thread
     * @throws NullPointerException if {@code key} is null
     * @throws IllegalArgumentException if {@code key} is not in the plan
     * @throws IllegalStateException if {@code key} was already opened or the runner is closed
     * @throws java.io.UncheckedIOException if the private scenario output directory cannot be
     *     created
     */
    ReleaseContext open(ScenarioKey key);

    /**
     * Idempotently seals this runner, prevents new openings, closes all remaining open contexts,
     * and shuts down owned executors, preserving the first failure and suppressing subsequent ones.
     */
    @Override
    void close();
}
