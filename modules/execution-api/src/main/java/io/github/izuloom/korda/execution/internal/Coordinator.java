package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.ApprovedPlan;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.CancelAck;
import io.github.izuloom.korda.execution.CancelRequest;
import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.Cleanup;
import io.github.izuloom.korda.execution.Cursor;
import io.github.izuloom.korda.execution.ExecutionBackend;
import io.github.izuloom.korda.execution.ExecutionEvent;
import io.github.izuloom.korda.execution.ExecutionException;
import io.github.izuloom.korda.execution.ExecutionHandle;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionReceipt;
import io.github.izuloom.korda.execution.ExecutionRuntime;
import io.github.izuloom.korda.execution.ExecutionSnapshot;
import io.github.izuloom.korda.execution.ExecutionSpec;
import io.github.izuloom.korda.execution.HostServices;
import io.github.izuloom.korda.execution.InputChunk;
import io.github.izuloom.korda.execution.Observation;
import io.github.izuloom.korda.execution.OutputChunk;
import io.github.izuloom.korda.execution.Phase;
import io.github.izuloom.korda.execution.PlanDecision;
import io.github.izuloom.korda.execution.Reconciliation;
import io.github.izuloom.korda.execution.Reservation;
import io.github.izuloom.korda.execution.RuntimeRow;
import io.github.izuloom.korda.execution.WriteAck;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Callable {@link ExecutionRuntime} coordinator implementing startup capacity verification,
 * finite recovery, bounded admission, authorized inspection/attachment, cancellation,
 * reconciliation, raw output reads, and idempotent graceful draining.
 */
public final class Coordinator implements ExecutionRuntime {
    private static final long STARTUP_PROBE_TIMEOUT_MS = 5_000L;
    private static final long COMPLETION_POLL_MS = 100L;

    private final ExecutionBackend backend;
    private final HostServices host;
    private final String ownerId;
    private final AdmissionQueue admissionQueue;
    private final ConcurrentHashMap<ExecutionId, JobState> actors = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ExecutionId, Set<Runnable>> wakeups = new ConcurrentHashMap<>();
    private final RecoveryLoop recoveryLoop;
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile CompletableFuture<Void> drainFuture;

