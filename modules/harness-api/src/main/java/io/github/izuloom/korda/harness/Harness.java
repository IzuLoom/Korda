package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.usage.UsageService;
import java.time.Duration;
import java.util.concurrent.CompletionStage;

/**
 * Top-level lifecycle and service facade for a Korda agent harness instance.
 *
 * <p>{@link #start()} is single-flight. Service accessors return stable, borrowed, scoped views;
 * optional capabilities report {@code UNSUPPORTED} on invocation when absent. {@link #drain(Duration)}
 * fences new run admission and flushes usage, events, and receipts. {@link #close()} is idempotent,
 * applies a 30-second grace period on management threads, and leaves injected host resources alive.</p>
 */
public interface Harness extends AutoCloseable {

    /**
     * Starts the harness and its underlying driver in a single-flight transition to {@link HarnessState#READY}.
     *
     * @return a completion stage yielding the startup readiness report
     */
    CompletionStage<ReadyReport> start();

    /**
     * Returns the current lifecycle state of this harness.
     *
     * @return the current harness state
     */
    HarnessState state();

    /**
     * Returns the scoped model catalog service view.
     *
     * @return the borrowed model catalog service
     */
    ModelCatalog models();

    /**
     * Returns the scoped sessions service view.
     *
     * @return the borrowed sessions service
     */
    Sessions sessions();

    /**
     * Returns the scoped messages service view.
     *
     * @return the borrowed messages service
     */
    Messages messages();

    /**
     * Returns the scoped branches service view.
     *
     * @return the borrowed branches service
     */
    Branches branches();

    /**
     * Returns the scoped context composition and counting service view.
     *
     * @return the borrowed context service
     */
    ContextService contexts();

    /**
     * Returns the scoped memories service view.
     *
     * @return the borrowed memories service
     */
    Memories memories();

    /**
     * Returns the scoped retrieval service view.
     *
     * @return the borrowed retrieval service
     */
    Retrieval retrieval();

    /**
     * Returns the scoped skills service view.
     *
     * @return the borrowed skills service
     */
    Skills skills();

    /**
     * Returns the user-facing scoped tool registry facade exposing summaries only.
     *
     * @return the borrowed scoped tool registry facade
     */
    ToolRegistry tools();

    /**
     * Returns the scoped approvals service view.
     *
     * @return the borrowed approvals service
     */
    Approvals approvals();

    /**
     * Returns the scoped runs admission and observation service view.
     *
     * @return the borrowed runs service
     */
    Runs runs();

    /**
     * Returns the scoped usage reporting service view.
     *
     * @return the borrowed usage service
     */
    UsageService usage();

    /**
     * Returns the scoped artifacts service view.
     *
     * @return the borrowed artifacts service
     */
    Artifacts artifacts();

    /**
     * Returns the scoped checkpoints service view.
     *
     * @return the borrowed checkpoints service
     */
    Checkpoints checkpoints();

    /**
     * Returns the scoped traces export service view.
     *
     * @return the borrowed traces service
     */
    Traces traces();

    /**
     * Fences new run admission and waits up to {@code grace} for active runs and flushes to settle.
     *
     * @param grace the positive maximum duration to wait while draining
     * @return a completion stage yielding the drain summary report
     */
    CompletionStage<DrainReport> drain(Duration grace);

    /**
     * Closes the harness idempotently without closing host-injected resources.
     */
    @Override
    void close();
}
