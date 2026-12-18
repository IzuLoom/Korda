package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.CallContext;
import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.LeaseId;
import io.github.izuloom.korda.workspace.ReleaseMode;
import io.github.izuloom.korda.workspace.ReleaseResult;
import io.github.izuloom.korda.workspace.RootPin;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceException;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import io.github.izuloom.korda.workspace.WorkspaceRequest;
import io.github.izuloom.korda.workspace.WorkspaceView;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Coordinates per-slot serial mailboxes, global idempotency reservations, lease lookup indexes,
 * crash recovery, and lifecycle transitions for one {@link LocalWorkspaceHost}.
 *
 * <p>Bounded to at most 64 queued tasks per slot and 4096 queued tasks host-wide. No
 * {@link HostGuard} callback is ever invoked while holding the host-global mutex.
 */
public final class LeaseCoordinator {
    /** Maximum queued operations permitted per slot mailbox. */
    public static final int MAX_SLOT_QUEUE = 64;

    /** Maximum queued operations permitted across the entire host. */
    public static final int MAX_HOST_QUEUE = 4096;

    /** Replay tombstone and release receipt retention window (24 hours in ms). */
    public static final long RETENTION_MILLIS = 86_400_000L;

    private final Path privateBase;
    private final Path controlDir;
    private final Path slotsDir;
    private final Path jobsDir;
    private final String baseIdentity;
    private final TargetRef target;
    private final HostGuard guard;
    private final Clock utc;
    private final LongSupplier tickerNanos;
    private final Executor io;
    private final SlotRegistry registry;
    private final SecureRandom random;
    private final HostLifecycleView lifecycle;

    private final ReentrantLock hostMutex = new ReentrantLock();
    private final Condition idleCondition = hostMutex.newCondition();
    private final Map<String, SlotActor> actors = new HashMap<>();
    private final Map<String, String> leaseToSlot = new HashMap<>();
    private final Map<String, KeyReservation> keyIndex = new HashMap<>();
    private int totalQueued;
    private int activeActors;

    /**
     * Constructs a lease coordinator bound to one exclusively locked host base.
     *
     * @param privateBase validated absolute base path
     * @param baseIdentity verified base root identity
     * @param target host target tuple
     * @param guard host policy, identity, safety, quiescence, and persistence guard
     * @param utc UTC wall clock
     * @param tickerNanos monotonic nanosecond clock
     * @param io bounded I/O executor
     * @param registry control-plane registry and request store
     * @param lifecycle callback inspecting host lifecycle state
     */
    public LeaseCoordinator(
            Path privateBase,
            String baseIdentity,
            TargetRef target,
            HostGuard guard,
            Clock utc,
            LongSupplier tickerNanos,
            Executor io,
            SlotRegistry registry,
            HostLifecycleView lifecycle) {
        this.privateBase = Objects.requireNonNull(privateBase, "privateBase");
        this.controlDir = privateBase.resolve("control");
        this.slotsDir = controlDir.resolve("slots");
        this.jobsDir = privateBase.resolve("jobs");
        this.baseIdentity = MappingCodec.validateIdentity(baseIdentity);
        this.target = Objects.requireNonNull(target, "target");
        this.guard = Objects.requireNonNull(guard, "guard");
        this.utc = Objects.requireNonNull(utc, "utc");
        this.tickerNanos = Objects.requireNonNull(tickerNanos, "tickerNanos");
        this.io = Objects.requireNonNull(io, "io");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.random = new SecureRandom();
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
    }

    /**
     * Performs full startup recovery from {@code control/registry.log}, {@code control/slots/},
     * and {@code control/requests/}: validates headers and hash chains, adopts header-only
     * unregistered crash files, reconciles interrupted {@code PREPARING} frames, revokes stale
     * {@code ACTIVE} leases, retries safe non-quarantined cleanup, and rebuilds all indexes.
     *
     * @param traceId correlation trace ID
     */
    public void recoverAll(String traceId) {
        Map<String, SlotRegistry.RegistrySlotState> regSlots = registry.loadAndVerify(traceId);

        // Scan control/slots/ for missing or unregistered slot files.
        Set<String> onDiskSlots = new HashSet<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(slotsDir)) {
            for (Path entry : ds) {
                Path fn = entry.getFileName();
                if (fn == null) {
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }
                String name = fn.toString();
                if (!name.endsWith(".log") || name.length() != 68) {
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }
                String slotHex = name.substring(0, 64);
                try {
                    SegmentRules.requireHex64(slotHex, "slotHex");
                } catch (IllegalArgumentException ex) {
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }
                onDiskSlots.add(slotHex);
            }
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }

        // Every registered slot must have a slot log on disk.
        for (String regHex : regSlots.keySet()) {
            if (!onDiskSlots.contains(regHex)) {
                throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
            }
        }

        // Any unregistered slot file must be a valid header-only file; adopt it into registry.log.
        Map<String, SlotRegistry.RegistrySlotState> allRegSlots = new LinkedHashMap<>(regSlots);
        for (String diskHex : onDiskSlots) {
            if (!allRegSlots.containsKey(diskHex)) {
                byte[] slotDigest = MappingCodec.fromHex64(diskHex);
                Path file = slotsDir.resolve(diskHex + ".log");
                if (!SlotLog.isValidHeaderOnly(file, baseIdentity, target, slotDigest)) {
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }
                registry.appendRegister(slotDigest, traceId);
                allRegSlots.put(diskHex, new SlotRegistry.RegistrySlotState(diskHex, slotDigest, 0L, null));
            }
        }

        long nowMillis = utcMillis();
        Map<String, SlotActor> recoveredActors = new HashMap<>();
        Map<String, String> recoveredLeaseToSlot = new HashMap<>();
        Map<String, KeyReservation> recoveredKeys = new HashMap<>();

        for (SlotRegistry.RegistrySlotState regState : allRegSlots.values()) {
            String slotHex = regState.slotHex();
            byte[] slotDigest = regState.slotDigest();
            SlotLog log = new SlotLog(slotsDir, baseIdentity, target, slotDigest, guard);
            RecoveredState.SlotRecord rec = log.loadAndVerify(traceId);

            // Reconcile registry ADVANCE against slot head.
            RecoveredState.SlotSnapshot snap = rec.headSnapshot();
            int headTag = rec.headTag();

            if (snap == null) {
                if (regState.generation() != 0L) {
                    // Header-only slot beneath ADVANCE -> corruption / rollback!
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }
            } else {
                WorkspaceRequest req = registry.loadRequest(snap.requestDigest(), traceId);
                verifyRequestBinding(req, slotDigest, snap.generationWatermark(), traceId);

                // Verify all referenced release entry requests also exist and decode cleanly.
                for (RecoveredState.ReleaseEntry rel : snap.releaseEntries()) {
                    WorkspaceRequest relReq = registry.loadRequest(rel.requestDigest(), traceId);
                    if (!relReq.ref().target().equals(target)
                            || !Arrays.equals(MappingCodec.slotDigest(target, relReq.ref().workspaceId()), slotDigest)) {
                        throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                    }
                }

                if (regState.generation() == snap.generationWatermark()) {
                    if (regState.requestDigest() == null
                            || !Arrays.equals(regState.requestDigest(), snap.requestDigest())) {
                        throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                    }
                } else if (headTag == MappingCodec.TAG_PREPARING
                        && snap.generationWatermark() > regState.generation()) {
                    // Interrupted PREPARING before ADVANCE: verify no generation dir exists, force missing ADVANCE!
                    Path genDir = jobsDir.resolve(slotHex).resolve(Long.toString(snap.generationWatermark()));
                    if (Files.exists(genDir, LinkOption.NOFOLLOW_LINKS)) {
                        throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                    }
                    registry.appendAdvance(slotDigest, snap.generationWatermark(), snap.requestDigest(), traceId);
                } else {
                    // Any other mismatch seals the base!
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }

                // Reconcile non-terminal states on restart.
                snap = recoverSlotState(slotHex, log, req, headTag, snap, nowMillis, traceId);
                headTag = log.headTag();
            }

            SlotActor actor = new SlotActor(slotHex, slotDigest, log, true);
            if (snap != null) {
                // Rebuild lease lookup and global replay key indexes.
                if (recoveredLeaseToSlot.containsKey(snap.leaseId())
                        && !recoveredLeaseToSlot.get(snap.leaseId()).equals(slotHex)) {
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }
                recoveredLeaseToSlot.put(snap.leaseId(), slotHex);
                for (RecoveredState.ReleaseEntry rel : snap.releaseEntries()) {
                    String prev = recoveredLeaseToSlot.putIfAbsent(rel.leaseId(), slotHex);
                    if (prev != null && !prev.equals(slotHex)) {
                        throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                    }
                }
                for (RecoveredState.ReplayEntry re : snap.replayEntries()) {
                    if (re.retainedUntilMillis() > nowMillis) {
                        String keyHex = MappingCodec.toHex(re.keyDigest());
                        if (recoveredKeys.containsKey(keyHex)) {
                            // Duplicate unexpired replay key across slots blocks admission!
                            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                        }
                        recoveredKeys.put(keyHex, new KeyReservation(slotHex, re.opDigest(), re.retainedUntilMillis(), null));
                    }
                }
            }
            recoveredActors.put(slotHex, actor);
        }

