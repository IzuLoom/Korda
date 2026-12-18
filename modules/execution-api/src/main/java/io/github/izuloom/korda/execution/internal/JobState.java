package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.ArtifactManifest;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.CancelAck;
import io.github.izuloom.korda.execution.CancelRequest;
import io.github.izuloom.korda.execution.Cancellation;
import io.github.izuloom.korda.execution.Changed;
import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.ChannelEnd;
import io.github.izuloom.korda.execution.Cleanup;
import io.github.izuloom.korda.execution.Detail;
import io.github.izuloom.korda.execution.ExecutionBackend;
import io.github.izuloom.korda.execution.ExecutionDigests;
import io.github.izuloom.korda.execution.ExecutionEvent;
import io.github.izuloom.korda.execution.ExecutionException;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionReceipt;
import io.github.izuloom.korda.execution.ExecutionSnapshot;
import io.github.izuloom.korda.execution.ExecutionSpec;
import io.github.izuloom.korda.execution.ExitFact;
import io.github.izuloom.korda.execution.Fault;
import io.github.izuloom.korda.execution.HostServices;
import io.github.izuloom.korda.execution.Observation;
import io.github.izuloom.korda.execution.Outcome;
import io.github.izuloom.korda.execution.OutputAvailable;
import io.github.izuloom.korda.execution.OutputGap;
import io.github.izuloom.korda.execution.Phase;
import io.github.izuloom.korda.execution.Problem;
import io.github.izuloom.korda.execution.ProcessView;
import io.github.izuloom.korda.execution.Published;
import io.github.izuloom.korda.execution.Recorded;
import io.github.izuloom.korda.execution.Recovery;
import io.github.izuloom.korda.execution.ResourceSample;
import io.github.izuloom.korda.execution.Running;
import io.github.izuloom.korda.execution.RuntimeRow;
import io.github.izuloom.korda.execution.Sampled;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Per-execution lifecycle actor managing fenced CAS transitions ({@code QUEUED -> STARTING ->
 * RUNNING -> STOPPING -> FINALIZING -> RECORDED}), pre-launch cancellation barriers, owner lease
 * renewals, pipe pumps, resource sampling, artifact collection, and terminal receipt commits.
 */
public final class JobState {
    /** Duration of an owner lease in milliseconds (30 s). */
    public static final long LEASE_DURATION_MS = 30_000L;

    /** Interval between owner lease renewals in milliseconds (10 s). */
    public static final long LEASE_RENEW_INTERVAL_MS = 10_000L;

    /** Interval between periodic resource sample polls in milliseconds (1 s). */
    public static final long SAMPLE_INTERVAL_MS = 1_000L;

    private static final Set<String> DEFINITIVE_PRELAUNCH_CODES = Set.of(
            "START_FAILED",
            "POLICY_REJECTED",
            "ISOLATION_UNAVAILABLE",
            "LIMIT_UNENFORCEABLE",
            "ARGUMENTS_UNREPRESENTABLE",
            "STALE_WORKSPACE",
            "ACCESS_DENIED",
            "APPROVAL_EXPIRED",
            "POLICY_CHANGED",
            "INVALID_SPEC",
            "UNSUPPORTED");

    private final ExecutionId id;
    private final String ownerId;
    private final ExecutionBackend backend;
    private final HostServices host;
    private final AdmissionQueue admissionQueue;
    private final Runnable notifyObservers;
    private final Runnable onSlotReleased;
    private final ReentrantLock stateLock = new ReentrantLock();
    private final AtomicLong nextEventSeq = new AtomicLong(2L);
    private final AtomicBoolean seqInitialized = new AtomicBoolean();
    private final AtomicBoolean dispatchInFlight = new AtomicBoolean();
    private final AtomicBoolean finalizing = new AtomicBoolean();
    private final AtomicBoolean cancelledAtBarrier = new AtomicBoolean();

    private volatile InputWriter inputWriter;
    private volatile Running activeRunning;
    private volatile AutoCloseable activeSlotHandle;
    private volatile WorkspaceLease activeLease;
    private volatile CallContext activeAuth;
    private volatile long activeEpoch;
    private volatile String activeStopCause;
    private volatile boolean stopSentToBackend;
    private volatile boolean leaseLost;
    private volatile long sampleOrd;
    private volatile ScheduledFuture<?> leaseTimer;
    private volatile ScheduledFuture<?> deadlineTimer;
    private volatile ScheduledFuture<?> sampleTimer;

    /**
     * Constructs a per-execution lifecycle actor bound to {@code id}.
     *
     * @param id owning execution identifier
     * @param ownerId unique host owner identifier for this runtime instance
     * @param backend execution backend
     * @param host borrowed host services
     * @param admissionQueue bounded slot tracker
     * @param notifyObservers callback waking event subscribers and completion waiters
     * @param onSlotReleased callback triggering dispatch of waiting queued jobs
     */
    public JobState(
            ExecutionId id,
            String ownerId,
            ExecutionBackend backend,
            HostServices host,
            AdmissionQueue admissionQueue,
            Runnable notifyObservers,
            Runnable onSlotReleased) {
        this.id = Objects.requireNonNull(id, "id");
        this.ownerId = Objects.requireNonNull(ownerId, "ownerId");
        this.backend = Objects.requireNonNull(backend, "backend");
        this.host = Objects.requireNonNull(host, "host");
        this.admissionQueue = Objects.requireNonNull(admissionQueue, "admissionQueue");
        this.notifyObservers = Objects.requireNonNull(notifyObservers, "notifyObservers");
        this.onSlotReleased = Objects.requireNonNull(onSlotReleased, "onSlotReleased");
    }

    /**
     * Returns whether this local runtime instance is actively dispatching, running, or finalizing
     * this execution so periodic recovery sweeps do not hijack an in-flight local launch.
     *
     * @return {@code true} if locally active
     */
    public boolean isLocallyActive() {
        return dispatchInFlight.get() || activeRunning != null || finalizing.get();
    }

