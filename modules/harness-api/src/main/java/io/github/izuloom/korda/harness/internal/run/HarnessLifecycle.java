package io.github.izuloom.korda.harness.internal.run;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.DrainReport;
import io.github.izuloom.korda.harness.EnginePorts;
import io.github.izuloom.korda.harness.HarnessState;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.ReadyReport;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Selector;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Coordinates the {@link HarnessState} lifecycle ({@code NEW -> STARTING -> READY -> DRAINING -> CLOSED},
 * {@code STARTING -> FAILED}, {@code FAILED -> DRAINING -> CLOSED}), single-flight startup,
 * drain-vs-start race suppression, bounded close, and borrowed-resource preservation.
 */
public final class HarnessLifecycle {
    private static final Duration CLOSE_GRACE = Duration.ofSeconds(30);

    private final EnginePorts ports;
    private final AgentDriver driver;
    private final Supplier<DrainSnapshot> activeRunsSupplier;
    private final Object lock = new Object();

    private volatile HarnessState state = HarnessState.NEW;
    private CompletableFuture<ReadyReport> startFuture;
    private CompletableFuture<DrainReport> drainFuture;
    private boolean drainRequestedDuringStart;

    /**
     * Creates a {@link HarnessLifecycle} coordinator.
     *
     * @param ports borrowed engine ports
     * @param driver trusted agent driver
     * @param activeRunsSupplier supplier of active/closed run state for drain reporting
     */
    public HarnessLifecycle(
            EnginePorts ports,
            AgentDriver driver,
            Supplier<DrainSnapshot> activeRunsSupplier) {
        this.ports = Validation.requireNonNull(ports, "ports");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.activeRunsSupplier = Validation.requireNonNull(activeRunsSupplier, "activeRunsSupplier");
    }

    /**
     * Returns the current {@link HarnessState}.
     *
     * @return current lifecycle state
     */
    public HarnessState state() {
        return state;
    }

    /**
     * Ensures the harness is currently {@link HarnessState#READY}, throwing {@code NOT_READY} otherwise.
     *
     * @param traceId safe correlation identifier
     */
    public void requireReady(String traceId) {
        if (state != HarnessState.READY) {
            throw ScopeChecks.exception("NOT_READY", "Harness is not READY (state=" + state + ")", false, traceId);
        }
    }

    /**
     * Performs single-flight startup validation without issuing any billable model probes.
     *
     * @return shared {@link CompletionStage} resolving to {@link ReadyReport}
     */
    public CompletionStage<ReadyReport> start() {
        CompletableFuture<ReadyReport> created;
        synchronized (lock) {
            if (startFuture != null) {
                return startFuture;
            }
            if (state != HarnessState.NEW) {
                return ScopeChecks.failedStage(
                        "NOT_READY", "Cannot start harness from state " + state, false, "start");
            }
            state = HarnessState.STARTING;
            created = new CompletableFuture<>();
            startFuture = created;
        }

        CompletableFuture.runAsync(() -> runStartup(created), ports.worker());
        return created;
    }

    /**
     * Fences admission, waits for active work or flushes store receipts within {@code grace},
     * stops the driver once, and transitions cleanly to {@link HarnessState#CLOSED}.
     *
     * @param grace positive drain grace duration
     * @return shared {@link CompletionStage} resolving to {@link DrainReport}
     */
    public CompletionStage<DrainReport> drain(Duration grace) {
        Validation.requirePositiveDuration(grace, "grace");
        CompletableFuture<DrainReport> created;
        boolean immediateFromNew = false;
        boolean racedStart = false;
        synchronized (lock) {
            if (drainFuture != null) {
                return drainFuture;
            }
            created = new CompletableFuture<>();
            drainFuture = created;
            if (state == HarnessState.NEW) {
                state = HarnessState.CLOSED;
                immediateFromNew = true;
            } else if (state == HarnessState.STARTING) {
                drainRequestedDuringStart = true;
                state = HarnessState.DRAINING;
                racedStart = true;
            } else if (state == HarnessState.READY || state == HarnessState.FAILED) {
                state = HarnessState.DRAINING;
            } else if (state == HarnessState.CLOSED) {
                created.complete(emptyDrainReport());
                return created;
            }
        }
        if (immediateFromNew) {
            created.complete(emptyDrainReport());
            return created;
        }
        if (racedStart) {
            return created;
        }
        CompletableFuture.runAsync(() -> executeDrain(grace, created), ports.worker());
        return created;
    }

