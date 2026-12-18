package io.github.izuloom.korda.harness.internal.run;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunHandle;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.Runs;
import io.github.izuloom.korda.harness.internal.Validation;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Default {@link RunHandle} bound to a single admitted run and the caller context captured at creation.
 *
 * <p>Reauthorizes every snapshot and watch access through {@link Runs}, and resolves {@link #completion()}
 * to the single terminal {@link RunSnapshot} (completed, failed, or cancelled).</p>
 */
public final class DefaultRunHandle implements RunHandle {
    private final RunId id;
    private final CallContext caller;
    private final Runs runs;
    private final CompletableFuture<RunSnapshot> completionFuture;

    /**
     * Creates a {@link DefaultRunHandle}.
     *
     * @param id run identifier
     * @param caller authenticated caller captured on creation
     * @param runs owning runs coordinator
     * @param completionFuture future completed once when the run reaches a terminal state
     */
    public DefaultRunHandle(
            RunId id,
            CallContext caller,
            Runs runs,
            CompletableFuture<RunSnapshot> completionFuture) {
        this.id = Validation.requireNonNull(id, "id");
        this.caller = Validation.requireNonNull(caller, "caller");
        this.runs = Validation.requireNonNull(runs, "runs");
        this.completionFuture = Validation.requireNonNull(completionFuture, "completionFuture");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public RunId id() {
        return id;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<RunSnapshot> snapshot() {
        return runs.get(id, caller);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Flow.Publisher<RunEvent> events(Cursor after) {
        Validation.requireNonNull(after, "after");
        return runs.watch(id, after, caller);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<RunSnapshot> completion() {
        return completionFuture.minimalCompletionStage().thenCompose(ignored -> snapshot());
    }
}