    /**
     * Returns or creates the single-writer {@link InputWriter} for the original submitter handle.
     *
     * @param spec immutable execution specification
     * @param traceId caller trace identifier
     * @return live {@link InputWriter} bound to this execution
     */
    public InputWriter getOrCreateInputWriter(ExecutionSpec spec, String traceId) {
        InputWriter existing = inputWriter;
        if (existing != null) {
            return existing;
        }
        stateLock.lock();
        try {
            if (inputWriter == null) {
                inputWriter = new InputWriter(spec.command().stdin(), host.io(), traceId);
                Running running = activeRunning;
                if (running != null) {
                    inputWriter.bind(running.stdin());
                }
            }
            return inputWriter;
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Attempts to dispatch a {@link Phase#QUEUED} execution through claim, reauthorization, slot
     * acquisition, pre-launch barrier, durable {@link Phase#STARTING} intent commit, and a single
     * backend launch.
     *
     * @param draining {@code true} if the runtime has sealed new launches
     */
    public void tryDispatchQueued(boolean draining) {
        if (draining || !dispatchInFlight.compareAndSet(false, true)) {
            return;
        }
        boolean slotAcquired = false;
        AutoCloseable slotHandle = null;
        try {
            RuntimeRow current = host.journal().row(id);
            if (current == null || current.snapshot().phase() != Phase.QUEUED) {
                return;
            }
            syncSeq(current);
            Instant now = currentUtc();
            Optional<RuntimeRow> claimedOpt = host.journal().claim(
                    id, current.snapshot().revision(), ownerId, now.plusMillis(LEASE_DURATION_MS));
            if (claimedOpt.isEmpty()) {
                return;
            }
            RuntimeRow claimed = claimedOpt.get();
            if (claimed.snapshot().phase() != Phase.QUEUED) {
                return;
            }
            activeEpoch = claimed.epoch();

            if (claimed.stop().isPresent() || cancelledAtBarrier.get()) {
                String reason = claimed.stopCause().orElse("CANCELLED");
                finalizeNeverStarted(claimed, Outcome.CANCELLED, Optional.of(Errors.of(reason, Errors.INTERNAL_TRACE).problem()));
                return;
            }

            Instant queueExpiry = claimed.queuedAt().plusMillis(claimed.spec().queueTimeout().toMillis());
            if (!now.isBefore(queueExpiry) || !now.isBefore(claimed.jobDeadline())) {
                finalizeNeverStarted(claimed, Outcome.TIMED_OUT, Optional.of(Errors.of("DEADLINE_EXCEEDED", Errors.INTERNAL_TRACE).problem()));
                return;
            }

            CallContext refreshed;
            try {
                refreshed = ApprovalChecks.reauthorizeQueued(host.policy(), claimed, backend.mode(), now);
            } catch (ExecutionException ex) {
                String code = ex.problem().code();
                if ("UNAVAILABLE".equals(code) || "BUSY".equals(code)) {
                    return;
                }
                if ("DEADLINE_EXCEEDED".equals(code)) {
                    finalizeNeverStarted(claimed, Outcome.TIMED_OUT, Optional.of(ex.problem()));
                } else {
                    finalizeNeverStarted(claimed, Outcome.FAILED, Optional.of(ex.problem()));
                }
                return;
            }

            if (!admissionQueue.tryAcquire(id, refreshed.subject(), claimed.spec().workspace())) {
                return;
            }
            slotAcquired = true;

            WorkspaceLease lease;
            try {
                lease = host.workspaces().current(claimed.spec().workspace(), refreshed);
                Objects.requireNonNull(lease, "workspaces.current returned null");
                slotHandle = host.workspaces().acquireSlot(claimed.spec(), refreshed);
                Objects.requireNonNull(slotHandle, "workspaces.acquireSlot returned null");
            } catch (Throwable ex) {
                ExecutionException sanitized = Errors.sanitize(ex, "STALE_WORKSPACE", refreshed.traceId());
                if ("BUSY".equals(sanitized.problem().code()) || "UNAVAILABLE".equals(sanitized.problem().code())) {
                    closeSlotQuietly(slotHandle);
                    admissionQueue.release(id, false);
                    slotAcquired = false;
                    return;
                }
                closeSlotQuietly(slotHandle);
                finalizeNeverStarted(claimed, Outcome.FAILED, Optional.of(sanitized.problem()));
                admissionQueue.release(id, false);
                slotAcquired = false;
                return;
            }

            // Re-verify row state right before STARTING intent commit.
            RuntimeRow latest = host.journal().row(id);
            if (latest == null
                    || latest.snapshot().phase() != Phase.QUEUED
                    || latest.epoch() != claimed.epoch()) {
                closeSlotQuietly(slotHandle);
                admissionQueue.release(id, false);
                slotAcquired = false;
                return;
            }
            if (latest.stop().isPresent() || cancelledAtBarrier.get()) {
                closeSlotQuietly(slotHandle);
                String reason = latest.stopCause().orElse("CANCELLED");
                finalizeNeverStarted(latest, Outcome.CANCELLED, Optional.of(Errors.of(reason, refreshed.traceId()).problem()));
                admissionQueue.release(id, false);
                slotAcquired = false;
                return;
            }
            now = currentUtc();
            if (!now.isBefore(queueExpiry) || !now.isBefore(latest.jobDeadline()) || !now.isBefore(refreshed.deadline())) {
                closeSlotQuietly(slotHandle);
                finalizeNeverStarted(latest, Outcome.TIMED_OUT, Optional.of(Errors.of("DEADLINE_EXCEEDED", refreshed.traceId()).problem()));
                admissionQueue.release(id, false);
                slotAcquired = false;
                return;
            }

            // Commit durable STARTING intent before calling backend.start.
            RuntimeRow startingRow = withPhase(latest, Phase.STARTING, Observation.OBSERVED, Optional.empty(), Optional.empty());
            if (!commitWithEvents(latest.snapshot().revision(), startingRow, refreshed.traceId(), List.of(new Changed(Phase.STARTING)))) {
                closeSlotQuietly(slotHandle);
                admissionQueue.release(id, false);
                slotAcquired = false;
                return;
            }
            notifyObservers.run();

            if (cancelledAtBarrier.get()) {
                closeSlotQuietly(slotHandle);
                RuntimeRow postStart = host.journal().row(id);
                if (postStart != null && postStart.snapshot().phase() == Phase.STARTING) {
                    finalizeNeverStarted(postStart, Outcome.CANCELLED, Optional.of(Errors.of("CANCELLED", refreshed.traceId()).problem()));
                }
                admissionQueue.release(id, false);
                slotAcquired = false;
                return;
            }

            activeSlotHandle = slotHandle;
            activeLease = lease;
            activeAuth = refreshed;
            startLeaseRenewal(startingRow.epoch());

            String intentId = id.value();
            Running running;
            try {
                running = backend.start(startingRow.spec(), lease, intentId, refreshed)
                        .toCompletableFuture()
                        .join();
                if (running == null) {
                    throw Errors.of("UNKNOWN", refreshed.traceId());
                }
            } catch (Throwable ex) {
                Throwable root = Errors.unwrap(ex);
                if (root instanceof ExecutionException ee && DEFINITIVE_PRELAUNCH_CODES.contains(ee.problem().code())) {
                    cancelTimers();
                    boolean closeFailed = closeSlotCheckingFailure(slotHandle);
                    activeSlotHandle = null;
                    RuntimeRow cur = host.journal().row(id);
                    if (cur != null && cur.snapshot().phase() != Phase.RECORDED) {
                        finalizeNeverStartedWithCleanup(
                                cur,
                                Outcome.FAILED,
                                closeFailed ? Cleanup.CLEANUP_PENDING : Cleanup.CLEAN,
                                Optional.of(ee.problem()));
                    }
                    admissionQueue.release(id, closeFailed);
                    onSlotReleased.run();
                    return;
                }
                // Ambiguous post-intent failure: seal observation as UNKNOWN, never re-launch!
                markObservationUnknown(startingRow, refreshed.traceId());
                admissionQueue.release(id, true);
                onSlotReleased.run();
                return;
            }

            attachRunning(startingRow, running, refreshed);
            slotAcquired = false;
        } finally {
            dispatchInFlight.set(false);
            if (slotAcquired) {
                closeSlotQuietly(slotHandle);
                admissionQueue.release(id, false);
                onSlotReleased.run();
            }
        }
    }

    /**
     * Handles durable cancellation requests across all lifecycle phases, preserving natural exits
     * and never fabricating {@link Cancellation#STOPPED} from an unproved acknowledgement.
     *
     * @param req validated cancellation request
     * @param ctx authorized caller context
     * @return proven {@link CancelAck}
     */
    public CancelAck cancel(CancelRequest req, CallContext ctx) {
        Objects.requireNonNull(req, "req");
        Objects.requireNonNull(ctx, "ctx");
        cancelledAtBarrier.set(true);
        stateLock.lock();
        try {
            for (int attempt = 0; attempt < 5; attempt++) {
                RuntimeRow row = host.journal().row(id);
                if (row == null) {
                    throw Errors.of("NOT_FOUND", ctx.traceId());
                }
                Phase phase = row.snapshot().phase();
                long rev = row.snapshot().revision();
                if (phase == Phase.RECORDED) {
                    return new CancelAck(Cancellation.ALREADY_FINISHED, rev);
                }
                if (phase == Phase.QUEUED) {
                    RuntimeRow stoppingRow = new RuntimeRow(
                            new ExecutionSnapshot(
                                    id,
                                    rev + 1L,
                                    Phase.FINALIZING,
                                    Observation.OBSERVED,
                                    Optional.empty(),
                                    CursorAccess.ORIGIN,
                                    Optional.empty()),
                            row.spec(),
                            row.grant(),
                            row.owner(),
                            row.epoch(),
                            row.leaseUntil(),
                            row.queuedAt(),
                            Optional.empty(),
                            row.jobDeadline(),
                            Optional.of(req),
                            Optional.of(req.reason()),
                            Optional.empty());
                    if (commitWithEvents(rev, stoppingRow, ctx.traceId(), List.of(new Changed(Phase.FINALIZING)))) {
                        notifyObservers.run();
                        RuntimeRow recorded = finalizeNeverStarted(
                                stoppingRow,
                                Outcome.CANCELLED,
                                Optional.of(Errors.of(req.reason(), ctx.traceId()).problem()));
                        long finalRev = recorded != null ? recorded.snapshot().revision() : rev + 1L;
                        return new CancelAck(Cancellation.STOPPED, finalRev);
                    }
                    continue;
                }
                if (phase == Phase.STARTING) {
                    RuntimeRow updated = new RuntimeRow(
                            new ExecutionSnapshot(
                                    id,
                                    rev + 1L,
                                    Phase.STARTING,
                                    row.snapshot().observation(),
                                    row.snapshot().process(),
                                    CursorAccess.ORIGIN,
                                    Optional.empty()),
                            row.spec(),
                            row.grant(),
                            row.owner(),
                            row.epoch(),
                            row.leaseUntil(),
                            row.queuedAt(),
                            row.startedAt(),
                            row.jobDeadline(),
                            Optional.of(req),
                            Optional.of(req.reason()),
                            row.creationFingerprint());
                    if (EventLog.commit(host.journal(), rev, updated, List.of())) {
                        activeStopCause = req.reason();
                        return new CancelAck(Cancellation.REGISTERED, rev + 1L);
                    }
                    continue;
                }
                if (phase == Phase.RUNNING || phase == Phase.STOPPING) {
                    long targetRev = rev;
                    if (phase == Phase.RUNNING) {
                        RuntimeRow stoppingRow = new RuntimeRow(
                                new ExecutionSnapshot(
                                        id,
                                        rev + 1L,
                                        Phase.STOPPING,
                                        row.snapshot().observation(),
                                        row.snapshot().process(),
                                        CursorAccess.ORIGIN,
                                        Optional.empty()),
                                row.spec(),
                                row.grant(),
                                row.owner(),
                                row.epoch(),
                                row.leaseUntil(),
                                row.queuedAt(),
                                row.startedAt(),
                                row.jobDeadline(),
                                Optional.of(req),
                                Optional.of(req.reason()),
                                row.creationFingerprint());
                        if (!commitWithEvents(rev, stoppingRow, ctx.traceId(), List.of(new Changed(Phase.STOPPING)))) {
                            continue;
                        }
                        targetRev = rev + 1L;
                        notifyObservers.run();
                    }
                    if (activeStopCause == null) {
                        activeStopCause = req.reason();
                    }
                    Running running = activeRunning;
                    if (running == null) {
                        return new CancelAck(Cancellation.UNKNOWN, targetRev);
                    }
                    boolean delivered = sendStopToBackend(running, req.grace());
                    return new CancelAck(delivered ? Cancellation.RECEIVED : Cancellation.UNKNOWN, targetRev);
                }
                if (phase == Phase.FINALIZING) {
                    return new CancelAck(Cancellation.RECEIVED, rev);
                }
            }
            throw Errors.busy(ctx.traceId(), Duration.ofMillis(200));
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Reconciles a post-intent or cleanup-pending execution using {@link ExecutionBackend#recover(String)}
     * without ever launching a new process (XA-E / XA-M / XA-S).
     *
     * @param claimed claimed durable runtime row
     * @return updated runtime row if state changed, otherwise {@code claimed}
     */
    public RuntimeRow recoverPostIntent(RuntimeRow claimed) {
        Objects.requireNonNull(claimed, "claimed");
        syncSeq(claimed);
        Phase phase = claimed.snapshot().phase();
        activeEpoch = claimed.epoch();

        if (phase == Phase.RECORDED) {
            ExecutionReceipt existing = claimed.snapshot().receipt().orElseThrow();
            if (existing.cleanup() == Cleanup.CLEAN) {
                return claimed;
            }
            Recovery rec = safeRecover(id.value());
            if (rec != null && rec.cleanup() == Cleanup.CLEAN) {
                return commitCleanupRevision(claimed, existing);
            }
            return claimed;
        }

        Recovery rec = safeRecover(id.value());
        if (rec == null || rec.observation() == Observation.UNKNOWN) {
            markObservationUnknown(claimed, Errors.INTERNAL_TRACE);
            return host.journal().row(id);
        }
        if (rec.running().isPresent()) {
            Running live = rec.running().get();
            attachRunning(claimed, live, null);
            return host.journal().row(id);
        }
        if (rec.exit().isPresent()) {
            ExitFact exit = rec.exit().get();
            ChannelEnd outEnd = safeFreeze(claimed.epoch(), Channel.STDOUT, false);
            ChannelEnd errEnd = safeFreeze(claimed.epoch(), Channel.STDERR, false);
            Map<Channel, ChannelEnd> channels = new EnumMap<>(Channel.class);
            channels.put(Channel.STDOUT, outEnd);
            channels.put(Channel.STDERR, errEnd);
            PipePumps.DrainSummary drain = new PipePumps.DrainSummary(channels, false, true);
            finalizeAfterExit(claimed, exit, drain, rec.cleanup(), null, null);
            return host.journal().row(id);
        }
        markObservationUnknown(claimed, Errors.INTERNAL_TRACE);
        return host.journal().row(id);
    }

    /**
     * Stops timers and seals the stdin writer when the runtime drains or closes.
     */
    public void shutdownLocal() {
        cancelTimers();
        InputWriter writer = inputWriter;
        if (writer != null) {
            writer.sealUnknown();
        }
    }

    /**
     * Binds live process endpoints, pumps, resource sampling, run deadline timer, and exit
     * observation after {@link ExecutionBackend#start} or {@link ExecutionBackend#recover}.
     */
    private void attachRunning(RuntimeRow row, Running running, CallContext auth) {
        this.activeRunning = running;
        this.activeAuth = auth;
        this.activeEpoch = row.epoch();
        this.sampleOrd = 0L;

        ProcessView view = Objects.requireNonNull(running.view(), "running.view returned null");
        String traceId = auth != null ? auth.traceId() : Errors.INTERNAL_TRACE;

        // Bind stdin immediately (closes stdin for CLOSED mode).
        InputWriter writer = getOrCreateInputWriter(row.spec(), traceId);
        writer.bind(running.stdin());

        // Start independent stdout/stderr drain pumps immediately on handoff.
        PipePumps pumps = new PipePumps(
                id,
                row.epoch(),
                row.spec().output(),
                host.evidence(),
                host.io(),
                host.timers(),
                host.tickerNanos(),
                avail -> appendObservationEvent(avail, traceId),
                gap -> appendObservationEvent(gap, traceId),
                cause -> onPumpFault(cause, running));
        pumps.start(running.stdout(), running.stderr());

        // Commit RUNNING (or STOPPING if cancel raced during STARTING) under CAS retry.
        RuntimeRow runningRow = null;
        boolean alreadyStopping = false;
        for (int attempt = 0; attempt < 5; attempt++) {
            RuntimeRow current = host.journal().row(id);
            if (current == null || current.snapshot().phase() == Phase.RECORDED) {
                return;
            }
            alreadyStopping = current.stop().isPresent() || cancelledAtBarrier.get();
            Phase nextPhase = alreadyStopping ? Phase.STOPPING : Phase.RUNNING;
            RuntimeRow candidate = new RuntimeRow(
                    new ExecutionSnapshot(
                            id,
                            current.snapshot().revision() + 1L,
                            nextPhase,
                            Observation.OBSERVED,
                            Optional.of(view),
                            CursorAccess.ORIGIN,
                            Optional.empty()),
                    current.spec(),
                    current.grant(),
                    current.owner(),
                    current.epoch(),
                    current.leaseUntil(),
                    current.queuedAt(),
                    Optional.of(view.startedAt()),
                    current.jobDeadline(),
                    current.stop(),
                    current.stopCause(),
                    Optional.of(view.processRef()));
            if (commitWithEvents(current.snapshot().revision(), candidate, traceId, List.of(new Changed(nextPhase)))) {
                runningRow = candidate;
                notifyObservers.run();
                break;
            }
        }
        if (runningRow == null) {
            runningRow = host.journal().row(id);
            if (runningRow == null || runningRow.snapshot().phase() == Phase.RECORDED) {
                return;
            }
        }
        final RuntimeRow boundRow = runningRow;

        if (alreadyStopping) {
            Duration grace = boundRow.stop().map(CancelRequest::grace).orElse(Duration.ZERO);
            if (activeStopCause == null) {
                activeStopCause = boundRow.stopCause().orElse("CANCELLED");
            }
            sendStopToBackend(running, grace);
        }

        armRunDeadline(boundRow, running, auth);
        startResourceSampling(boundRow.epoch(), running);

        running.exit().whenComplete((exitFact, exitErr) -> host.io().execute(() -> {
            cancelTimers();
            pumps.armPostExitDeadline();
            PipePumps.DrainSummary drain = pumps.awaitAll().join();
            InputWriter w = inputWriter;
            if (w != null) {
                w.sealUnknown();
            }
            if (exitErr != null || exitFact == null) {
                RuntimeRow latest = host.journal().row(id);
                if (latest != null && latest.snapshot().phase() != Phase.RECORDED) {
                    markObservationUnknown(latest, traceId);
                }
                closeSlotQuietly(activeSlotHandle);
                activeSlotHandle = null;
                activeRunning = null;
                admissionQueue.release(id, true);
                onSlotReleased.run();
                return;
            }
            // Final resource observation sample.
            pollResourceSample(boundRow.epoch(), running);

            Cleanup cleanup;
            try {
                cleanup = Objects.requireNonNull(
                        running.finish().toCompletableFuture().join(), "running.finish returned null");
            } catch (Throwable ex) {
                cleanup = Cleanup.CLEANUP_PENDING;
            }
            RuntimeRow latest = host.journal().row(id);
            if (latest == null || latest.snapshot().phase() == Phase.RECORDED) {
                closeSlotQuietly(activeSlotHandle);
                activeSlotHandle = null;
                activeRunning = null;
                admissionQueue.release(id, cleanup != Cleanup.CLEAN);
                onSlotReleased.run();
                return;
            }
            finalizeAfterExit(latest, exitFact, drain, cleanup, activeLease, auth);
        }));
    }

    /**
     * Executes finalization ordering: collect artifacts under preserved workspace fence if
     * {@code cleanup == CLEAN}, close writer slot, compute process outcome, and atomically commit
     * {@link Phase#RECORDED} with revision-1 receipt.
     */
    private void finalizeAfterExit(
            RuntimeRow row,
            ExitFact exitFact,
            PipePumps.DrainSummary drain,
            Cleanup backendCleanup,
            WorkspaceLease lease,
            CallContext auth) {
        if (!finalizing.compareAndSet(false, true)) {
            return;
        }
        Cleanup finalCleanup = backendCleanup;
        try {
            String traceId = auth != null ? auth.traceId() : Errors.INTERNAL_TRACE;
            RuntimeRow latest = host.journal().row(id);
            if (latest == null || latest.snapshot().phase() == Phase.RECORDED) {
                return;
            }
            if (latest.snapshot().phase() != Phase.FINALIZING) {
                RuntimeRow finRow = withPhase(
                        latest, Phase.FINALIZING, Observation.OBSERVED, latest.snapshot().process(), Optional.empty());
                if (commitWithEvents(latest.snapshot().revision(), finRow, traceId, List.of(new Changed(Phase.FINALIZING)))) {
                    latest = finRow;
                    notifyObservers.run();
                } else {
                    latest = host.journal().row(id);
                    if (latest == null || latest.snapshot().phase() == Phase.RECORDED) {
                        return;
                    }
                }
            }

            List<ResourceSample> summary;
            try {
                summary = host.resources().summary(id);
                if (summary == null) {
                    summary = List.of();
                }
            } catch (Throwable ex) {
                summary = List.of();
            }

            List<Detail> terminalDetails = new ArrayList<>();
            CallContext artCtx = auth != null ? auth : syntheticReadContext(latest, traceId);
            ArtifactCollector.CollectionResult collection = ArtifactCollector.collectAll(
                    host.artifacts(),
                    latest.spec(),
                    lease,
                    finalCleanup,
                    artCtx,
                    manifest -> terminalDetails.add(new Published(manifest)));

            // Close transient workspace slot handle once after collection; close exception -> CLEANUP_PENDING.
            AutoCloseable slot = activeSlotHandle;
            activeSlotHandle = null;
            if (closeSlotCheckingFailure(slot)) {
                finalCleanup = Cleanup.CLEANUP_PENDING;
            }

            OutcomeAndProblem classified = classifyOutcome(latest, exitFact, drain, collection, traceId);
            Instant endedAt = exitFact.endedAt();
            Optional<Instant> startedAt = latest.startedAt();
            if (startedAt.isPresent() && startedAt.get().isAfter(endedAt)) {
                endedAt = startedAt.get();
            }

            String specDigest = ExecutionDigests.spec(latest.spec());
            String evidenceDigest = computeEvidenceDigest(specDigest, drain.channels(), collection.manifests(), finalCleanup);

            ExecutionReceipt receipt = new ExecutionReceipt(
                    EventLog.newRandomId("rcpt-"),
                    1L,
                    id,
                    specDigest,
                    latest.spec().workspace(),
                    latest.grant().policyDigest(),
                    startedAt,
                    endedAt,
                    classified.outcome(),
                    startedAt.isPresent() ? exitFact.exitCode() : OptionalInt.empty(),
                    startedAt.isPresent() ? exitFact.signal() : OptionalInt.empty(),
                    drain.channels(),
                    summary,
                    collection.manifests(),
                    finalCleanup,
                    classified.problem(),
                    evidenceDigest);

            Optional<ProcessView> finalView = latest.snapshot().process().map(pv -> new ProcessView(
                    pv.processRef(),
                    pv.parent(),
                    pv.startedAt(),
                    pv.pid(),
                    false,
                    exitFact.exitCode(),
                    exitFact.signal()));

            terminalDetails.add(new Changed(Phase.RECORDED));
            terminalDetails.add(new Recorded(receipt));
            for (int attempt = 0; attempt < 5; attempt++) {
                RuntimeRow cur = host.journal().row(id);
                if (cur == null || cur.snapshot().phase() == Phase.RECORDED) {
                    break;
                }
                RuntimeRow recordedRow = withPhase(
                        cur, Phase.RECORDED, Observation.OBSERVED, finalView, Optional.of(receipt));
                if (commitWithEvents(cur.snapshot().revision(), recordedRow, traceId, terminalDetails)) {
                    notifyObservers.run();
                    break;
                }
            }
        } finally {
            activeRunning = null;
            finalizing.set(false);
            admissionQueue.release(id, finalCleanup != Cleanup.CLEAN);
            onSlotReleased.run();
        }
    }

    /**
     * Classifies terminal process {@link Outcome} independently of {@link Cleanup}.
     */
    private OutcomeAndProblem classifyOutcome(
            RuntimeRow row,
            ExitFact exit,
            PipePumps.DrainSummary drain,
            ArtifactCollector.CollectionResult collection,
            String traceId) {
        if (drain.outputLimit()) {
            return new OutcomeAndProblem(
                    Outcome.FAILED, Optional.of(Errors.of("OUTPUT_LIMIT", traceId).problem()));
        }
        String cause = activeStopCause != null ? activeStopCause : row.stopCause().orElse(null);
        if (exit.timedOut() || ("DEADLINE_EXCEEDED".equals(cause) && exit.stopped())) {
            return new OutcomeAndProblem(
                    Outcome.TIMED_OUT, Optional.of(Errors.of("DEADLINE_EXCEEDED", traceId).problem()));
        }
        if (exit.stopped() && (row.stop().isPresent() || (cause != null && !"OUTPUT_INCOMPLETE".equals(cause)))) {
            String reason = cause != null ? cause : "CANCELLED";
            return new OutcomeAndProblem(
                    Outcome.CANCELLED, Optional.of(Errors.of(reason, traceId).problem()));
        }
        if (drain.incomplete()) {
            return new OutcomeAndProblem(
                    Outcome.FAILED, Optional.of(Errors.of("OUTPUT_INCOMPLETE", traceId).problem()));
        }
        if (exit.signal().isPresent()) {
            return new OutcomeAndProblem(Outcome.FAILED, Optional.empty());
        }
        if (exit.exitCode().isEmpty() || exit.exitCode().getAsInt() != 0) {
            return new OutcomeAndProblem(Outcome.FAILED, Optional.empty());
        }
        if (collection.requiredFailure().isPresent()) {
            return new OutcomeAndProblem(Outcome.FAILED, collection.requiredFailure());
        }
        return new OutcomeAndProblem(Outcome.SUCCEEDED, Optional.empty());
    }

    /**
     * Commits a terminal {@link Phase#RECORDED} receipt for a never-started execution with empty
     * output channel digests, absent {@code startedAt}/exit/signal, and {@link Cleanup#CLEAN}.
     */
    private RuntimeRow finalizeNeverStarted(RuntimeRow row, Outcome outcome, Optional<Problem> problem) {
        return finalizeNeverStartedWithCleanup(row, outcome, Cleanup.CLEAN, problem);
    }

    /**
     * Commits a terminal {@link Phase#RECORDED} receipt for a never-started execution with explicit
     * cleanup status.
     */
    private RuntimeRow finalizeNeverStartedWithCleanup(
            RuntimeRow row, Outcome outcome, Cleanup cleanup, Optional<Problem> problem) {
        String traceId = problem.map(Problem::traceId).orElse(Errors.INTERNAL_TRACE);
        Map<Channel, ChannelEnd> channels = new EnumMap<>(Channel.class);
        channels.put(Channel.STDOUT, safeFreeze(row.epoch(), Channel.STDOUT, true));
        channels.put(Channel.STDERR, safeFreeze(row.epoch(), Channel.STDERR, true));

        String specDigest = ExecutionDigests.spec(row.spec());
        String evidenceDigest = computeEvidenceDigest(specDigest, channels, List.of(), cleanup);

        ExecutionReceipt receipt = new ExecutionReceipt(
                EventLog.newRandomId("rcpt-"),
                1L,
                id,
                specDigest,
                row.spec().workspace(),
                row.grant().policyDigest(),
                Optional.empty(),
                currentUtc(),
                outcome,
                OptionalInt.empty(),
                OptionalInt.empty(),
                channels,
                List.of(),
                List.of(),
                cleanup,
                problem,
                evidenceDigest);

        List<Detail> details = List.of(new Changed(Phase.RECORDED), new Recorded(receipt));
        for (int attempt = 0; attempt < 5; attempt++) {
            RuntimeRow cur = host.journal().row(id);
            if (cur == null || cur.snapshot().phase() == Phase.RECORDED) {
                return cur;
            }
            RuntimeRow recorded = withPhase(cur, Phase.RECORDED, Observation.OBSERVED, Optional.empty(), Optional.of(receipt));
            if (commitWithEvents(cur.snapshot().revision(), recorded, traceId, details)) {
                notifyObservers.run();
                return recorded;
            }
        }
        return host.journal().row(id);
    }

    /**
     * Appends a higher cleanup revision (revision {@code existing.revision() + 1}) preserving the
     * original process outcome and exit facts without emitting a second {@link Recorded} event
     * (XA-F / XA-S).
     */
    private RuntimeRow commitCleanupRevision(RuntimeRow row, ExecutionReceipt existing) {
        ExecutionReceipt updated = new ExecutionReceipt(
                existing.receiptId(),
                existing.revision() + 1L,
                existing.executionId(),
                existing.specDigest(),
                existing.workspace(),
                existing.policyDigest(),
                existing.startedAt(),
                existing.endedAt(),
                existing.outcome(),
                existing.exitCode(),
                existing.signal(),
                existing.output(),
                existing.summary(),
                existing.artifacts(),
                Cleanup.CLEAN,
                existing.problem(),
                existing.evidenceDigest());
        RuntimeRow nextRow = withPhase(
                row, Phase.RECORDED, Observation.OBSERVED, row.snapshot().process(), Optional.of(updated));
        if (EventLog.commit(host.journal(), row.snapshot().revision(), nextRow, List.of())) {
            admissionQueue.unsealWorkspace(row.spec().workspace());
            notifyObservers.run();
            onSlotReleased.run();
            return nextRow;
        }
        return host.journal().row(id);
    }

    /** Marks a post-intent execution as {@link Observation#UNKNOWN} without altering phase. */
    private void markObservationUnknown(RuntimeRow row, String traceId) {
        RuntimeRow unknownRow = withPhase(
                row,
                row.snapshot().phase(),
                Observation.UNKNOWN,
                row.snapshot().process(),
                row.snapshot().receipt());
        if (commitWithEvents(row.snapshot().revision(), unknownRow, traceId, List.of(new Fault(Errors.of("UNKNOWN", traceId).problem())))) {
            notifyObservers.run();
        }
    }

    /** Handles pump-triggered {@code OUTPUT_LIMIT} or {@code OUTPUT_INCOMPLETE} stop requests. */
    private void onPumpFault(String cause, Running running) {
        if (activeStopCause == null || "OUTPUT_LIMIT".equals(cause)) {
            activeStopCause = cause;
        }
        sendStopToBackend(running, Duration.ZERO);
    }

    /** Sends an idempotent stop request to {@code running} within {@code grace}. */
    private boolean sendStopToBackend(Running running, Duration grace) {
        if (stopSentToBackend) {
            return true;
        }
        stopSentToBackend = true;
        InputWriter writer = inputWriter;
        if (writer != null) {
            writer.closeInput();
        }
        try {
            running.stop(grace);
            return true;
        } catch (Throwable ex) {
            return false;
        }
    }

    /** Arms the monotonic run-deadline timer capped by the earliest of runTimeout, jobDeadline, and authority. */
    private void armRunDeadline(RuntimeRow row, Running running, CallContext auth) {
        long nowMs = host.utc().millis();
        long runMs = row.spec().runTimeout().toMillis();
        long jobRemainingMs = Math.max(1L, row.jobDeadline().toEpochMilli() - nowMs);
        long budgetMs = Math.min(runMs, jobRemainingMs);
        if (auth != null) {
            long authRemainingMs = Math.max(1L, auth.deadline().toEpochMilli() - nowMs);
            budgetMs = Math.min(budgetMs, authRemainingMs);
        }
        deadlineTimer = host.timers().schedule(
                () -> host.io().execute(() -> {
                    if (activeStopCause == null) {
                        activeStopCause = "DEADLINE_EXCEEDED";
                    }
                    sendStopToBackend(running, Duration.ZERO);
                }),
                budgetMs,
                TimeUnit.MILLISECONDS);
    }

    /** Starts the 10-second owner lease renewal timer; stops local work on lease loss. */
    private void startLeaseRenewal(long epoch) {
        leaseTimer = host.timers().scheduleAtFixedRate(
                () -> host.io().execute(() -> {
                    if (leaseLost) {
                        return;
                    }
                    RuntimeRow cur = host.journal().row(id);
                    if (cur == null || cur.snapshot().phase() == Phase.RECORDED) {
                        cancelTimers();
                        return;
                    }
                    if (cur.epoch() != epoch) {
                        leaseLost = true;
                        shutdownLocal();
                        return;
                    }
                    Instant until = currentUtc().plusMillis(LEASE_DURATION_MS);
                    Optional<RuntimeRow> renewed = host.journal().claim(
                            id, cur.snapshot().revision(), ownerId, until);
                    if (renewed.isEmpty()) {
                        leaseLost = true;
                        shutdownLocal();
                    }
                }),
                LEASE_RENEW_INTERVAL_MS,
                LEASE_RENEW_INTERVAL_MS,
                TimeUnit.MILLISECONDS);
    }

    /** Starts 1-second periodic resource sampling while the process is active. */
    private void startResourceSampling(long epoch, Running running) {
        sampleTimer = host.timers().scheduleAtFixedRate(
                () -> host.io().execute(() -> pollResourceSample(epoch, running)),
                SAMPLE_INTERVAL_MS,
                SAMPLE_INTERVAL_MS,
                TimeUnit.MILLISECONDS);
    }

    /** Polls {@link io.github.izuloom.korda.execution.ResourceObserver#sample} with sequential ordinal. */
    private synchronized void pollResourceSample(long epoch, Running running) {
        if (leaseLost || epoch != activeEpoch) {
            return;
        }
        try {
            ProcessView pv = running.view();
            long ord = ++sampleOrd;
            ResourceSample sample = host.resources().sample(id, epoch, ord, pv);
            if (sample != null) {
                String traceId = activeAuth != null ? activeAuth.traceId() : Errors.INTERNAL_TRACE;
                appendObservationEvent(new Sampled(sample), traceId);
            }
        } catch (Throwable ignored) {
            // Sampling failure never terminates an active process
        }
    }

    /** Appends an observation event ({@link OutputAvailable}, {@link OutputGap}, or {@link Sampled}). */
    private void appendObservationEvent(Detail detail, String traceId) {
        stateLock.lock();
        try {
            RuntimeRow row = host.journal().row(id);
            if (row == null || row.snapshot().phase() == Phase.RECORDED) {
                return;
            }
            RuntimeRow samePhase = withPhase(
                    row,
                    row.snapshot().phase(),
                    row.snapshot().observation(),
                    row.snapshot().process(),
                    Optional.empty());
            if (commitWithEvents(row.snapshot().revision(), samePhase, traceId, List.of(detail))) {
                notifyObservers.run();
            }
        } finally {
            stateLock.unlock();
        }
    }

    /** Freezes one channel on {@code host.evidence()}, returning an empty sealed record on fallback. */
    private ChannelEnd safeFreeze(long epoch, Channel channel, boolean eof) {
        try {
            ChannelEnd end = host.evidence().freeze(id, epoch, channel, eof);
            if (end != null) {
                return end;
            }
        } catch (Throwable ignored) {
            // Fall through to empty sealed record
        }
        return new ChannelEnd(0L, 0L, !eof, eof, Validation.EMPTY_SHA256, Validation.EMPTY_SHA256);
    }

    /** Calls {@link ExecutionBackend#recover(String)} safely, returning {@code null} on error. */
    private Recovery safeRecover(String intentId) {
        try {
            return backend.recover(intentId).toCompletableFuture().join();
        } catch (Throwable ex) {
            return null;
        }
    }

    /** Cancels all per-execution scheduled timers. */
    private void cancelTimers() {
        ScheduledFuture<?> lt = leaseTimer;
        if (lt != null) {
            lt.cancel(false);
            leaseTimer = null;
        }
        ScheduledFuture<?> dt = deadlineTimer;
        if (dt != null) {
            dt.cancel(false);
            deadlineTimer = null;
        }
        ScheduledFuture<?> st = sampleTimer;
        if (st != null) {
            st.cancel(false);
            sampleTimer = null;
        }
    }

    /** Synchronizes the local sequence counter once when adopting an existing durable row. */
    private void syncSeq(RuntimeRow row) {
        if (seqInitialized.compareAndSet(false, true)) {
            long minNext = row.snapshot().revision() + 1L;
            nextEventSeq.accumulateAndGet(minNext, Math::max);
        }
    }

    /**
     * Builds contiguous schema-1 events starting at the current sequence watermark, commits via
     * journal CAS, and advances {@code nextEventSeq} only when CAS succeeds.
     */
    private boolean commitWithEvents(
            long expectedRevision, RuntimeRow nextRow, String traceId, List<Detail> details) {
        stateLock.lock();
        try {
            long baseSeq = nextEventSeq.get();
            Instant now = currentUtc();
            List<ExecutionEvent> events = new ArrayList<>(details.size());
            for (int i = 0; i < details.size(); i++) {
                events.add(EventLog.newEvent(
                        id, baseSeq + i, now, traceId, Optional.empty(), details.get(i)));
            }
            if (EventLog.commit(host.journal(), expectedRevision, nextRow, events)) {
                nextEventSeq.set(baseSeq + details.size());
                return true;
            }
            return false;
        } finally {
            stateLock.unlock();
        }
    }

    /** Returns a copy of {@code row} with incremented revision and updated snapshot fields. */
    private static RuntimeRow withPhase(
            RuntimeRow row,
            Phase phase,
            Observation observation,
            Optional<ProcessView> process,
            Optional<ExecutionReceipt> receipt) {
        ExecutionSnapshot nextSnap = new ExecutionSnapshot(
                row.snapshot().id(),
                row.snapshot().revision() + 1L,
                phase,
                observation,
                process,
                CursorAccess.ORIGIN,
                receipt);
        return new RuntimeRow(
                nextSnap,
                row.spec(),
                row.grant(),
                row.owner(),
                row.epoch(),
                row.leaseUntil(),
                row.queuedAt(),
                row.startedAt(),
                row.jobDeadline(),
                row.stop(),
                row.stopCause(),
                row.creationFingerprint());
    }

    /** Computes a deterministic SHA-256 evidence digest binding terminal outputs, artifacts, and cleanup. */
    private static String computeEvidenceDigest(
            String specDigest,
            Map<Channel, ChannelEnd> channels,
            List<ArtifactManifest> artifacts,
            Cleanup cleanup) {
        StringBuilder sb = new StringBuilder(256);
        sb.append(specDigest)
                .append('|')
                .append(channels.get(Channel.STDOUT).observedDigest())
                .append('|')
                .append(channels.get(Channel.STDERR).observedDigest())
                .append('|')
                .append(cleanup.name());
        for (ArtifactManifest m : artifacts) {
            sb.append('|').append(m.artifactId()).append(':').append(m.version()).append(':').append(m.blob().digest());
        }
        return ExecutionCodec.sha256Hex(Validation.encodeStrictUtf8(sb.toString(), "evidence"));
    }

    /** Builds a minimal non-privileged context when finalizing recovered work without a live caller. */
    private CallContext syntheticReadContext(RuntimeRow row, String traceId) {
        return new CallContext(
                row.owner(),
                Set.of(),
                traceId,
                EventLog.newRandomId("rq-"),
                row.jobDeadline(),
                row.grant().authorizationRef());
    }

    /** Closes {@code slot} ignoring errors. */
    private static void closeSlotQuietly(AutoCloseable slot) {
        if (slot != null) {
            try {
                slot.close();
            } catch (Throwable ignored) {
                // Best-effort cleanup
            }
        }
    }

    /** Closes {@code slot} and returns {@code true} if closing threw an exception. */
    private static boolean closeSlotCheckingFailure(AutoCloseable slot) {
        if (slot == null) {
            return false;
        }
        try {
            slot.close();
            return false;
        } catch (Throwable ex) {
            return true;
        }
    }

    /** Returns the current UTC instant truncated to whole milliseconds. */
    private Instant currentUtc() {
        return Instant.ofEpochMilli(host.utc().millis());
    }

    /** Pair of terminal outcome and optional sanitized problem. */
    private record OutcomeAndProblem(Outcome outcome, Optional<Problem> problem) {}
}