    /**
     * Idempotently drains and closes the harness, waiting up to 30 seconds without closing borrowed resources.
     */
    public void close() {
        if (state == HarnessState.CLOSED) {
            return;
        }
        CompletionStage<DrainReport> stage = drain(CLOSE_GRACE);
        try {
            stage.toCompletableFuture().get(CLOSE_GRACE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // Drain errors are recorded inside DrainReport and never leak unchecked from close().
        }
    }

    /**
     * Executes startup checks: schema check, registry freeze, driver start, and partition scan.
     *
     * @param target future to complete with {@link ReadyReport} or failure
     */
    private void runStartup(CompletableFuture<ReadyReport> target) {
        RunStore store = ports.store();
        try {
            if (store.schemaVersion() != StoreCodec.SCHEMA_VERSION) {
                failStartup(target, ScopeChecks.exception(
                        "SCHEMA_UNSUPPORTED", "RunStore schema version must be 1", false, "start"));
                return;
            }
            ports.tools().freeze();
        } catch (RuntimeException e) {
            failStartup(target, e);
            return;
        }

        CompletionStage<Void> driverStart;
        try {
            driverStart = driver.start();
        } catch (RuntimeException e) {
            failStartup(target, e);
            return;
        }
        if (driverStart == null) {
            failStartup(target, ScopeChecks.exception("INTERNAL", "AgentDriver.start returned null", false, "start"));
            return;
        }

        driverStart.thenCompose(v -> scanPartitionsOnStartup(new Cursor("")))
                .whenComplete((v, err) -> {
                    if (err != null) {
                        failStartup(target, ScopeChecks.unwrap(err));
                        return;
                    }
                    CompletableFuture<DrainReport> racingDrain = null;
                    synchronized (lock) {
                        if (drainRequestedDuringStart || state == HarnessState.DRAINING) {
                            racingDrain = drainFuture;
                        } else {
                            state = HarnessState.READY;
                        }
                    }
                    if (racingDrain != null) {
                        CompletableFuture<DrainReport> drainToComplete = racingDrain;
                        stopDriverSafely().whenComplete((sv, serr) -> {
                            synchronized (lock) {
                                state = HarnessState.CLOSED;
                            }
                            target.completeExceptionally(ScopeChecks.exception(
                                    "NOT_READY", "Drain raced startup; READY suppressed", false, "start"));
                            List<Problem> errors = serr == null
                                    ? List.of()
                                    : List.of(ScopeChecks.problem("INTERNAL", "Driver stop error during drain", false, "drain"));
                            drainToComplete.complete(new DrainReport(List.of(), List.of(), List.of(), List.of(), errors));
                        });
                    } else {
                        target.complete(new ReadyReport(
                                store.durability(), enabledCapabilities(), Map.of(), store.schemaVersion()));
                    }
                });
    }

    /**
     * Handles startup failure by transitioning to {@code FAILED} (or {@code CLOSED} if drain raced)
     * and unwinding {@link AgentDriver#stop()}.
     *
     * @param target startup future
     * @param error failure cause
     */
    private void failStartup(CompletableFuture<ReadyReport> target, Throwable error) {
        CompletableFuture<DrainReport> racingDrain;
        synchronized (lock) {
            racingDrain = drainRequestedDuringStart ? drainFuture : null;
            if (racingDrain == null) {
                state = HarnessState.FAILED;
            }
        }
        stopDriverSafely().whenComplete((v, stopErr) -> {
            Throwable safe = (error instanceof io.github.izuloom.korda.harness.HarnessException)
                    ? error
                    : ScopeChecks.exception("NOT_READY", "Harness startup failed", false, "start");
            target.completeExceptionally(safe);
            if (racingDrain != null) {
                synchronized (lock) {
                    state = HarnessState.CLOSED;
                }
                racingDrain.complete(emptyDrainReport());
            }
        });
    }

    /**
     * Enumerates registered partitions for {@code ports.app()} in 200-item pages and validates
     * stored {@link Table#RUN} rows prior to signaling {@code READY}.
     *
     * @param cursor current partition page cursor
     * @return stage completing once all partitions have been scanned
     */
    private CompletionStage<Void> scanPartitionsOnStartup(Cursor cursor) {
        return ports.store().partitions(ports.app(), cursor, ScopeChecks.MAX_PAGE_LIMIT)
                .thenCompose(page -> {
                    CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
                    for (StoreScope scope : page.items()) {
                        chain = chain.thenCompose(v -> scanPartitionRuns(scope));
                    }
                    if (page.next().isPresent()) {
                        Cursor nextCursor = page.next().get();
                        return chain.thenCompose(v -> scanPartitionsOnStartup(nextCursor));
                    }
                    return chain;
                });
    }

    /**
     * Scans {@link Table#RUN} rows within one partition snapshot to validate stored structure.
     *
     * @param scope partition scope
     * @return stage completing once validated
     */
    private CompletionStage<Void> scanPartitionRuns(StoreScope scope) {
        Selector sel = new Selector(Table.RUN, "", Optional.empty(), 0L, ScopeChecks.MAX_PAGE_LIMIT);
        return ports.store().snapshot(scope, sel).thenApply(snap -> {
            for (Row row : snap.rows()) {
                if (row.schemaVersion() != StoreCodec.SCHEMA_VERSION) {
                    throw ScopeChecks.exception("SCHEMA_UNSUPPORTED", "Unsupported stored run schema version", false, "start");
                }
                if (row.canonicalJson().isPresent()) {
                    StoreCodec.decodeRunRow(row.canonicalJson().get(), "start");
                }
            }
            return null;
        });
    }

    /**
     * Executes drain: flushes touched partitions, stops the driver, records pending work, and closes.
     *
     * @param grace grace duration
     * @param target drain report future
     */
    private void executeDrain(Duration grace, CompletableFuture<DrainReport> target) {
        DrainSnapshot snap = activeRunsSupplier.get();
        List<Problem> flushErrors = new ArrayList<>();

        CompletableFuture<Void> flushChain = CompletableFuture.completedFuture(null);
        for (StoreScope scope : snap.touchedScopes()) {
            flushChain = flushChain.thenCompose(v -> ports.store().flush(scope, 0L)
                    .handle((fv, err) -> {
                        if (err != null) {
                            Throwable cause = ScopeChecks.unwrap(err);
                            if (cause instanceof io.github.izuloom.korda.harness.HarnessException he) {
                                flushErrors.add(he.problem());
                            } else {
                                flushErrors.add(ScopeChecks.problem("IO", "Store flush failed during drain", false, "drain"));
                            }
                        }
                        return null;
                    }));
        }

        flushChain.thenCompose(v -> stopDriverSafely().handle((sv, err) -> {
            if (err != null) {
                flushErrors.add(ScopeChecks.problem("INTERNAL", "Driver stop failed during drain", false, "drain"));
            }
            return null;
        })).whenComplete((v, err) -> {
            DrainSnapshot after = activeRunsSupplier.get();
            synchronized (lock) {
                state = HarnessState.CLOSED;
            }
            target.complete(new DrainReport(
                    after.closedRuns(),
                    after.pendingRuns(),
                    List.of(),
                    after.pendingExecutions(),
                    List.copyOf(flushErrors)));
        });
    }

    /**
     * Invokes {@link AgentDriver#stop()} guarding against synchronous throws or null returns.
     *
     * @return stage completing when driver stop settles
     */
    private CompletionStage<Void> stopDriverSafely() {
        try {
            CompletionStage<Void> stop = driver.stop();
            return stop == null ? CompletableFuture.completedFuture(null) : stop;
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /**
     * Computes the set of enabled capability names for {@link ReadyReport}.
     *
     * @return immutable set of enabled capability names
     */
    private Set<String> enabledCapabilities() {
        Set<String> enabled = new LinkedHashSet<>();
        enabled.add("models");
        enabled.add("sessions");
        enabled.add("branches");
        enabled.add("messages");
        enabled.add("contexts");
        enabled.add("tools");
        enabled.add("approvals");
        enabled.add("runs");
        enabled.add("usage");
        if (ports.skills().isPresent()) {
            enabled.add("skills");
        }
        if (ports.memories().isPresent()) {
            enabled.add("memories");
        }
        if (ports.retrieval().isPresent()) {
            enabled.add("retrieval");
        }
        if (ports.artifacts().isPresent()) {
            enabled.add("artifacts");
        }
        if (ports.traces().isPresent()) {
            enabled.add("traces");
        }
        if (ports.checkpoints().isPresent()) {
            enabled.add("checkpoints");
        }
        return Set.copyOf(enabled);
    }

    /**
     * Returns an empty {@link DrainReport} for immediate closure from {@code NEW}.
     *
     * @return empty drain report
     */
    private static DrainReport emptyDrainReport() {
        return new DrainReport(List.of(), List.of(), List.of(), List.of(), List.of());
    }

    /**
     * Snapshot of active, closed, and pending work supplied by the run coordinator during drain.
     *
     * @param closedRuns runs that reached terminal states
     * @param pendingRuns runs still live at drain completion
     * @param pendingExecutions unresolved remote execution identifiers
     * @param touchedScopes partitions that require store flush
     */
    public record DrainSnapshot(
            List<RunId> closedRuns,
            List<RunId> pendingRuns,
            List<String> pendingExecutions,
            List<StoreScope> touchedScopes) {}
}
