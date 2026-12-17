package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.usage.ContextBudget;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Trusted execution driver paired with a standalone {@link Harness} coordinator.
 *
 * <p>The coordinator invokes {@link #start()} and {@link #stop()} once each, calling {@link #stop()}
 * even after partial startup failure. Implementations must honor asynchronous cancellation on all
 * returned stages and close each active {@link RunChannel} via {@code finish}, {@code suspend}, or an
 * exceptional stage.</p>
 */
public interface AgentDriver {

    /**
     * Starts driver resources before the harness admits runs.
     *
     * @return a completion stage resolved when startup finishes
     */
    CompletionStage<Void> start();

    /**
     * Evaluates whether the authenticated caller is permitted to perform the named operation on the
     * canonical resource digest.
     *
     * @param operation the exact public interface and method name being authorized
     * @param resourceDigest the lowercase SHA-256 hex digest of the canonical authorization tuple
     * @param caller the authenticated caller context
     * @return a completion stage yielding {@code true} only when explicitly authorized
     */
    CompletionStage<Boolean> permits(String operation, String resourceDigest, CallContext caller);

    /**
     * Measures the token budget of a prepared context snapshot.
     *
     * @param snapshot the immutable context snapshot to measure
     * @param caller the authenticated caller context
     * @return a completion stage yielding the measured context budget
     */
    CompletionStage<ContextBudget> measure(ContextSnapshot snapshot, CallContext caller);

    /**
     * Compacts a context snapshot according to the supplied context policy.
     *
     * @param snapshot the immutable context snapshot to compact
     * @param policy the policy governing compaction bounds and options
     * @param caller the authenticated caller context
     * @return a completion stage yielding the compacted context snapshot
     */
    CompletionStage<ContextSnapshot> compact(ContextSnapshot snapshot, ContextPolicy policy, CallContext caller);

    /**
     * Drives a single run over its serialized {@link RunChannel}, optionally resuming from a verified
     * durable checkpoint.
     *
     * @param channel the exclusive serialized run channel owned by the coordinator
     * @param resume an optional durable checkpoint to resume from
     * @return a completion stage resolved when the driver has finished or suspended the run
     */
    CompletionStage<Void> drive(RunChannel channel, Optional<Checkpoint> resume);

    /**
     * Stops driver resources during harness shutdown or failed startup cleanup.
     *
     * @return a completion stage resolved when driver shutdown completes
     */
    CompletionStage<Void> stop();
}