        hostMutex.lock();
        try {
            actors.clear();
            actors.putAll(recoveredActors);
            leaseToSlot.clear();
            leaseToSlot.putAll(recoveredLeaseToSlot);
            keyIndex.clear();
            keyIndex.putAll(recoveredKeys);
        } finally {
            hostMutex.unlock();
        }
    }

    /**
     * Reconciles one non-empty slot during startup recovery: revokes {@code ACTIVE} leases, cleans
     * verified {@code PREPARING}/{@code MAKING}/{@code REVOKING}/non-quarantined
     * {@code CLEANUP_PENDING} trees, and preserves explicit quarantine and watermarks.
     *
     * @param slotHex hex slot digest
     * @param log slot log
     * @param req verified current request
     * @param headTag current head tag
     * @param snap current head snapshot
     * @param nowMillis current UTC millis
     * @param traceId correlation trace ID
     * @return resulting head snapshot after recovery transitions
     */
    private RecoveredState.SlotSnapshot recoverSlotState(
            String slotHex,
            SlotLog log,
            WorkspaceRequest req,
            int headTag,
            RecoveredState.SlotSnapshot snap,
            long nowMillis,
            String traceId) {
        if (headTag == MappingCodec.TAG_RELEASED) {
            return snap;
        }
        if (snap.explicitQuarantine()) {
            if (headTag != MappingCodec.TAG_CLEANUP_PENDING) {
                List<RecoveredState.ReleaseEntry> releases = upsertReleaseEntry(
                        snap.releaseEntries(), snap.leaseId(), snap.requestDigest(), snap.subject(),
                        safeAddMillis(nowMillis, RETENTION_MILLIS), ReleaseResult.CLEANUP_PENDING);
                RecoveredState.SlotSnapshot next = withState(snap, true, releases);
                if (headTag != MappingCodec.TAG_REVOKING) {
                    log.append(MappingCodec.TAG_REVOKING, next, traceId);
                }
                log.append(MappingCodec.TAG_CLEANUP_PENDING, next, traceId);
                return next;
            }
            return snap;
        }

        // Non-quarantined PREPARING, MAKING, ACTIVE, REVOKING, or CLEANUP_PENDING:
        // Force REVOKING first (recording release entry), then attempt verified cleanup.
        List<RecoveredState.ReleaseEntry> revokingReleases = upsertReleaseEntry(
                snap.releaseEntries(), snap.leaseId(), snap.requestDigest(), snap.subject(),
                safeAddMillis(nowMillis, RETENTION_MILLIS), ReleaseResult.CLEANUP_PENDING);
        RecoveredState.SlotSnapshot revokingSnap = withState(snap, false, revokingReleases);
        if (headTag != MappingCodec.TAG_REVOKING) {
            log.append(MappingCodec.TAG_REVOKING, revokingSnap, traceId);
        }

        Path slotJobsDir = jobsDir.resolve(slotHex);
        ReleaseResult result;
        if (snap.identities().isEmpty() && !Files.exists(slotJobsDir, LinkOption.NOFOLLOW_LINKS)) {
            result = ReleaseResult.RELEASED;
        } else if (!Files.exists(slotJobsDir, LinkOption.NOFOLLOW_LINKS)) {
            // Recorded identities existed but slotJobsDir disappeared -> ambiguous!
            result = ReleaseResult.CLEANUP_PENDING;
        } else {
            result = TreeReaper.reap(
                    slotJobsDir, snap.generationWatermark(), req.ref(), snap.identities(), guard, traceId);
        }

        List<RecoveredState.ReleaseEntry> finalReleases = upsertReleaseEntry(
                revokingSnap.releaseEntries(), snap.leaseId(), snap.requestDigest(), snap.subject(),
                safeAddMillis(nowMillis, RETENTION_MILLIS), result);
        RecoveredState.SlotSnapshot finalSnap = withState(revokingSnap, false, finalReleases);
        int finalTag = result == ReleaseResult.RELEASED
                ? MappingCodec.TAG_RELEASED
                : MappingCodec.TAG_CLEANUP_PENDING;
        log.append(finalTag, finalSnap, traceId);
        return finalSnap;
    }

    /**
     * Submits an asynchronous {@code acquire} operation onto the target slot's serial mailbox.
     *
     * @param authority bound session authority
     * @param request validated acquisition request
     * @param ctx call context
     * @return observer-safe {@link CompletionStage}
     */
    public CompletionStage<WorkspaceLease> acquire(
            CallContext authority,
            WorkspaceRequest request,
            CallContext ctx) {
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(ctx, "ctx");

        String traceId = ctx.traceId();
        WorkspaceException stateErr = lifecycle.checkOpenError(traceId);
        if (stateErr != null) {
            return CompletableFuture.failedFuture(stateErr);
        }
        if (!request.ref().target().equals(target) || !GrantIndex.isAttenuation(authority, ctx)) {
            return CompletableFuture.failedFuture(WorkspaceException.of("ACCESS_DENIED", traceId));
        }

        byte[] slotDigest = MappingCodec.slotDigest(target, request.ref().workspaceId());
        String slotHex = MappingCodec.toHex(slotDigest);
        byte[] requestBytes = MappingCodec.encodeRequest(request);
        byte[] requestDigest = MappingCodec.sha256(requestBytes);
        byte[] keyDigest = MappingCodec.sha256(
                MappingCodec.encodeReplayKeyPreimage(ctx.subject(), target, ctx.idempotencyKey(), "acquire"));
        String keyHex = MappingCodec.toHex(keyDigest);

        // Fast-path join ONLY for identical authorized in-flight operations is handled safely
        // by verifying policy first inside the worker, or joining an already-started op after
        // authorization. Enqueue on the slot mailbox so backpressure (64/slot, 4096/host) applies
        // synchronously at submission time.
        CompletableFuture<WorkspaceLease> master = new CompletableFuture<>();
        boolean enqueued = enqueueSlotTask(slotHex, slotDigest, master, traceId, () ->
                executeAcquire(slotHex, slotDigest, authority, request, requestBytes, requestDigest, keyDigest, keyHex, ctx, master));
        if (!enqueued) {
            WorkspaceException err = lifecycle.checkOpenError(traceId);
            return CompletableFuture.failedFuture(err != null ? err : WorkspaceException.of("BUSY", traceId));
        }
        return isolatedObserver(master);
    }

    /**
     * Submits an asynchronous {@code describe} operation onto the target slot's serial mailbox.
     *
     * @param authority bound session authority
     * @param ref workspace reference
     * @param ctx call context
     * @return observer-safe {@link CompletionStage}
     */
    public CompletionStage<WorkspaceView> describe(
            CallContext authority,
            WorkspaceRef ref,
            CallContext ctx) {
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(ctx, "ctx");

        String traceId = ctx.traceId();
        WorkspaceException stateErr = lifecycle.checkOpenError(traceId);
        if (stateErr != null) {
            return CompletableFuture.failedFuture(stateErr);
        }
        if (!ref.target().equals(target) || !GrantIndex.isAttenuation(authority, ctx)) {
            return CompletableFuture.failedFuture(WorkspaceException.of("ACCESS_DENIED", traceId));
        }

        byte[] slotDigest = MappingCodec.slotDigest(target, ref.workspaceId());
        String slotHex = MappingCodec.toHex(slotDigest);
        CompletableFuture<WorkspaceView> master = new CompletableFuture<>();
        boolean enqueued = enqueueSlotTask(slotHex, slotDigest, master, traceId, () ->
                executeDescribe(slotHex, authority, ref, ctx, master));
        if (!enqueued) {
            WorkspaceException err = lifecycle.checkOpenError(traceId);
            return CompletableFuture.failedFuture(err != null ? err : WorkspaceException.of("BUSY", traceId));
        }
        return isolatedObserver(master);
    }

    /**
     * Submits an asynchronous {@code renew} operation targeting the slot owning {@code id}.
     *
     * @param authority bound session authority
     * @param id active lease lookup token
     * @param ttl validated whole-millisecond TTL
     * @param ctx call context
     * @return observer-safe {@link CompletionStage}
     */
    public CompletionStage<WorkspaceLease> renew(
            CallContext authority,
            LeaseId id,
            Duration ttl,
            CallContext ctx) {
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(id, "id");
        SegmentRules.requireTtl(ttl);
        Objects.requireNonNull(ctx, "ctx");

        String traceId = ctx.traceId();
        WorkspaceException stateErr = lifecycle.checkOpenError(traceId);
        if (stateErr != null) {
            return CompletableFuture.failedFuture(stateErr);
        }
        if (!GrantIndex.isAttenuation(authority, ctx)) {
            return CompletableFuture.failedFuture(WorkspaceException.of("ACCESS_DENIED", traceId));
        }

        String slotHex = lookupLeaseSlot(id.value());
        if (slotHex == null) {
            return CompletableFuture.failedFuture(WorkspaceException.of("ACCESS_DENIED", traceId));
        }

        byte[] slotDigest = MappingCodec.fromHex64(slotHex);
        CompletableFuture<WorkspaceLease> master = new CompletableFuture<>();
        boolean enqueued = enqueueSlotTask(slotHex, slotDigest, master, traceId, () ->
                executeRenew(slotHex, authority, id, ttl, ctx, master));
        if (!enqueued) {
            WorkspaceException err = lifecycle.checkOpenError(traceId);
            return CompletableFuture.failedFuture(err != null ? err : WorkspaceException.of("BUSY", traceId));
        }
        return isolatedObserver(master);
    }

    /**
     * Submits an asynchronous {@code release} operation using the bound session authority.
     *
     * @param authority bound session authority
     * @param id lease lookup token
     * @param mode requested release mode
     * @return observer-safe {@link CompletionStage}
     */
    public CompletionStage<ReleaseResult> release(
            CallContext authority,
            LeaseId id,
            ReleaseMode mode) {
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(mode, "mode");

        String traceId = authority.traceId();
        WorkspaceException stateErr = lifecycle.checkOpenError(traceId);
        if (stateErr != null) {
            return CompletableFuture.failedFuture(stateErr);
        }

        String slotHex = lookupLeaseSlot(id.value());
        if (slotHex == null) {
            return CompletableFuture.failedFuture(WorkspaceException.of("ACCESS_DENIED", traceId));
        }

        byte[] slotDigest = MappingCodec.fromHex64(slotHex);
        CompletableFuture<ReleaseResult> master = new CompletableFuture<>();
        boolean enqueued = enqueueSlotTask(slotHex, slotDigest, master, traceId, () ->
                executeRelease(slotHex, authority, id, mode, master));
        if (!enqueued) {
            WorkspaceException err = lifecycle.checkOpenError(traceId);
            return CompletableFuture.failedFuture(err != null ? err : WorkspaceException.of("BUSY", traceId));
        }
        return isolatedObserver(master);
    }

    /**
     * Submits an asynchronous {@code pin} operation validating the live lease snapshot, authority,
     * exclusive fence, and recorded root identities before returning a {@link PinnedRoot}.
     *
     * @param lease active lease snapshot
     * @param ctx call context attenuating the lease's original authority
     * @return observer-safe {@link CompletionStage}
     */
    public CompletionStage<RootPin> pin(WorkspaceLease lease, CallContext ctx) {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(ctx, "ctx");

        String traceId = ctx.traceId();
        WorkspaceException stateErr = lifecycle.checkOpenError(traceId);
        if (stateErr != null) {
            return CompletableFuture.failedFuture(stateErr);
        }
        if (!lease.ref().target().equals(target)) {
            return CompletableFuture.failedFuture(WorkspaceException.of("ACCESS_DENIED", traceId));
        }

        String slotHex = lookupLeaseSlot(lease.id().value());
        if (slotHex == null) {
            return CompletableFuture.failedFuture(WorkspaceException.of("ACCESS_DENIED", traceId));
        }

        byte[] slotDigest = MappingCodec.fromHex64(slotHex);
        CompletableFuture<RootPin> master = new CompletableFuture<>();
        boolean enqueued = enqueueSlotTask(slotHex, slotDigest, master, traceId, () ->
                executePin(slotHex, lease, ctx, master));
        if (!enqueued) {
            WorkspaceException err = lifecycle.checkOpenError(traceId);
            return CompletableFuture.failedFuture(err != null ? err : WorkspaceException.of("BUSY", traceId));
        }
        // A pin has exactly one owner. Cancellation or timeout can win between admission and
        // delivery, leaving nobody to close the pin. Preserve the underlying lease either way.
        CompletableFuture<RootPin> observer = new CompletableFuture<>();
        master.whenComplete((pin, error) -> {
            if (error != null) {
                observer.completeExceptionally(error);
            } else if (!observer.complete(pin)) {
                pin.close();
            }
        });
        return observer;
    }

    /**
     * Invalidates all open pins, fails queued tasks that have not yet started, and waits on the
     * calling management thread until all in-flight slot mailbox executions have returned.
     */
    public void shutdownAndAwaitDrain() {
        List<SlotActor> snapshot;
        hostMutex.lock();
        try {
            snapshot = new ArrayList<>(actors.values());
        } finally {
            hostMutex.unlock();
        }

        // Invalidate all active pins and wake any release waiting on a pin condition.
        for (SlotActor actor : snapshot) {
            PinnedRoot pin;
            actor.ioLock.lock();
            try {
                pin = actor.activePin;
                actor.pinClosedCondition.signalAll();
            } finally {
                actor.ioLock.unlock();
            }
            if (pin != null) {
                pin.invalidate();
            }
        }

        // Wait until all active actors finish running and all queues drain.
        hostMutex.lock();
        try {
            boolean interrupted = false;
            while (activeActors > 0 || totalQueued > 0) {
                try {
                    idleCondition.await(25, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        } finally {
            hostMutex.unlock();
        }
    }

    /**
     * Compacts the slot log for {@code workspaceId} synchronously via its slot mailbox (used for
     * compaction verification and maintenance).
     *
     * @param workspaceId workspace identifier
     * @param traceId correlation trace ID
     * @return stage completing when compaction finishes
     */
    public CompletionStage<Void> compactSlot(String workspaceId, String traceId) {
        byte[] slotDigest = MappingCodec.slotDigest(target, workspaceId);
        String slotHex = MappingCodec.toHex(slotDigest);
        CompletableFuture<Void> done = new CompletableFuture<>();
        boolean enqueued = enqueueSlotTask(slotHex, slotDigest, done, traceId, () -> {
            try {
                SlotActor actor = getActor(slotHex);
                if (actor != null && actor.registered) {
                    actor.log.compact(traceId);
                }
                done.complete(null);
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        });
        if (!enqueued) {
            return CompletableFuture.failedFuture(WorkspaceException.of("BUSY", traceId));
        }
        return isolatedObserver(done);
    }

    /**
     * Returns diagnostic counters (open pins, open channels, queued tasks, active actors) for
     * resource-leak verification.
     *
     * @return immutable snapshot of runtime counts
     */
    public RuntimeCounters counters() {
        List<SlotActor> snapshot;
        int queued;
        int active;
        hostMutex.lock();
        try {
            snapshot = new ArrayList<>(actors.values());
            queued = totalQueued;
            active = activeActors;
        } finally {
            hostMutex.unlock();
        }
        int openPins = 0;
        int openChannels = 0;
        for (SlotActor actor : snapshot) {
            actor.ioLock.lock();
            try {
                if (actor.activePin != null) {
                    openPins++;
                    openChannels += actor.activePin.openChannelCount();
                }
            } finally {
                actor.ioLock.unlock();
            }
        }
        return new RuntimeCounters(openPins, openChannels, queued, active);
    }

    /**
     * Executes one serialized {@code acquire} inside its slot actor.
     */
    private void executeAcquire(
            String slotHex,
            byte[] slotDigest,
            CallContext authority,
            WorkspaceRequest request,
            byte[] requestBytes,
            byte[] requestDigest,
            byte[] keyDigest,
            String keyHex,
            CallContext ctx,
            CompletableFuture<WorkspaceLease> result) {
        String traceId = ctx.traceId();
        boolean reservedGlobalKey = false;
        boolean committedOrReservedInLog = false;
        try {
            WorkspaceException stateErr = lifecycle.checkOpenError(traceId);
            if (stateErr != null) {
                result.completeExceptionally(stateErr);
                return;
            }
            if (!request.ref().target().equals(target) || !GrantIndex.isAttenuation(authority, ctx)) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }
            if (!permitsQuiet(authority, ctx, request.ref(), request.grants())) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }
            long nowMillis = utcMillis();
            if (!ctx.deadline().isAfter(Instant.ofEpochMilli(nowMillis))
                    || !authority.deadline().isAfter(Instant.ofEpochMilli(nowMillis))) {
                result.completeExceptionally(WorkspaceException.of("DEADLINE_EXCEEDED", traceId));
                return;
            }

            SlotActor actor = getActor(slotHex);
            if (actor.sealed) {
                result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
                return;
            }

            reservedGlobalKey = reserveKey(keyHex, slotHex, requestDigest, nowMillis, result, traceId);

            // Check committed replay table in this slot.
            RecoveredState.SlotSnapshot head = actor.log.headSnapshot();
            int headTag = actor.log.headTag();
            if (head != null) {
                for (RecoveredState.ReplayEntry re : head.replayEntries()) {
                    if (re.retainedUntilMillis() > nowMillis && Arrays.equals(re.keyDigest(), keyDigest)) {
                        if (!Arrays.equals(re.opDigest(), requestDigest)) {
                            result.completeExceptionally(WorkspaceException.of("IDEMPOTENCY_CONFLICT", traceId));
                            return;
                        }
                        if (headTag == MappingCodec.TAG_ACTIVE
                                && actor.live != null
                                && head.leaseId().equals(re.leaseId())
                                && actor.live.isLive(nowMillis, tickerNanos.getAsLong())
                                && nowMillis < re.originalExpiryMillis()) {
                            result.complete(new WorkspaceLease(
                                    new LeaseId(re.leaseId()),
                                    actor.live.request.ref(),
                                    head.mappingDigest(),
                                    Instant.ofEpochMilli(re.originalExpiryMillis())));
                            return;
                        }
                        result.completeExceptionally(WorkspaceException.of("STALE_WORKSPACE", traceId));
                        return;
                    }
                }
                if (request.ref().generation() <= head.generationWatermark()) {
                    result.completeExceptionally(WorkspaceException.of("STALE_WORKSPACE", traceId));
                    return;
                }
                if (headTag != MappingCodec.TAG_RELEASED) {
                    result.completeExceptionally(WorkspaceException.of("BUSY", traceId));
                    return;
                }
            }

            // Remove expired keys before reusing one in this slot's next complete snapshot.
            List<RecoveredState.ReplayEntry> replays = head == null
                    ? new ArrayList<>()
                    : new ArrayList<>(head.replayEntries());
            List<RecoveredState.ReleaseEntry> releases = head == null
                    ? new ArrayList<>()
                    : new ArrayList<>(head.releaseEntries());

            replays.removeIf(e -> e.retainedUntilMillis() <= nowMillis);
            if (replays.size() >= MappingCodec.MAX_REPLAY_ENTRIES) {
                result.completeExceptionally(WorkspaceException.of("BUSY", traceId));
                return;
            }
            // Reserve one free release entry slot at admission so cleanup can never be blocked!
            if (releases.size() >= MappingCodec.MAX_RELEASE_ENTRIES) {
                releases.removeIf(e -> e.disposition() == ReleaseResult.RELEASED
                        && e.retainedUntilMillis() <= nowMillis);
                if (releases.size() >= MappingCodec.MAX_RELEASE_ENTRIES) {
                    result.completeExceptionally(WorkspaceException.of("BUSY", traceId));
                    return;
                }
            }

            // Register slot if new, persist request object, ensure jobs/<slotHex> parent exists.
            if (!actor.registered) {
                actor.log.createEmpty(traceId);
                registry.appendRegister(slotDigest, traceId);
                actor.registered = true;
            }
            registry.persistRequest(requestBytes, traceId);

            Path slotJobsDir = jobsDir.resolve(slotHex);
            if (!Files.exists(slotJobsDir, LinkOption.NOFOLLOW_LINKS)) {
                JobTree.createPrivateDirectory(slotJobsDir, traceId);
                persistDirectory(jobsDir, traceId);
            } else {
                JobTree.requirePrivateDirectory(slotJobsDir, true, traceId);
            }

            // Compute effective expiry and monotonic budget.
            long ttlMillis = request.ttl().toMillis();
            long expiryMillis = computeEffectiveExpiry(nowMillis, ttlMillis, authority.deadline(), ctx.deadline(), traceId);
            long startTick = tickerNanos.getAsLong();
            long budgetNanos = millisToNanosChecked(expiryMillis - nowMillis);

            String leaseIdHex = generateLeaseIdHex();
            long retainedUntil = safeAddMillis(nowMillis, RETENTION_MILLIS);
            replays.add(new RecoveredState.ReplayEntry(
                    keyDigest, requestDigest, retainedUntil, leaseIdHex, expiryMillis));

            // 1. Force PREPARING frame.
            RecoveredState.SlotSnapshot preparing = new RecoveredState.SlotSnapshot(
                    requestDigest,
                    request.ref().generation(),
                    leaseIdHex,
                    ctx.subject(),
                    expiryMillis,
                    false,
                    List.of(),
                    null,
                    0L,
                    replays,
                    releases);
            // A failed force may still have written the complete record. Keep its key fenced
            // until recovery can determine the durable state.
            committedOrReservedInLog = true;
            actor.log.append(MappingCodec.TAG_PREPARING, preparing, traceId);

            // Publish lease -> slot immediately so subsequent checks see this lease ID.
            hostMutex.lock();
            try {
                leaseToSlot.put(leaseIdHex, slotHex);
                keyIndex.put(keyHex, new KeyReservation(slotHex, requestDigest, retainedUntil, null));
                reservedGlobalKey = false;
            } finally {
                hostMutex.unlock();
            }

            // 2. Append and force registry ADVANCE.
            registry.appendAdvance(slotDigest, request.ref().generation(), requestDigest, traceId);

            // 3. Create job root and 6 area roots in declared order, forcing MAKING after each.
            List<String> identities = new ArrayList<>(7);
            RecoveredState.SlotSnapshot currentSnap = preparing;
            Path jobDir = slotJobsDir.resolve(Long.toString(request.ref().generation()));
            try {
                JobTree.createPrivateDirectory(jobDir, traceId);
                persistDirectory(slotJobsDir, traceId);
                JobTree.requireSafe(guard, slotJobsDir, jobDir, Access.WRITE, traceId);
                String jobId = JobTree.requireIdentity(guard, jobDir, traceId);
                identities.add(jobId);
                currentSnap = withIdentities(currentSnap, identities, null);
                actor.log.append(MappingCodec.TAG_MAKING, currentSnap, traceId);

                for (Area area : Area.values()) {
                    Path areaDir = jobDir.resolve(MappingCodec.areaDirectoryName(area));
                    JobTree.createPrivateDirectory(areaDir, traceId);
                    persistDirectory(jobDir, traceId);
                    JobTree.requireSafe(guard, jobDir, areaDir, Access.WRITE, traceId);
                    String areaId = JobTree.requireIdentity(guard, areaDir, traceId);
                    identities.add(areaId);
                    currentSnap = withIdentities(currentSnap, identities, null);
                    actor.log.append(MappingCodec.TAG_MAKING, currentSnap, traceId);
                }

                // 4. Recompute mapping digest, recheck policy and all 7 recorded identities!
                String mappingDigest = MappingCodec.mappingDigestHex(
                        MappingCodec.toHex(requestDigest),
                        baseIdentity,
                        identities.get(0),
                        identities.subList(1, 7));

                if (!permitsQuiet(authority, ctx, request.ref(), request.grants())) {
                    throw WorkspaceException.of("ACCESS_DENIED", traceId);
                }
                verifyAllSevenIdentities(slotJobsDir, jobDir, identities, traceId);

                // 5. Force ACTIVE frame.
                RecoveredState.SlotSnapshot activeSnap = withIdentities(currentSnap, identities, mappingDigest);
                actor.log.append(MappingCodec.TAG_ACTIVE, activeSnap, traceId);

                actor.live = new LiveLease(
                        new LeaseId(leaseIdHex),
                        request,
                        authority,
                        new GrantIndex(request.ref(), request.grants()),
                        jobDir,
                        identities,
                        mappingDigest,
                        expiryMillis,
                        startTick,
                        budgetNanos,
                        0L);

                result.complete(new WorkspaceLease(
                        new LeaseId(leaseIdHex),
                        request.ref(),
                        mappingDigest,
                        Instant.ofEpochMilli(expiryMillis)));
            } catch (WorkspaceException fault) {
                compensateAfterPreparing(actor, slotJobsDir, request.ref(), currentSnap, traceId);
                result.completeExceptionally(fault);
            } catch (Exception fault) {
                compensateAfterPreparing(actor, slotJobsDir, request.ref(), currentSnap, traceId);
                result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
            }
        } catch (WorkspaceException ex) {
            if (committedOrReservedInLog) {
                getActor(slotHex).sealed = true;
            }
            result.completeExceptionally(ex);
        } catch (Exception ex) {
            if (committedOrReservedInLog) {
                getActor(slotHex).sealed = true;
            }
            result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
        } finally {
            if (reservedGlobalKey && !committedOrReservedInLog) {
                abandonKey(keyHex, result);
            }
        }
    }

    /**
     * Executes {@code REVOKING} and verified compensation cleanup after a fault past
     * {@code PREPARING}, sealing the slot if compensating persistence itself fails.
     */
    private void compensateAfterPreparing(
            SlotActor actor,
            Path slotJobsDir,
            WorkspaceRef ref,
            RecoveredState.SlotSnapshot snap,
            String traceId) {
        try {
            long nowMillis = utcMillis();
            List<RecoveredState.ReleaseEntry> revokingReleases = upsertReleaseEntry(
                    snap.releaseEntries(), snap.leaseId(), snap.requestDigest(), snap.subject(),
                    safeAddMillis(nowMillis, RETENTION_MILLIS), ReleaseResult.CLEANUP_PENDING);
            RecoveredState.SlotSnapshot revoking = withState(snap, false, revokingReleases);
            actor.log.append(MappingCodec.TAG_REVOKING, revoking, traceId);

            ReleaseResult res = TreeReaper.reap(
                    slotJobsDir, snap.generationWatermark(), ref, snap.identities(), guard, traceId);
            List<RecoveredState.ReleaseEntry> finalReleases = upsertReleaseEntry(
                    revoking.releaseEntries(), snap.leaseId(), snap.requestDigest(), snap.subject(),
                    safeAddMillis(nowMillis, RETENTION_MILLIS), res);
            RecoveredState.SlotSnapshot terminal = withState(revoking, false, finalReleases);
            actor.log.append(
                    res == ReleaseResult.RELEASED ? MappingCodec.TAG_RELEASED : MappingCodec.TAG_CLEANUP_PENDING,
                    terminal,
                    traceId);
            actor.live = null;
        } catch (Exception ex) {
            actor.sealed = true;
            actor.live = null;
        }
    }

    /**
     * Executes one serialized {@code describe} inside its slot actor.
     */
    private void executeDescribe(
            String slotHex,
            CallContext authority,
            WorkspaceRef ref,
            CallContext ctx,
            CompletableFuture<WorkspaceView> result) {
        String traceId = ctx.traceId();
        try {
            WorkspaceException stateErr = lifecycle.checkOpenError(traceId);
            if (stateErr != null) {
                result.completeExceptionally(stateErr);
                return;
            }
            if (!ref.target().equals(target) || !GrantIndex.isAttenuation(authority, ctx)) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }
            // Authorize pre-lookup existence check BEFORE revealing workspace state!
            if (!permitsQuiet(authority, ctx, ref, List.of())) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }
            long nowMillis = utcMillis();
            if (!ctx.deadline().isAfter(Instant.ofEpochMilli(nowMillis))
                    || !authority.deadline().isAfter(Instant.ofEpochMilli(nowMillis))) {
                result.completeExceptionally(WorkspaceException.of("DEADLINE_EXCEEDED", traceId));
                return;
            }

            SlotActor actor = getActor(slotHex);
            if (actor.sealed) {
                result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
                return;
            }
            LiveLease live = actor.live;
            if (live == null
                    || actor.log.headTag() != MappingCodec.TAG_ACTIVE
                    || !live.request.ref().equals(ref)) {
                result.completeExceptionally(WorkspaceException.of("STALE_WORKSPACE", traceId));
                return;
            }
            // Require complete original grant list authorization; never filter partial grants!
            if (!GrantIndex.isAttenuation(live.originalAuthority, ctx)
                    || !permitsQuiet(authority, ctx, ref, live.request.grants())
                    || !permitsQuiet(live.originalAuthority, ctx, ref, live.request.grants())) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }
            if (!live.isLive(nowMillis, tickerNanos.getAsLong())) {
                result.completeExceptionally(WorkspaceException.of("STALE_WORKSPACE", traceId));
                return;
            }
            result.complete(new WorkspaceView(
                    ref,
                    live.request.grants(),
                    Instant.ofEpochMilli(live.effectiveExpiryMillis),
                    live.mappingDigest));
        } catch (WorkspaceException ex) {
            result.completeExceptionally(ex);
        } catch (Exception ex) {
            result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
        }
    }

    /**
     * Executes one serialized {@code renew} inside its slot actor.
     */
    private void executeRenew(
            String slotHex,
            CallContext authority,
            LeaseId id,
            Duration ttl,
            CallContext ctx,
            CompletableFuture<WorkspaceLease> result) {
        String traceId = ctx.traceId();
        String reservedKey = null;
        boolean appendStarted = false;
        try {
            WorkspaceException stateErr = lifecycle.checkOpenError(traceId);
            if (stateErr != null) {
                result.completeExceptionally(stateErr);
                return;
            }
            if (!GrantIndex.isAttenuation(authority, ctx)) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }
            SlotActor actor = getActor(slotHex);
            if (actor.sealed) {
                result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
                return;
            }
            RecoveredState.SlotSnapshot head = actor.log.headSnapshot();
            if (head == null) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }

            // Authorize against the original request bound to this lease before revealing staleness.
            WorkspaceRequest origReq = findRequestForLease(actor, head, id.value(), traceId);
            String origSubject = findSubjectForLease(head, id.value());
            if (origReq == null || origSubject == null || !origSubject.equals(ctx.subject())) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }
            if (actor.live != null && actor.live.leaseId.equals(id)) {
                if (!GrantIndex.isAttenuation(actor.live.originalAuthority, ctx)
                        || !permitsQuiet(actor.live.originalAuthority, ctx, origReq.ref(), origReq.grants())) {
                    result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                    return;
                }
            }
            if (!permitsQuiet(authority, ctx, origReq.ref(), origReq.grants())) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }

            long nowMillis = utcMillis();
            if (!ctx.deadline().isAfter(Instant.ofEpochMilli(nowMillis))
                    || !authority.deadline().isAfter(Instant.ofEpochMilli(nowMillis))) {
                result.completeExceptionally(WorkspaceException.of("DEADLINE_EXCEEDED", traceId));
                return;
            }

            byte[] keyDigest = MappingCodec.sha256(
                    MappingCodec.encodeReplayKeyPreimage(ctx.subject(), target, ctx.idempotencyKey(), "renew"));
            String keyHex = MappingCodec.toHex(keyDigest);
            byte[] opDigest = MappingCodec.sha256(MappingCodec.encodeRenewPreimage(id, ttl));

            if (reserveKey(keyHex, slotHex, opDigest, nowMillis, result, traceId)) {
                reservedKey = keyHex;
            }

            // Check slot replay table.
            for (RecoveredState.ReplayEntry re : head.replayEntries()) {
                if (re.retainedUntilMillis() > nowMillis && Arrays.equals(re.keyDigest(), keyDigest)) {
                    if (!Arrays.equals(re.opDigest(), opDigest)) {
                        result.completeExceptionally(WorkspaceException.of("IDEMPOTENCY_CONFLICT", traceId));
                        return;
                    }
                    if (actor.log.headTag() == MappingCodec.TAG_ACTIVE
                            && actor.live != null
                            && actor.live.leaseId.equals(id)
                            && head.leaseId().equals(re.leaseId())
                            && actor.live.isLive(nowMillis, tickerNanos.getAsLong())
                            && nowMillis < re.originalExpiryMillis()) {
                        result.complete(new WorkspaceLease(
                                id,
                                actor.live.request.ref(),
                                actor.live.mappingDigest,
                                Instant.ofEpochMilli(re.originalExpiryMillis())));
                        return;
                    }
                    result.completeExceptionally(WorkspaceException.of("STALE_WORKSPACE", traceId));
                    return;
                }
            }

            LiveLease live = actor.live;
            if (live == null
                    || actor.log.headTag() != MappingCodec.TAG_ACTIVE
                    || !live.leaseId.equals(id)
                    || !live.isLive(nowMillis, tickerNanos.getAsLong())) {
                result.completeExceptionally(WorkspaceException.of("STALE_WORKSPACE", traceId));
                return;
            }

            // Cap renewal by now + ttl, session authority deadline, original authority deadline, and call deadline.
            Instant minCap = authority.deadline().isBefore(live.originalAuthority.deadline())
                    ? authority.deadline()
                    : live.originalAuthority.deadline();
            long newExpiryMillis = computeEffectiveExpiry(nowMillis, ttl.toMillis(), minCap, ctx.deadline(), traceId);
            long startTick = tickerNanos.getAsLong();
            long budgetNanos = millisToNanosChecked(newExpiryMillis - nowMillis);

            List<RecoveredState.ReplayEntry> replays = new ArrayList<>(head.replayEntries());
            replays.removeIf(e -> e.retainedUntilMillis() <= nowMillis);
            if (replays.size() >= MappingCodec.MAX_REPLAY_ENTRIES) {
                result.completeExceptionally(WorkspaceException.of("BUSY", traceId));
                return;
            }
            long retainedUntil = safeAddMillis(nowMillis, RETENTION_MILLIS);
            replays.add(new RecoveredState.ReplayEntry(
                    keyDigest, opDigest, retainedUntil, id.value(), newExpiryMillis));

            long charged;
            actor.ioLock.lock();
            try {
                charged = live.chargedBytes;
            } finally {
                actor.ioLock.unlock();
            }

            RecoveredState.SlotSnapshot updated = new RecoveredState.SlotSnapshot(
                    head.requestDigest(),
                    head.generationWatermark(),
                    head.leaseId(),
                    head.subject(),
                    newExpiryMillis,
                    head.explicitQuarantine(),
                    head.identities(),
                    head.mappingDigest(),
                    charged,
                    replays,
                    head.releaseEntries());
            appendStarted = true;
            actor.log.append(MappingCodec.TAG_ACTIVE, updated, traceId);

            actor.ioLock.lock();
            try {
                live.effectiveExpiryMillis = newExpiryMillis;
                live.monotonicStartNanos = startTick;
                live.monotonicBudgetNanos = budgetNanos;
            } finally {
                actor.ioLock.unlock();
            }

            hostMutex.lock();
            try {
                keyIndex.put(keyHex, new KeyReservation(slotHex, opDigest, retainedUntil, null));
            } finally {
                hostMutex.unlock();
            }

            result.complete(new WorkspaceLease(
                    id,
                    live.request.ref(),
                    live.mappingDigest,
                    Instant.ofEpochMilli(newExpiryMillis)));
        } catch (WorkspaceException ex) {
            if (appendStarted) {
                getActor(slotHex).sealed = true;
            }
            result.completeExceptionally(ex);
        } catch (Exception ex) {
            if (appendStarted) {
                getActor(slotHex).sealed = true;
            }
            result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
        } finally {
            if (reservedKey != null && !appendStarted) {
                abandonKey(reservedKey, result);
            }
        }
    }

    /**
     * Claims an operation key atomically across slot mailboxes before either journal is written.
     *
     * @param keyHex scoped operation key digest
     * @param slotHex slot processing this request
     * @param digest canonical operation digest
     * @param nowMillis current UTC epoch milliseconds
     * @param owner operation owning the provisional reservation
     * @param traceId caller trace identifier
     * @return true for a new reservation, false for a replay in the same serial mailbox
     * @throws WorkspaceException if the key is bound to different inputs within the replay window
     */
    private boolean reserveKey(String keyHex, String slotHex, byte[] digest, long nowMillis,
            CompletableFuture<?> owner, String traceId) {
        hostMutex.lock();
        try {
            KeyReservation existing = keyIndex.get(keyHex);
            if (existing != null && (existing.future != null || existing.retainedUntilMillis > nowMillis)) {
                if (!existing.slotHex.equals(slotHex) || !Arrays.equals(existing.opDigest, digest)) {
                    throw WorkspaceException.of("IDEMPOTENCY_CONFLICT", traceId);
                }
                return false;
            }
            keyIndex.put(keyHex, new KeyReservation(slotHex, digest, 0L, owner));
            return true;
        } finally {
            hostMutex.unlock();
        }
    }

    /**
     * Drops a provisional reservation only when its owner failed before attempting a journal append.
     *
     * @param keyHex scoped operation key digest
     * @param owner operation abandoning this key
     */
    private void abandonKey(String keyHex, CompletableFuture<?> owner) {
        hostMutex.lock();
        try {
            KeyReservation reservation = keyIndex.get(keyHex);
            if (reservation != null && reservation.future == owner) {
                keyIndex.remove(keyHex);
            }
        } finally {
            hostMutex.unlock();
        }
    }

    /**
     * Executes one serialized {@code release} inside its slot actor.
     */
    private void executeRelease(
            String slotHex,
            CallContext authority,
            LeaseId id,
            ReleaseMode mode,
            CompletableFuture<ReleaseResult> result) {
        String traceId = authority.traceId();
        try {
            WorkspaceException stateErr = lifecycle.checkOpenError(traceId);
            if (stateErr != null) {
                result.completeExceptionally(stateErr);
                return;
            }
            SlotActor actor = getActor(slotHex);
            if (actor.sealed) {
                result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
                return;
            }
            RecoveredState.SlotSnapshot head = actor.log.headSnapshot();
            if (head == null) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }

            // Look up the lease either as a retained historical release entry or as the current lease.
            boolean isCurrentLease = head.leaseId().equals(id.value());
            RecoveredState.ReleaseEntry historical = null;
            for (RecoveredState.ReleaseEntry re : head.releaseEntries()) {
                if (re.leaseId().equals(id.value())) {
                    historical = re;
                    break;
                }
            }
            if (!isCurrentLease && historical == null) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }

            String recordedSubject = isCurrentLease ? head.subject() : historical.subject();
            byte[] reqDigest = isCurrentLease ? head.requestDigest() : historical.requestDigest();
            WorkspaceRequest origReq = registry.loadRequest(reqDigest, traceId);

            // Authorize against recorded subject and original request grants.
            if (!authority.subject().equals(recordedSubject)
                    || authority.scopes().isEmpty()
                    || !permitsQuiet(authority, authority, origReq.ref(), origReq.grants())) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }
            long nowMillis = utcMillis();
            if (!authority.deadline().isAfter(Instant.ofEpochMilli(nowMillis))) {
                result.completeExceptionally(WorkspaceException.of("DEADLINE_EXCEEDED", traceId));
                return;
            }

            // Historical lease from an earlier generation: return stored receipt with ZERO mutation!
            if (!isCurrentLease) {
                result.complete(historical.disposition());
                return;
            }

            // Current generation already terminal RELEASED: idempotent, ZERO mutation!
            int headTag = actor.log.headTag();
            if (headTag == MappingCodec.TAG_RELEASED) {
                result.complete(ReleaseResult.RELEASED);
                return;
            }

            // Current generation already CLEANUP_PENDING:
            if (headTag == MappingCodec.TAG_CLEANUP_PENDING) {
                if (mode == ReleaseMode.QUARANTINE && !head.explicitQuarantine()) {
                    List<RecoveredState.ReleaseEntry> rels = upsertReleaseEntry(
                            head.releaseEntries(), head.leaseId(), head.requestDigest(), head.subject(),
                            safeAddMillis(nowMillis, RETENTION_MILLIS), ReleaseResult.CLEANUP_PENDING);
                    actor.log.append(MappingCodec.TAG_CLEANUP_PENDING, withState(head, true, rels), traceId);
                }
                result.complete(ReleaseResult.CLEANUP_PENDING);
                return;
            }

            // Persist REVOKING first to deny new pins immediately and persist charged quota!
            boolean quarantine = head.explicitQuarantine() || mode == ReleaseMode.QUARANTINE;
            long charged = head.chargedBytes();
            actor.ioLock.lock();
            try {
                if (actor.live != null) {
                    charged = actor.live.chargedBytes;
                    actor.live.revoking = true;
                }
            } finally {
                actor.ioLock.unlock();
            }

            List<RecoveredState.ReleaseEntry> revokingReleases = upsertReleaseEntry(
                    head.releaseEntries(), head.leaseId(), head.requestDigest(), head.subject(),
                    safeAddMillis(nowMillis, RETENTION_MILLIS), ReleaseResult.CLEANUP_PENDING);
            RecoveredState.SlotSnapshot revokingSnap = new RecoveredState.SlotSnapshot(
                    head.requestDigest(),
                    head.generationWatermark(),
                    head.leaseId(),
                    head.subject(),
                    head.effectiveExpiryMillis(),
                    quarantine,
                    head.identities(),
                    head.mappingDigest(),
                    charged,
                    head.replayEntries(),
                    revokingReleases);
            actor.log.append(MappingCodec.TAG_REVOKING, revokingSnap, traceId);

            // Wait for any active pin to close, dropping ioLock while awaiting condition.
            boolean pinDrained = awaitPinDrain(actor, authority.deadline());

            // Refresh charged bytes after pin closes.
            actor.ioLock.lock();
            try {
                if (actor.live != null) {
                    charged = Math.max(charged, actor.live.chargedBytes);
                }
            } finally {
                actor.ioLock.unlock();
            }

            ReleaseResult finalResult;
            if (quarantine || !pinDrained || lifecycle.isClosingOrClosed()) {
                finalResult = ReleaseResult.CLEANUP_PENDING;
            } else {
                Path slotJobsDir = jobsDir.resolve(slotHex);
                finalResult = TreeReaper.reap(
                        slotJobsDir, revokingSnap.generationWatermark(), origReq.ref(),
                        revokingSnap.identities(), guard, traceId);
            }

            long finalNow = utcMillis();
            List<RecoveredState.ReleaseEntry> finalReleases = upsertReleaseEntry(
                    revokingSnap.releaseEntries(), revokingSnap.leaseId(), revokingSnap.requestDigest(),
                    revokingSnap.subject(), safeAddMillis(finalNow, RETENTION_MILLIS), finalResult);
            RecoveredState.SlotSnapshot finalSnap = new RecoveredState.SlotSnapshot(
                    revokingSnap.requestDigest(),
                    revokingSnap.generationWatermark(),
                    revokingSnap.leaseId(),
                    revokingSnap.subject(),
                    revokingSnap.effectiveExpiryMillis(),
                    quarantine,
                    revokingSnap.identities(),
                    revokingSnap.mappingDigest(),
                    charged,
                    revokingSnap.replayEntries(),
                    finalReleases);
            int finalTag = finalResult == ReleaseResult.RELEASED
                    ? MappingCodec.TAG_RELEASED
                    : MappingCodec.TAG_CLEANUP_PENDING;
            actor.log.append(finalTag, finalSnap, traceId);

            actor.ioLock.lock();
            try {
                actor.live = null;
            } finally {
                actor.ioLock.unlock();
            }

            result.complete(finalResult);
        } catch (WorkspaceException ex) {
            result.completeExceptionally(ex);
        } catch (Exception ex) {
            result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
        }
    }

    /**
     * Executes one serialized {@code pin} inside its slot actor.
     */
    private void executePin(
            String slotHex,
            WorkspaceLease lease,
            CallContext ctx,
            CompletableFuture<RootPin> result) {
        String traceId = ctx.traceId();
        try {
            WorkspaceException stateErr = lifecycle.checkOpenError(traceId);
            if (stateErr != null) {
                result.completeExceptionally(stateErr);
                return;
            }
            SlotActor actor = getActor(slotHex);
            if (actor.sealed) {
                result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
                return;
            }
            LiveLease live = actor.live;
            RecoveredState.SlotSnapshot head = actor.log.headSnapshot();
            if (head == null) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }

            // Authorize against original lease request before revealing staleness.
            WorkspaceRequest origReq = findRequestForLease(actor, head, lease.id().value(), traceId);
            String origSubject = findSubjectForLease(head, lease.id().value());
            if (origReq == null || origSubject == null || !origSubject.equals(ctx.subject())) {
                result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                return;
            }
            if (live != null && live.leaseId.equals(lease.id())) {
                if (!GrantIndex.isAttenuation(live.originalAuthority, ctx)
                        || !permitsQuiet(live.originalAuthority, ctx, origReq.ref(), origReq.grants())) {
                    result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                    return;
                }
            } else {
                if (ctx.scopes().isEmpty() || !permitsQuiet(ctx, ctx, origReq.ref(), origReq.grants())) {
                    result.completeExceptionally(WorkspaceException.of("ACCESS_DENIED", traceId));
                    return;
                }
            }

            long nowMillis = utcMillis();
            if (!ctx.deadline().isAfter(Instant.ofEpochMilli(nowMillis))) {
                result.completeExceptionally(WorkspaceException.of("DEADLINE_EXCEEDED", traceId));
                return;
            }

            if (live == null
                    || live.revoking
                    || actor.log.headTag() != MappingCodec.TAG_ACTIVE
                    || !live.leaseId.equals(lease.id())
                    || !live.request.ref().equals(lease.ref())
                    || !live.mappingDigest.equals(lease.mappingDigest())) {
                result.completeExceptionally(WorkspaceException.of("STALE_WORKSPACE", traceId));
                return;
            }

            // Presented lease snapshot expiry cannot widen stored expiry; use earliest bound.
            long effectiveBoundMillis = Math.min(
                    Math.min(live.effectiveExpiryMillis, lease.expiresAt().toEpochMilli()),
                    ctx.deadline().toEpochMilli());
            if (nowMillis >= effectiveBoundMillis || !live.isLive(nowMillis, tickerNanos.getAsLong())) {
                result.completeExceptionally(WorkspaceException.of("STALE_WORKSPACE", traceId));
                return;
            }

            // Check exclusive pin slot occupancy and host quiescence.
            actor.ioLock.lock();
            try {
                if (actor.activePin != null) {
                    result.completeExceptionally(WorkspaceException.of("BUSY", traceId));
                    return;
                }
            } finally {
                actor.ioLock.unlock();
            }

            if (!JobTree.isQuiescent(guard, live.request.ref())) {
                result.completeExceptionally(WorkspaceException.of("UNSAFE_PATH", traceId));
                return;
            }

            // Reverify all 7 recorded identities before creating pin.
            Path slotJobsDir = jobsDir.resolve(slotHex);
            verifyAllSevenIdentities(slotJobsDir, live.jobDir, live.identities, traceId);

            long pinStartTick = tickerNanos.getAsLong();
            long pinBudgetNanos = millisToNanosChecked(effectiveBoundMillis - nowMillis);

            PinnedRoot pin = new PinnedRoot(
                    live.request.ref(),
                    live.originalAuthority,
                    ctx,
                    live.grantIndex,
                    guard,
                    live.jobDir,
                    live.identities,
                    actor.ioLock,
                    new PinnedRoot.LivenessCheck() {
                        /** Verifies host state, active lease match, wall expiry, and monotonic allowance. */
                        @Override
                        public void verifyLive(String checkTraceId) {
                            WorkspaceException closedErr = lifecycle.checkOpenError(checkTraceId);
                            if (closedErr != null) {
                                throw closedErr;
                            }
                            if (actor.sealed) {
                                throw WorkspaceException.of("STORE_UNAVAILABLE", checkTraceId);
                            }
                            if (actor.live != live || live.revoking) {
                                throw WorkspaceException.of("STALE_WORKSPACE", checkTraceId);
                            }
                            long now = utcMillis();
                            long tick = tickerNanos.getAsLong();
                            if (now >= effectiveBoundMillis
                                    || (tick - pinStartTick) >= pinBudgetNanos
                                    || !live.isLive(now, tick)) {
                                throw WorkspaceException.of("STALE_WORKSPACE", checkTraceId);
                            }
                        }

                        /** Returns the immutable original grants for this lease. */
                        @Override
                        public List<io.github.izuloom.korda.workspace.Grant> originalGrants() {
                            return live.request.grants();
                        }
                    },
                    (deltaBytes, qTraceId) -> {
                        long remaining = live.request.quotaBytes() - live.chargedBytes;
                        if (deltaBytes > remaining) {
                            throw WorkspaceException.of("LIMIT_EXCEEDED", qTraceId);
                        }
                        live.chargedBytes += deltaBytes;
                    },
                    () -> {
                        actor.activePin = null;
                        actor.pinClosedCondition.signalAll();
                    });

            actor.ioLock.lock();
            try {
                if (actor.activePin != null) {
                    result.completeExceptionally(WorkspaceException.of("BUSY", traceId));
                    return;
                }
                if (live.revoking || lifecycle.isClosingOrClosed()) {
                    result.completeExceptionally(WorkspaceException.of("STALE_WORKSPACE", traceId));
                    return;
                }
                actor.activePin = pin;
            } finally {
                actor.ioLock.unlock();
            }

            result.complete(pin);
        } catch (WorkspaceException ex) {
            result.completeExceptionally(ex);
        } catch (Exception ex) {
            result.completeExceptionally(WorkspaceException.of("STORE_UNAVAILABLE", traceId));
        }
    }

    /**
     * Waits for an active pin on {@code actor} to close, dropping {@code actor.ioLock} while
     * awaiting its condition and returning {@code false} if the deadline or host close is reached
     * while the pin remains open.
     *
     * @param actor slot actor
     * @param deadline call deadline instant
     * @return {@code true} if no active pin remains
     */
    private boolean awaitPinDrain(SlotActor actor, Instant deadline) {
        long deadlineMillis = deadline.toEpochMilli();
        long startNow = utcMillis();
        long startTick = tickerNanos.getAsLong();
        long budgetNanos = deadlineMillis > startNow ? millisToNanosChecked(deadlineMillis - startNow) : 0L;

        actor.ioLock.lock();
        try {
            while (actor.activePin != null) {
                if (lifecycle.isClosingOrClosed()) {
                    return false;
                }
                long now = utcMillis();
                long elapsed = tickerNanos.getAsLong() - startTick;
                if (now >= deadlineMillis || elapsed >= budgetNanos) {
                    return false;
                }
                long remaining = Math.min(budgetNanos - elapsed, TimeUnit.MILLISECONDS.toNanos(10));
                try {
                    actor.pinClosedCondition.awaitNanos(Math.max(1L, remaining));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        } finally {
            actor.ioLock.unlock();
        }
    }

    /**
     * Enqueues a task onto the serial mailbox for {@code slotHex}, enforcing per-slot (64) and
     * host-wide (4096) queue bounds and scheduling the actor onto the bounded I/O executor.
     *
     * @param slotHex hex slot digest
     * @param slotDigest raw 32-byte slot digest
     * @param result operation to fail if scheduling is rejected
     * @param traceId trace identifier to report on scheduling failure
     * @param task runnable to execute serially on this slot
     * @return {@code true} if accepted, {@code false} if host is not open, full, or executor rejected
     */
    private boolean enqueueSlotTask(String slotHex, byte[] slotDigest, CompletableFuture<?> result,
            String traceId, Runnable task) {
        SlotActor actor;
        boolean startRunner = false;
        hostMutex.lock();
        try {
            if (!lifecycle.isOpen()) {
                return false;
            }
            actor = actors.computeIfAbsent(
                    slotHex,
                    k -> new SlotActor(slotHex, slotDigest, new SlotLog(slotsDir, baseIdentity, target, slotDigest, guard), false));
            if (actor.queue.size() >= MAX_SLOT_QUEUE || totalQueued >= MAX_HOST_QUEUE) {
                return false;
            }
            actor.queue.addLast(new MailboxEntry(task, result, traceId));
            totalQueued++;
            if (!actor.running) {
                actor.running = true;
                activeActors++;
                startRunner = true;
            }
        } finally {
            hostMutex.unlock();
        }

        if (startRunner) {
            try {
                io.execute(() -> drainMailbox(actor));
            } catch (RejectedExecutionException ex) {
                List<MailboxEntry> rejected;
                hostMutex.lock();
                try {
                    // Other callers may have joined this mailbox while execute was in progress.
                    // No runner owns their work after rejection, so fail every waiting operation.
                    rejected = List.copyOf(actor.queue);
                    totalQueued -= rejected.size();
                    actor.queue.clear();
                    actor.running = false;
                    activeActors--;
                    idleCondition.signalAll();
                } finally {
                    hostMutex.unlock();
                }
                for (MailboxEntry entry : rejected) {
                    entry.result.completeExceptionally(WorkspaceException.of("BUSY", entry.traceId));
                }
                return false;
            }
        }
        return true;
    }

    /**
     * Drains queued tasks for {@code actor} one at a time on the bounded I/O executor.
     *
     * @param actor slot actor to drain
     */
    private void drainMailbox(SlotActor actor) {
        while (true) {
            MailboxEntry next;
            hostMutex.lock();
            try {
                next = actor.queue.pollFirst();
                if (next == null) {
                    actor.running = false;
                    activeActors--;
                    idleCondition.signalAll();
                    return;
                }
                totalQueued--;
            } finally {
                hostMutex.unlock();
            }
            next.task.run();
        }
    }

    /**
     * Looks up the slot hex owning {@code leaseIdHex} under {@link #hostMutex}.
     *
     * @param leaseIdHex 64-character hex lease ID
     * @return slot hex or null if unknown
     */
    private String lookupLeaseSlot(String leaseIdHex) {
        hostMutex.lock();
        try {
            return leaseToSlot.get(leaseIdHex);
        } finally {
            hostMutex.unlock();
        }
    }

    /**
     * Retrieves the {@link SlotActor} for {@code slotHex} under {@link #hostMutex}.
     *
     * @param slotHex hex slot digest
     * @return actor instance
     */
    private SlotActor getActor(String slotHex) {
        hostMutex.lock();
        try {
            return actors.get(slotHex);
        } finally {
            hostMutex.unlock();
        }
    }

    /**
     * Verifies that {@code req} binds to the host target, expected slot digest, and expected generation.
     */
    private void verifyRequestBinding(
            WorkspaceRequest req,
            byte[] expectedSlotDigest,
            long expectedGeneration,
            String traceId) {
        if (!req.ref().target().equals(target)
                || req.ref().generation() != expectedGeneration
                || !Arrays.equals(MappingCodec.slotDigest(target, req.ref().workspaceId()), expectedSlotDigest)) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Re-verifies the job root and all six area root identities and {@code guard.safe}.
     */
    private void verifyAllSevenIdentities(
            Path slotJobsDir,
            Path jobDir,
            List<String> identities,
            String traceId) {
        if (identities.size() != 7) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        JobTree.requireDirectoryNoFollow(jobDir, traceId);
        JobTree.requireSafe(guard, slotJobsDir, jobDir, Access.READ, traceId);
        if (!JobTree.requireIdentity(guard, jobDir, traceId).equals(identities.get(0))) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        for (Area area : Area.values()) {
            Path areaDir = jobDir.resolve(MappingCodec.areaDirectoryName(area));
            JobTree.requireDirectoryNoFollow(areaDir, traceId);
            JobTree.requireSafe(guard, jobDir, areaDir, Access.READ, traceId);
            if (!JobTree.requireIdentity(guard, areaDir, traceId).equals(identities.get(area.ordinal() + 1))) {
                throw WorkspaceException.of("UNSAFE_PATH", traceId);
            }
        }
    }

    /**
     * Resolves the original {@link WorkspaceRequest} for {@code leaseIdHex} from either the active
     * snapshot or retained release receipts.
     */
    private WorkspaceRequest findRequestForLease(
            SlotActor actor,
            RecoveredState.SlotSnapshot head,
            String leaseIdHex,
            String traceId) {
        if (head.leaseId().equals(leaseIdHex)) {
            return actor.live != null && actor.live.leaseId.value().equals(leaseIdHex)
                    ? actor.live.request
                    : registry.loadRequest(head.requestDigest(), traceId);
        }
        for (RecoveredState.ReleaseEntry re : head.releaseEntries()) {
            if (re.leaseId().equals(leaseIdHex)) {
                return registry.loadRequest(re.requestDigest(), traceId);
            }
        }
        return null;
    }

    /**
     * Resolves the recorded owning subject for {@code leaseIdHex}.
     */
    private static String findSubjectForLease(RecoveredState.SlotSnapshot head, String leaseIdHex) {
        if (head.leaseId().equals(leaseIdHex)) {
            return head.subject();
        }
        for (RecoveredState.ReleaseEntry re : head.releaseEntries()) {
            if (re.leaseId().equals(leaseIdHex)) {
                return re.subject();
            }
        }
        return null;
    }

    /**
     * Evaluates {@link HostGuard#permits} mapping any thrown exception to {@code false}.
     */
    private boolean permitsQuiet(
            CallContext authority,
            CallContext call,
            WorkspaceRef ref,
            List<io.github.izuloom.korda.workspace.Grant> grants) {
        try {
            return guard.permits(authority, call, ref, grants);
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * Persists directory metadata via {@link HostGuard#persist(Path)}, mapping failures to
     * {@code STORE_UNAVAILABLE}.
     */
    private void persistDirectory(Path dir, String traceId) {
        try {
            guard.persist(dir);
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Returns current UTC epoch milliseconds.
     *
     * @return UTC epoch ms
     */
    private long utcMillis() {
        return utc.millis();
    }

    /**
     * Computes effective UTC expiry as {@code min(now + ttl, cap1, cap2)} with overflow protection.
     */
    private static long computeEffectiveExpiry(
            long nowMillis,
            long ttlMillis,
            Instant cap1,
            Instant cap2,
            String traceId) {
        long requested;
        try {
            requested = Math.addExact(nowMillis, ttlMillis);
        } catch (ArithmeticException ex) {
            throw WorkspaceException.of("LIMIT_EXCEEDED", traceId);
        }
        long effective = Math.min(requested, Math.min(cap1.toEpochMilli(), cap2.toEpochMilli()));
        if (effective <= nowMillis) {
            throw WorkspaceException.of("DEADLINE_EXCEEDED", traceId);
        }
        return effective;
    }

    /**
     * Safely adds a positive millisecond delta, clamping at {@link Long#MAX_VALUE}.
     */
    private static long safeAddMillis(long base, long delta) {
        try {
            return Math.addExact(base, delta);
        } catch (ArithmeticException ex) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Converts positive milliseconds to nanoseconds with saturation at {@link Long#MAX_VALUE}.
     */
    private static long millisToNanosChecked(long millis) {
        if (millis <= 0L) {
            return 0L;
        }
        if (millis > Long.MAX_VALUE / 1_000_000L) {
            return Long.MAX_VALUE;
        }
        return millis * 1_000_000L;
    }

    /**
     * Generates a fresh 32-byte cryptographically random lease ID rendered as 64 lowercase hex
     * characters.
     */
    private String generateLeaseIdHex() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return MappingCodec.toHex(bytes);
    }

    /**
     * Returns a fresh dependent stage so cancelling the returned future never cancels {@code master}.
     */
    private static <T> CompletionStage<T> isolatedObserver(CompletableFuture<T> master) {
        return master.thenApply(value -> value);
    }

    /**
     * Creates a copy of {@code snap} with updated identities and optional mapping digest.
     */
    private static RecoveredState.SlotSnapshot withIdentities(
            RecoveredState.SlotSnapshot snap,
            List<String> identities,
            String mappingDigest) {
        return new RecoveredState.SlotSnapshot(
                snap.requestDigest(),
                snap.generationWatermark(),
                snap.leaseId(),
                snap.subject(),
                snap.effectiveExpiryMillis(),
                snap.explicitQuarantine(),
                identities,
                mappingDigest,
                snap.chargedBytes(),
                snap.replayEntries(),
                snap.releaseEntries());
    }

    /**
     * Creates a copy of {@code snap} with updated quarantine flag and release receipt table.
     */
    private static RecoveredState.SlotSnapshot withState(
            RecoveredState.SlotSnapshot snap,
            boolean quarantine,
            List<RecoveredState.ReleaseEntry> releases) {
        return new RecoveredState.SlotSnapshot(
                snap.requestDigest(),
                snap.generationWatermark(),
                snap.leaseId(),
                snap.subject(),
                snap.effectiveExpiryMillis(),
                quarantine,
                snap.identities(),
                snap.mappingDigest(),
                snap.chargedBytes(),
                snap.replayEntries(),
                releases);
    }

    /**
     * Inserts or updates one lease's release receipt while preserving all other retained receipts.
     */
    private static List<RecoveredState.ReleaseEntry> upsertReleaseEntry(
            List<RecoveredState.ReleaseEntry> existing,
            String leaseId,
            byte[] requestDigest,
            String subject,
            long retainedUntilMillis,
            ReleaseResult disposition) {
        List<RecoveredState.ReleaseEntry> out = new ArrayList<>(existing.size() + 1);
        boolean replaced = false;
        for (RecoveredState.ReleaseEntry e : existing) {
            if (e.leaseId().equals(leaseId)) {
                out.add(new RecoveredState.ReleaseEntry(
                        leaseId, requestDigest, subject, retainedUntilMillis, disposition));
                replaced = true;
            } else {
                out.add(e);
            }
        }
        if (!replaced) {
            out.add(new RecoveredState.ReleaseEntry(
                    leaseId, requestDigest, subject, retainedUntilMillis, disposition));
        }
        return out;
    }

    /** View into the owning host's atomic lifecycle state. */
    public interface HostLifecycleView {
        /**
         * Returns {@code true} only when the host is in the {@code OPEN} state.
         *
         * @return {@code true} if open
         */
        boolean isOpen();

        /**
         * Returns {@code true} when the host is {@code CLOSING}, {@code CLOSED}, or {@code SEALED}.
         *
         * @return {@code true} if shutting down or closed
         */
        boolean isClosingOrClosed();

        /**
         * Returns {@code null} if the host is {@code OPEN}, or the appropriate
         * {@link WorkspaceException} ({@code CLOSED} or {@code STORE_UNAVAILABLE}) otherwise.
         *
         * @param traceId correlation trace ID
         * @return error or {@code null}
         */
        WorkspaceException checkOpenError(String traceId);
    }

    /** Diagnostic snapshot of live resource counts. */
    public record RuntimeCounters(int openPins, int openChannels, int queuedOperations, int activeActors) {}

    /** Global replay key reservation tracking slot ownership and operation digest across slots. */
    private record KeyReservation(
            String slotHex,
            byte[] opDigest,
            long retainedUntilMillis,
            CompletableFuture<?> future) {}

    /** One pending operation and the completion and trace to use on executor rejection. */
    private record MailboxEntry(Runnable task, CompletableFuture<?> result, String traceId) {}

    /** Per-slot serial actor owning its mailbox queue, slot log, live lease, and I/O lock. */
    private static final class SlotActor {
        private final String slotHex;
        private final byte[] slotDigest;
        private final SlotLog log;
        private final Deque<MailboxEntry> queue = new ArrayDeque<>();
        private final ReentrantLock ioLock = new ReentrantLock();
        private final Condition pinClosedCondition = ioLock.newCondition();

        private boolean registered;
        private boolean running;
        private boolean sealed;
        private LiveLease live;
        private PinnedRoot activePin;

        /**
         * Creates a per-slot actor.
         *
         * @param slotHex hex slot digest
         * @param slotDigest raw 32-byte slot digest
         * @param log slot journal
         * @param registered whether already present in {@code registry.log}
         */
        private SlotActor(String slotHex, byte[] slotDigest, SlotLog log, boolean registered) {
            this.slotHex = slotHex;
            this.slotDigest = slotDigest;
            this.log = log;
            this.registered = registered;
        }
    }

    /** In-memory active lease state retained while a slot is {@code ACTIVE}. */
    private static final class LiveLease {
        private final LeaseId leaseId;
        private final WorkspaceRequest request;
        private final CallContext originalAuthority;
        private final GrantIndex grantIndex;
        private final Path jobDir;
        private final List<String> identities;
        private final String mappingDigest;

        private volatile long effectiveExpiryMillis;
        private volatile long monotonicStartNanos;
        private volatile long monotonicBudgetNanos;
        private long chargedBytes;
        private volatile boolean revoking;

        /**
         * Creates a live lease record for an active generation.
         */
        private LiveLease(
                LeaseId leaseId,
                WorkspaceRequest request,
                CallContext originalAuthority,
                GrantIndex grantIndex,
                Path jobDir,
                List<String> identities,
                String mappingDigest,
                long effectiveExpiryMillis,
                long monotonicStartNanos,
                long monotonicBudgetNanos,
                long chargedBytes) {
            this.leaseId = leaseId;
            this.request = request;
            this.originalAuthority = originalAuthority;
            this.grantIndex = grantIndex;
            this.jobDir = jobDir;
            this.identities = List.copyOf(identities);
            this.mappingDigest = mappingDigest;
            this.effectiveExpiryMillis = effectiveExpiryMillis;
            this.monotonicStartNanos = monotonicStartNanos;
            this.monotonicBudgetNanos = monotonicBudgetNanos;
            this.chargedBytes = chargedBytes;
        }

        /**
         * Checks whether this lease has not expired under either wall-clock UTC or monotonic
         * elapsed time (using subtraction to avoid wraparound bugs).
         *
         * @param nowMillis current UTC epoch millis
         * @param nowTickNanos current monotonic ticker value
         * @return {@code true} only when both bounds remain unexpired
         */
        private boolean isLive(long nowMillis, long nowTickNanos) {
            if (revoking || nowMillis >= effectiveExpiryMillis) {
                return false;
            }
            long elapsed = nowTickNanos - monotonicStartNanos;
            return elapsed < monotonicBudgetNanos;
        }
    }
}