    /**
     * Constructs an opened coordinator bound to {@code backend} and {@code host}.
     *
     * @param backend execution backend
     * @param host borrowed host services
     */
    private Coordinator(ExecutionBackend backend, HostServices host) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.host = Objects.requireNonNull(host, "host");
        Objects.requireNonNull(backend.mode(), "backend.mode");
        this.ownerId = EventLog.newRandomId("owner-");
        this.admissionQueue = new AdmissionQueue(host.slots());
        this.recoveryLoop = new RecoveryLoop(
                host.journal(),
                ownerId,
                host.utc(),
                host.io(),
                host.timers(),
                this::actorFor,
                draining::get);
    }

    /**
     * Validates {@code backend} and {@code host}, verifies that {@code host.io()} provides
     * independent control-lane progress alongside three parked pump/writer tasks per slot within
     * 5 seconds, runs initial recovery, and returns the opened {@link ExecutionRuntime}.
     *
     * @param backend execution backend
     * @param host borrowed host services
     * @return opened {@link ExecutionRuntime}
     */
    public static ExecutionRuntime open(ExecutionBackend backend, HostServices host) {
        Objects.requireNonNull(backend, "backend");
        Objects.requireNonNull(host, "host");
        verifyControlLaneCapacity(host);
        Coordinator coordinator = new Coordinator(backend, host);
        coordinator.recoveryLoop.start();
        return coordinator;
    }

    /**
     * Verifies that {@code host.io()} can progress two control tasks while {@code 3 * slots}
     * pump/writer probes are parked, refusing startup if the control lane starves (XA-Q).
     */
    private static void verifyControlLaneCapacity(HostServices host) {
        int pumpProbes = Math.multiplyExact(host.slots(), 3);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch controlDone = new CountDownLatch(2);
        try {
            for (int i = 0; i < pumpProbes; i++) {
                host.io().execute(() -> {
                    try {
                        release.await(STARTUP_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            for (int i = 0; i < 2; i++) {
                host.io().execute(controlDone::countDown);
            }
            boolean ok = controlDone.await(STARTUP_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!ok) {
                throw Errors.busy(Errors.INTERNAL_TRACE, Duration.ofSeconds(1));
            }
        } catch (RejectedExecutionException ex) {
            throw Errors.busy(Errors.INTERNAL_TRACE, Duration.ofSeconds(1));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw Errors.unavailable(Errors.INTERNAL_TRACE, Optional.of(Duration.ofSeconds(1)));
        } finally {
            release.countDown();
        }
    }

    /**
     * Evaluates and persists a plan decision or denial for {@code spec} under {@code ctx}.
     *
     * @param spec validated execution specification
     * @param ctx trusted caller context
     * @return stage completing with the {@link PlanDecision}
     */
    @Override
    public CompletionStage<PlanDecision> plan(ExecutionSpec spec, CallContext ctx) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(ctx, "ctx");
        if (draining.get()) {
            return CompletableFuture.failedFuture(Errors.of("CLOSED", ctx.traceId()));
        }
        return runAsync(ctx, () -> {
            if (draining.get()) {
                throw Errors.of("CLOSED", ctx.traceId());
            }
            return ApprovalChecks.evaluate(host.policy(), spec, ctx, backend.mode(), currentUtc());
        });
    }

    /**
     * Verifies {@code plan}, atomically reserves a slot via {@link ExecutionJournal#reserve}, and
     * returns either the original submitter handle (with stdin rights if {@code STREAM}) or an
     * observation-only handle for an authorized duplicate.
     *
     * @param plan host-issued approved plan
     * @param ctx trusted caller context
     * @return stage completing with the {@link ExecutionHandle}
     */
    @Override
    public CompletionStage<ExecutionHandle> submit(ApprovedPlan plan, CallContext ctx) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(ctx, "ctx");
        if (draining.get()) {
            return CompletableFuture.failedFuture(Errors.of("CLOSED", ctx.traceId()));
        }
        return runAsync(ctx, () -> {
            if (draining.get()) {
                throw Errors.of("CLOSED", ctx.traceId());
            }
            Instant now = currentUtc();
            ExecutionSpec spec = ApprovalChecks.resolveForSubmit(
                    host.policy(), plan, ctx, backend.mode(), now);
            Reservation reservation = Objects.requireNonNull(
                    host.journal().reserve(spec, plan, ctx), "journal.reserve returned null");
            ExecutionId id = reservation.snapshot().id();
            JobState actor = actorFor(id);
            InputWriter writer = reservation.created()
                    ? actor.getOrCreateInputWriter(spec, ctx.traceId())
                    : null;
            if (reservation.created()) {
                notifyExecution(id);
                host.io().execute(() -> actor.tryDispatchQueued(draining.get()));
            }
            return new ScopedHandle(id, CursorAccess.ORIGIN, ctx, writer);
        });
    }

    /**
     * Authorizes {@code inspect} and returns the latest committed snapshot with a recipient-scoped
     * cursor.
     *
     * @param id target execution identifier
     * @param ctx trusted caller context
     * @return stage completing with the authorized {@link ExecutionSnapshot}
     */
    @Override
    public CompletionStage<ExecutionSnapshot> inspect(ExecutionId id, CallContext ctx) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(ctx, "ctx");
        return runAsync(ctx, () -> {
            ApprovalChecks.require(host.policy(), id, "inspect", ctx, currentUtc());
            ExecutionSnapshot snap = Objects.requireNonNull(
                    host.journal().load(id), "journal.load returned null");
            return hydrateSnapshotCursor(snap, ctx);
        });
    }

    /**
     * Authorizes {@code attach}, validates the replay floor cursor {@code after}, and returns an
     * observation-only handle with no stdin writer authority.
     *
     * @param id target execution identifier
     * @param after immutable replay floor cursor
     * @param ctx trusted caller context
     * @return stage completing with an observation-only {@link ExecutionHandle}
     */
    @Override
    public CompletionStage<ExecutionHandle> attach(ExecutionId id, Cursor after, CallContext ctx) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(after, "after");
        Objects.requireNonNull(ctx, "ctx");
        return runAsync(ctx, () -> {
            Instant now = currentUtc();
            ApprovalChecks.require(host.policy(), id, "attach", ctx, now);
            // Validate the attach floor cursor immediately against the target journal.
            host.journal().events(id, after, after, 1, ctx);
            return new ScopedHandle(id, after, ctx, null);
        });
    }

    /**
     * Authorizes {@code cancel} and durably records a stop request against {@code id}.
     *
     * @param id target execution identifier
     * @param req cancellation reason and grace window
     * @param ctx trusted caller context
     * @return stage completing with the proven {@link CancelAck}
     */
    @Override
    public CompletionStage<CancelAck> cancel(ExecutionId id, CancelRequest req, CallContext ctx) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(req, "req");
        Objects.requireNonNull(ctx, "ctx");
        return runAsync(ctx, () -> {
            ApprovalChecks.require(host.policy(), id, "cancel", ctx, currentUtc());
            return actorFor(id).cancel(req, ctx);
        });
    }

    /**
     * Authorizes {@code reconcile}, inspects target process and cleanup evidence without ever
     * re-launching, and returns the verified snapshot and outstanding obligation codes.
     *
     * @param id target execution identifier
     * @param ctx trusted caller context
     * @return stage completing with the verified {@link Reconciliation}
     */
    @Override
    public CompletionStage<Reconciliation> reconcile(ExecutionId id, CallContext ctx) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(ctx, "ctx");
        return runAsync(ctx, () -> {
            Instant now = currentUtc();
            ApprovalChecks.require(host.policy(), id, "reconcile", ctx, now);
            RuntimeRow row = host.journal().row(id);
            if (row == null) {
                throw Errors.of("NOT_FOUND", ctx.traceId());
            }
            if (row.snapshot().phase() != Phase.QUEUED) {
                Optional<RuntimeRow> claimed = host.journal().claim(
                        id, row.snapshot().revision(), ownerId, now.plusMillis(JobState.LEASE_DURATION_MS));
                if (claimed.isPresent()) {
                    row = actorFor(id).recoverPostIntent(claimed.get());
                }
            }
            ExecutionSnapshot latest = hydrateSnapshotCursor(host.journal().load(id), ctx);
            List<String> outstanding = computeOutstanding(latest);
            return new Reconciliation(latest, outstanding);
        });
    }

    /**
     * Authorizes raw output reads ({@code read}), validates offset and {@code maxBytes}
     * ({@code 1..65536}), and reads from {@link io.github.izuloom.korda.execution.EvidenceStore}.
     *
     * @param id target execution identifier
     * @param channel output channel
     * @param offset nonnegative raw byte offset
     * @param maxBytes maximum bytes to read ({@code 1..65536})
     * @param ctx trusted caller context with raw-read authority
     * @return stage completing with the {@link OutputChunk}
     */
    @Override
    public CompletionStage<OutputChunk> read(
            ExecutionId id, Channel channel, long offset, int maxBytes, CallContext ctx) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(channel, "channel");
        if (offset < 0L) {
            throw new IllegalArgumentException("offset must be nonnegative");
        }
        if (maxBytes < 1 || maxBytes > Validation.MAX_CHUNK_BYTES) {
            throw new IllegalArgumentException("maxBytes must be 1..65536");
        }
        Objects.requireNonNull(ctx, "ctx");
        return runAsync(ctx, () -> {
            ApprovalChecks.require(host.policy(), id, "read", ctx, currentUtc());
            return Objects.requireNonNull(
                    host.evidence().read(id, channel, offset, maxBytes, ctx),
                    "evidence.read returned null");
        });
    }

    /**
     * Seals admission, waits up to {@code grace} (0..30,000 ms), cancels remaining active jobs,
     * persists unresolved state, and settles idempotently (repeated calls join the first drain).
     *
     * @param grace drain grace duration in whole milliseconds ({@code 0..30000} ms)
     * @return stage completing once drain finishes
     */
    @Override
    public CompletionStage<Void> drain(Duration grace) {
        Validation.requireDuration(grace, "grace", 0L, Validation.MAX_GRACE_MILLIS);
        CompletableFuture<Void> existing = drainFuture;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (drainFuture != null) {
                return drainFuture;
            }
            draining.set(true);
            CompletableFuture<Void> future = new CompletableFuture<>();
            drainFuture = future;
            long deadlineNanos = host.tickerNanos().getAsLong() + grace.toNanos();
            host.io().execute(() -> executeDrain(grace, deadlineNanos, future));
            return future;
        }
    }

    /**
     * Idempotently drains this runtime with a 30-second grace bound, stops internal timers, and
     * leaves all borrowed host services open.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            drain(Duration.ofMillis(Validation.MAX_GRACE_MILLIS)).toCompletableFuture().join();
        } catch (Throwable ignored) {
            // Close must always release local handles cleanly without failing caller shutdown
        } finally {
            recoveryLoop.stop();
            for (JobState actor : actors.values()) {
                actor.shutdownLocal();
            }
            wakeups.clear();
        }
    }

    /** Executes graceful wait, cancellation escalation, and timer cleanup for {@link #drain}. */
    private void executeDrain(Duration grace, long deadlineNanos, CompletableFuture<Void> future) {
        try {
            while (admissionQueue.activeCount() > 0 && host.tickerNanos().getAsLong() < deadlineNanos) {
                try {
                    Thread.sleep(10L);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (admissionQueue.activeCount() > 0) {
                CancelRequest drainCancel = new CancelRequest("CANCELLED", Duration.ZERO);
                CallContext drainCtx = new CallContext(
                        ownerId,
                        Set.of(),
                        Errors.INTERNAL_TRACE,
                        EventLog.newRandomId("dr-"),
                        currentUtc().plusSeconds(60),
                        EventLog.newRandomId("dk-"));
                for (JobState actor : actors.values()) {
                    try {
                        actor.cancel(drainCancel, drainCtx);
                    } catch (Throwable ignored) {
                        // Best-effort cancellation during drain
                    }
                }
            }
            recoveryLoop.stop();
            for (JobState actor : actors.values()) {
                actor.shutdownLocal();
            }
            future.complete(null);
        } catch (Throwable ex) {
            future.completeExceptionally(Errors.sanitize(ex, "UNKNOWN", Errors.INTERNAL_TRACE));
        }
    }

    /** Resolves or creates the per-execution {@link JobState} actor. */
    private JobState actorFor(ExecutionId id) {
        return actors.computeIfAbsent(
                id,
                key -> new JobState(
                        key,
                        ownerId,
                        backend,
                        host,
                        admissionQueue,
                        () -> notifyExecution(key),
                        recoveryLoop::triggerTick));
    }

    /** Wakes all active subscribers and completion waiters watching {@code id}. */
    private void notifyExecution(ExecutionId id) {
        Set<Runnable> set = wakeups.get(id);
        if (set == null) {
            return;
        }
        for (Runnable hook : set) {
            try {
                hook.run();
            } catch (Throwable ignored) {
                // Individual observer error cannot affect other observers
            }
        }
    }

    /** Registers a live wakeup callback for {@code id}. */
    private void registerWakeup(ExecutionId id, Runnable hook) {
        wakeups.computeIfAbsent(id, unused -> ConcurrentHashMap.newKeySet()).add(hook);
    }

    /** Unregisters a live wakeup callback for {@code id}. */
    private void unregisterWakeup(ExecutionId id, Runnable hook) {
        Set<Runnable> set = wakeups.get(id);
        if (set != null) {
            set.remove(hook);
        }
    }

    /** Hydrates the snapshot's cursor using recipient-scoped token minting when empty. */
    private ExecutionSnapshot hydrateSnapshotCursor(ExecutionSnapshot snap, CallContext ctx) {
        if (!snap.cursor().value().isEmpty()) {
            return snap;
        }
        try {
            Cursor hydrated = host.journal().cursor(snap.id(), 0L, ctx);
            if (hydrated != null) {
                return new ExecutionSnapshot(
                        snap.id(),
                        snap.revision(),
                        snap.phase(),
                        snap.observation(),
                        snap.process(),
                        hydrated,
                        snap.receipt());
            }
        } catch (Throwable ignored) {
            // Preserve existing snapshot cursor if origin was pruned
        }
        return snap;
    }

    /** Derives unresolved obligation codes from {@code snapshot}. */
    private static List<String> computeOutstanding(ExecutionSnapshot snapshot) {
        List<String> out = new ArrayList<>();
        if (snapshot.observation() == Observation.UNKNOWN) {
            out.add("UNKNOWN");
        }
        if (snapshot.phase() != Phase.RECORDED) {
            out.add("CLEANUP_PENDING");
        } else if (snapshot.receipt().isPresent()
                && snapshot.receipt().get().cleanup() == Cleanup.CLEANUP_PENDING) {
            out.add("CLEANUP_PENDING");
        }
        return List.copyOf(out);
    }

    /** Submits synchronous coordinator work to {@code host.io()} returning a sanitized stage. */
    private <T> CompletionStage<T> runAsync(CallContext ctx, Supplier<T> work) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            host.io().execute(() -> {
                try {
                    future.complete(work.get());
                } catch (Throwable ex) {
                    future.completeExceptionally(Errors.sanitize(ex, "UNKNOWN", ctx.traceId()));
                }
            });
        } catch (RejectedExecutionException ex) {
            future.completeExceptionally(Errors.busy(ctx.traceId(), Duration.ofSeconds(1)));
        }
        return future;
    }

    /** Returns the current UTC instant truncated to whole milliseconds. */
    private Instant currentUtc() {
        return Instant.ofEpochMilli(host.utc().millis());
    }

    /** Scoped handle returned by {@link #submit} (with optional writer) and {@link #attach} (read-only). */
    private final class ScopedHandle implements ExecutionHandle {
        private final ExecutionId id;
        private final Cursor floor;
        private final CallContext ctx;
        private final InputWriter writer;

        /** Creates a scoped handle bound to {@code id}, {@code floor}, {@code ctx}, and optional {@code writer}. */
        private ScopedHandle(ExecutionId id, Cursor floor, CallContext ctx, InputWriter writer) {
            this.id = id;
            this.floor = floor;
            this.ctx = ctx;
            this.writer = writer;
        }

        /** Returns the bound immutable {@link ExecutionId}. */
        @Override
        public ExecutionId id() {
            return id;
        }

        /** Returns a fresh single-subscriber event publisher honoring {@code floor} and {@code after}. */
        @Override
        public Flow.Publisher<ExecutionEvent> events(Cursor after) {
            Objects.requireNonNull(after, "after");
            return new EventSubscription(
                    id,
                    floor,
                    after,
                    ctx,
                    host.journal(),
                    host.policy(),
                    host.utc(),
                    host.io(),
                    host.timers(),
                    hook -> registerWakeup(id, hook),
                    hook -> unregisterWakeup(id, hook));
        }

        /** Writes one stdin chunk when this handle holds original writer authority. */
        @Override
        public CompletionStage<WriteAck> write(InputChunk chunk) {
            Objects.requireNonNull(chunk, "chunk");
            if (writer == null) {
                return CompletableFuture.failedFuture(Errors.of("ACCESS_DENIED", ctx.traceId()));
            }
            return runAsync(ctx, () -> {
                ApprovalChecks.require(host.policy(), id, "write", ctx, currentUtc());
                return null;
            }).thenCompose(ignored -> writer.write(chunk));
        }

        /** Closes stdin idempotently when this handle holds original writer authority. */
        @Override
        public CompletionStage<Void> closeInput() {
            if (writer == null) {
                return CompletableFuture.failedFuture(Errors.of("ACCESS_DENIED", ctx.traceId()));
            }
            return runAsync(ctx, () -> {
                ApprovalChecks.require(host.policy(), id, "closeInput", ctx, currentUtc());
                return null;
            }).thenCompose(ignored -> writer.closeInput());
        }

        /**
         * Observes the immutable initial durable receipt (revision 1) via
         * {@link ExecutionJournal#initialReceipt(ExecutionId, CallContext)}, polling every 100 ms
         * and waking immediately on state changes until settlement, {@code UNKNOWN}, or deadline.
         */
        @Override
        public CompletionStage<ExecutionReceipt> completion() {
            CompletableFuture<ExecutionReceipt> future = new CompletableFuture<>();
            AtomicBoolean checking = new AtomicBoolean();
            ScheduledFuture<?>[] timerRef = new ScheduledFuture<?>[1];
            Runnable[] hookRef = new Runnable[1];

            Runnable cleanup = () -> {
                if (hookRef[0] != null) {
                    unregisterWakeup(id, hookRef[0]);
                }
                if (timerRef[0] != null) {
                    timerRef[0].cancel(false);
                }
            };

            Runnable poll = () -> {
                if (future.isDone() || !checking.compareAndSet(false, true)) {
                    return;
                }
                try {
                    host.io().execute(() -> {
                        try {
                            if (future.isDone()) {
                                return;
                            }
                            Instant now = currentUtc();
                            ApprovalChecks.require(host.policy(), id, "completion", ctx, now);
                            Optional<ExecutionReceipt> initial = host.journal().initialReceipt(id, ctx);
                            if (initial != null && initial.isPresent()) {
                                cleanup.run();
                                future.complete(initial.get());
                                return;
                            }
                            ExecutionSnapshot snap = host.journal().load(id);
                            if (snap != null && snap.observation() == Observation.UNKNOWN) {
                                cleanup.run();
                                future.completeExceptionally(Errors.of("UNKNOWN", ctx.traceId()));
                            }
                        } catch (Throwable ex) {
                            cleanup.run();
                            future.completeExceptionally(Errors.sanitize(ex, "UNKNOWN", ctx.traceId()));
                        } finally {
                            checking.set(false);
                        }
                    });
                } catch (Throwable ex) {
                    checking.set(false);
                    cleanup.run();
                    future.completeExceptionally(Errors.sanitize(ex, "BUSY", ctx.traceId()));
                }
            };

            hookRef[0] = poll;
            registerWakeup(id, poll);
            timerRef[0] = host.timers().scheduleAtFixedRate(
                    poll, COMPLETION_POLL_MS, COMPLETION_POLL_MS, TimeUnit.MILLISECONDS);
            future.whenComplete((ok, err) -> cleanup.run());
            poll.run();
            return future;
        }
    }
}
