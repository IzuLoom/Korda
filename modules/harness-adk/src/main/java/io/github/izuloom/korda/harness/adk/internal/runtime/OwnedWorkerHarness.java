package io.github.izuloom.korda.harness.adk.internal.runtime;

import io.github.izuloom.korda.harness.Approvals;
import io.github.izuloom.korda.harness.Artifacts;
import io.github.izuloom.korda.harness.Branches;
import io.github.izuloom.korda.harness.Checkpoints;
import io.github.izuloom.korda.harness.ContextService;
import io.github.izuloom.korda.harness.DrainReport;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessState;
import io.github.izuloom.korda.harness.Memories;
import io.github.izuloom.korda.harness.Messages;
import io.github.izuloom.korda.harness.ModelCatalog;
import io.github.izuloom.korda.harness.ReadyReport;
import io.github.izuloom.korda.harness.Retrieval;
import io.github.izuloom.korda.harness.Runs;
import io.github.izuloom.korda.harness.Sessions;
import io.github.izuloom.korda.harness.Skills;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.Traces;
import io.github.izuloom.korda.harness.usage.UsageService;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link Harness} decorator ensuring an adapter-owned default bounded worker executor is shut down
 * LAST after the inner harness finishes draining.
 */
public final class OwnedWorkerHarness implements Harness {
    private final Harness delegate;
    private final ExecutorService ownedWorker;
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Wraps {@code delegate} with ownership of {@code ownedWorker}. */
    public OwnedWorkerHarness(Harness delegate, ExecutorService ownedWorker) {
        this.delegate = delegate;
        this.ownedWorker = ownedWorker;
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<ReadyReport> start() {
        return delegate.start();
    }

    /** {@inheritDoc} */
    @Override
    public HarnessState state() {
        return delegate.state();
    }

    /** {@inheritDoc} */
    @Override
    public ModelCatalog models() {
        return delegate.models();
    }

    /** {@inheritDoc} */
    @Override
    public Sessions sessions() {
        return delegate.sessions();
    }

    /** {@inheritDoc} */
    @Override
    public Branches branches() {
        return delegate.branches();
    }

    /** {@inheritDoc} */
    @Override
    public Messages messages() {
        return delegate.messages();
    }

    /** {@inheritDoc} */
    @Override
    public ContextService contexts() {
        return delegate.contexts();
    }

    /** {@inheritDoc} */
    @Override
    public Memories memories() {
        return delegate.memories();
    }

    /** {@inheritDoc} */
    @Override
    public Retrieval retrieval() {
        return delegate.retrieval();
    }

    /** {@inheritDoc} */
    @Override
    public Skills skills() {
        return delegate.skills();
    }

    /** {@inheritDoc} */
    @Override
    public ToolRegistry tools() {
        return delegate.tools();
    }

    /** {@inheritDoc} */
    @Override
    public Approvals approvals() {
        return delegate.approvals();
    }

    /** {@inheritDoc} */
    @Override
    public Runs runs() {
        return delegate.runs();
    }

    /** {@inheritDoc} */
    @Override
    public UsageService usage() {
        return delegate.usage();
    }

    /** {@inheritDoc} */
    @Override
    public Artifacts artifacts() {
        return delegate.artifacts();
    }

    /** {@inheritDoc} */
    @Override
    public Checkpoints checkpoints() {
        return delegate.checkpoints();
    }

    /** {@inheritDoc} */
    @Override
    public Traces traces() {
        return delegate.traces();
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<DrainReport> drain(Duration timeout) {
        return delegate.drain(timeout);
    }

    /** Closes the inner harness first, then shuts down the owned bounded worker last. */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                delegate.close();
            } finally {
                ownedWorker.shutdown();
                try {
                    if (!ownedWorker.awaitTermination(5, TimeUnit.SECONDS)) {
                        ownedWorker.shutdownNow();
                    }
                } catch (InterruptedException ie) {
                    ownedWorker.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
