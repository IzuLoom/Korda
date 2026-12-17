package io.github.izuloom.korda.harness.internal.store;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Checkpoint;
import io.github.izuloom.korda.harness.CheckpointId;
import io.github.izuloom.korda.harness.Checkpoints;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.Verification;
import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Policy-enforcing wrapper around an optional host-supplied {@link Checkpoints} port.
 *
 * <p>When no external {@link Checkpoints} port is configured in {@code EnginePorts}, every operation
 * fails cleanly with {@code UNSUPPORTED}. When configured, every operation reauthorizes the caller,
 * validates digests and schema version before restore, and never triggers model or tool dispatch.</p>
 */
public final class CheckpointService implements Checkpoints {
    private final Optional<Checkpoints> delegate;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;

    /**
     * Creates a policy-enforcing {@link Checkpoints} facade.
     *
     * @param delegate optional host-provided checkpoint service
     * @param driver trusted agent driver for authorization
     * @param clock borrowed clock for deadline checks
     * @param app configured application scope
     */
    public CheckpointService(
            Optional<Checkpoints> delegate,
            AgentDriver driver,
            Clock clock,
            String app) {
        this.delegate = Validation.requireOptional(delegate, "delegate");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Checkpoint> create(RunId run, CallContext caller) {
        Validation.requireNonNull(run, "run");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Checkpoints port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(driver, clock, "Checkpoints.create", app, Map.of("runId", run.value()), caller)
                .thenCompose(scope -> delegate.get().create(run, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<Checkpoint>> list(RunId run, Cursor cursor, CallContext caller) {
        Validation.requireNonNull(run, "run");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Checkpoints port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver,
                        clock,
                        "Checkpoints.list",
                        app,
                        Map.of("runId", run.value(), "cursor", cursor.value()),
                        caller)
                .thenCompose(scope -> delegate.get().list(run, cursor, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Checkpoint> inspect(CheckpointId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Checkpoints port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(driver, clock, "Checkpoints.inspect", app, Map.of("checkpointId", id.value()), caller)
                .thenCompose(scope -> delegate.get().inspect(id, caller))
                .thenApply(cp -> validateCheckpointIntegrity(cp, caller.traceId()));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Verification> verify(CheckpointId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Checkpoints port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(driver, clock, "Checkpoints.verify", app, Map.of("checkpointId", id.value()), caller)
                .thenCompose(scope -> delegate.get().verify(id, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Branch> restoreAsBranch(CheckpointId id, Head head, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(head, "head");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Checkpoints port is not configured", false, caller.traceId());
        }
        Map<String, Object> input = Map.of("checkpointId", id.value(), "head", StoreCodec.encodeHead(head));
        return ScopeChecks.authorize(driver, clock, "Checkpoints.restoreAsBranch", app, input, caller)
                .thenCompose(scope -> delegate.get().verify(id, caller))
                .thenCompose(verification -> {
                    if (verification == null || !verification.valid()) {
                        String code = (verification != null && !verification.failures().isEmpty())
                                ? verification.failures().get(0).code()
                                : "STORE_CORRUPT";
                        return ScopeChecks.failedStage(
                                code, "Checkpoint verification failed before restore", false, caller.traceId());
                    }
                    return delegate.get().restoreAsBranch(id, head, caller);
                });
    }

    /**
     * Checks whether a checkpoint satisfies basic v1 schema and digest integrity before disclosure.
     *
     * @param cp checkpoint returned by the external provider
     * @param traceId safe correlation identifier
     * @return validated checkpoint
     */
    private static Checkpoint validateCheckpointIntegrity(Checkpoint cp, String traceId) {
        if (cp == null) {
            throw ScopeChecks.exception("NOT_FOUND", "Checkpoint not found", false, traceId);
        }
        if (cp.schemaVersion() != StoreCodec.SCHEMA_VERSION) {
            throw ScopeChecks.exception("SCHEMA_UNSUPPORTED", "Unsupported checkpoint schema version", false, traceId);
        }
        List<Problem> failures = new ArrayList<>();
        try {
            Validation.requireSha256(cp.stateDigest(), "stateDigest");
            for (String d : cp.objectDigests()) {
                Validation.requireSha256(d, "objectDigest");
            }
        } catch (RuntimeException e) {
            failures.add(ScopeChecks.problem("STORE_CORRUPT", "Checkpoint digest validation failed", false, traceId));
        }
        if (!failures.isEmpty()) {
            throw ScopeChecks.exception("STORE_CORRUPT", "Checkpoint integrity check failed", false, traceId);
        }
        return cp;
    }

    /**
     * Returns whether an external {@link Checkpoints} provider is configured.
     *
     * @return {@code true} if configured
     */
    public boolean isEnabled() {
        return delegate.isPresent();
    }

    /**
     * Looks up a checkpoint for run resume verification without disclosing raw payloads.
     *
     * @param id checkpoint identifier
     * @param caller authenticated caller
     * @return stage resolving to the verified checkpoint
     */
    public CompletionStage<Checkpoint> loadVerifiedForResume(CheckpointId id, CallContext caller) {
        if (delegate.isEmpty()) {
            return CompletableFuture.failedFuture(
                    ScopeChecks.exception("UNSUPPORTED", "Checkpoints port is not configured", false, caller.traceId()));
        }
        return verify(id, caller).thenCompose(ver -> {
            if (ver == null || !ver.valid()) {
                return ScopeChecks.failedStage("STORE_CORRUPT", "Checkpoint failed verification", false, caller.traceId());
            }
            return inspect(id, caller);
        });
    }
}
