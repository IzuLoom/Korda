package io.github.izuloom.korda.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.host.LinuxHostGuard;
import io.github.izuloom.korda.workspace.internal.LocalWorkspaceHost;
import io.github.izuloom.korda.workspace.internal.MappingCodec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Concurrency, replay idempotency, monotonic expiry, release/pin race, and grant-filtering tests
 * covering WS-C, WS-G, and WS-M.
 */
final class LeaseRaceTest {
    private static final TargetRef TARGET = new TargetRef("pc-2", "worker", "i-4");
    private static final String POLICY = "1".repeat(64);
    private static final String ZEROS_64 = "0".repeat(64);

    /**
     * Verifies WS-G renew oracle, 32-way concurrent identical acquire joining behind a barrier,
     * cross-slot IDEMPOTENCY_CONFLICT, observer cancellation isolation, and non-repeating renew.
     */
    @Test
    void wsGRenewOracleBarrierAcquireConflictAndCancellation(@TempDir Path tmp) throws Exception {
        // 1. WS-G renew preimage oracle: 97 bytes, exact SHA-256
        byte[] renewPre = MappingCodec.encodeRenewPreimage(new LeaseId(ZEROS_64), Duration.ofMillis(90_000L));
        assertEquals(97, renewPre.length);
        assertEquals(
                "4ea0d4143e319768ff6a7d30af26fb251589ca231218789c8243d7650c6db360",
                MappingCodec.toHex(MappingCodec.sha256(renewPre)));

        // 2. Barrier-start 32 identical acquires + 1 changed request in a different slot under same key
        Path base = createPrivateDir(tmp.resolve("ws-g-race"));
        LinuxHostGuard guard = new LinuxHostGuard();
        long now = 1_800_000_000_000L;
        MutableClock clock = new MutableClock(now);
        AtomicLong ticker = new AtomicLong(10_000_000_000L);
        ExecutorService io = Executors.newFixedThreadPool(4);

        try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, clock, ticker::get, io)) {
            host.recover().toCompletableFuture().join();

            CountDownLatch enteredBeforePreparing = new CountDownLatch(1);
            CountDownLatch releaseBarrier = new CountDownLatch(1);
            AtomicBoolean armed = new AtomicBoolean(true);
            guard.setPersistHook(dir -> {
                if (armed.get() && dir.getFileName() != null && "requests".equals(dir.getFileName().toString())) {
                    if (armed.compareAndSet(true, false)) {
                        enteredBeforePreparing.countDown();
                        try {
                            assertTrue(releaseBarrier.await(10, TimeUnit.SECONDS));
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            });

            CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(now + 3_600_000L), "k0");
            Workspaces sessions = host.sessions(auth);
            WorkspaceRef ref12 = new WorkspaceRef(TARGET, "w-8", 12L);
            WorkspaceRequest req12 = simpleRequest(ref12, 1048576L);
            CallContext call = new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(now + 3_600_000L), "same-key");

            // Submit first acquire so it hits the barrier before PREPARING
            List<CompletionStage<WorkspaceLease>> stages = new ArrayList<>();
            stages.add(sessions.acquire(req12, call));
            assertTrue(enteredBeforePreparing.await(10, TimeUnit.SECONDS));

            // Submit 31 more identical acquires AND 1 changed request in a DIFFERENT slot under same key
            for (int i = 1; i < 32; i++) {
                CallContext dupCall = new CallContext("u1", Set.of("ws"), "t-" + i, "r-" + i, Instant.ofEpochMilli(now + 3_600_000L), "same-key");
                stages.add(sessions.acquire(req12, dupCall));
            }
            WorkspaceRef otherSlotRef = new WorkspaceRef(TARGET, "w-other", 1L);
            WorkspaceRequest otherSlotReq = simpleRequest(otherSlotRef, 2048L);
            CompletionStage<WorkspaceLease> conflictStage = sessions.acquire(otherSlotReq, call);

            // Conflict in another slot resolves immediately even while slot w-8 is held at barrier!
            CompletionException conflictErr = assertThrows(CompletionException.class,
                    () -> conflictStage.toCompletableFuture().join());
            assertEquals("IDEMPOTENCY_CONFLICT", assertWorkspace(conflictErr.getCause()).code());

            // Open barrier; all 32 identical calls complete with the EXACT same WorkspaceLease
            releaseBarrier.countDown();
            Set<WorkspaceLease> uniqueLeases = new HashSet<>();
            for (CompletionStage<WorkspaceLease> stage : stages) {
                uniqueLeases.add(stage.toCompletableFuture().join());
            }
            assertEquals(1, uniqueLeases.size());
            WorkspaceLease lease = uniqueLeases.iterator().next();

            // Verify 7 owned directories (job root + 6 sibling areas) and exactly 1 PREPARING + 1 ACTIVE
            String slotHex = MappingCodec.toHex(MappingCodec.slotDigest(TARGET, "w-8"));
            Path jobDir = base.resolve("jobs").resolve(slotHex).resolve("12");
            assertTrue(Files.isDirectory(jobDir));
            for (String areaDir : MappingCodec.AREA_SIBLING_NAMES) {
                assertTrue(Files.isDirectory(jobDir.resolve(areaDir)));
            }
            List<MappingCodec.ParsedFrame> frames = readSlotFrames(base, guard.identity(base), slotHex);
            assertEquals(1, frames.stream().filter(f -> f.tag() == MappingCodec.TAG_PREPARING).count());
            assertEquals(1, frames.stream().filter(f -> f.tag() == MappingCodec.TAG_ACTIVE).count());

            // 3. Renew twice with frozen time under single key -> identical expiry, 1 ACTIVE mutation
            int activeBefore = (int) frames.stream().filter(f -> f.tag() == MappingCodec.TAG_ACTIVE).count();
            CallContext renewCtx = new CallContext("u1", Set.of("ws"), "tr1", "rr1", Instant.ofEpochMilli(now + 3_600_000L), "renew-k1");
            WorkspaceLease r1 = sessions.renew(lease.id(), Duration.ofMillis(90_000L), renewCtx).toCompletableFuture().join();
            WorkspaceLease r2 = sessions.renew(lease.id(), Duration.ofMillis(90_000L), renewCtx).toCompletableFuture().join();
            assertEquals(r1, r2);
            List<MappingCodec.ParsedFrame> framesAfterRenew = readSlotFrames(base, guard.identity(base), slotHex);
            assertEquals(activeBefore + 1, framesAfterRenew.stream().filter(f -> f.tag() == MappingCodec.TAG_ACTIVE).count());

            // Different TTL under same renew key -> IDEMPOTENCY_CONFLICT
            CompletionException renewConflict = assertThrows(CompletionException.class,
                    () -> sessions.renew(lease.id(), Duration.ofMillis(120_000L), renewCtx).toCompletableFuture().join());
            assertEquals("IDEMPOTENCY_CONFLICT", assertWorkspace(renewConflict.getCause()).code());

            // Deny extra scope, changed subject, and revoked session without revealing prior identity
            CallContext extraScope = new CallContext("u1", Set.of("ws", "admin"), "tx", "rx", Instant.ofEpochMilli(now + 3_600_000L), "kx");
            assertEquals("ACCESS_DENIED", assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.describe(ref12, extraScope).toCompletableFuture().join()).getCause()).code());

            CallContext otherSubj = new CallContext("u2", Set.of("ws"), "ty", "ry", Instant.ofEpochMilli(now + 3_600_000L), "ky");
            assertEquals("ACCESS_DENIED", assertWorkspace(assertThrows(CompletionException.class,
                    () -> host.sessions(otherSubj).renew(lease.id(), Duration.ofMillis(10_000L), otherSubj)
                            .toCompletableFuture().join()).getCause()).code());

            // 4. Separate run: cancel 1 dependent waiter before barrier opens -> other 31 still complete!
            CountDownLatch cancelEntered = new CountDownLatch(1);
            CountDownLatch cancelRelease = new CountDownLatch(1);
            AtomicBoolean cancelArmed = new AtomicBoolean(true);
            guard.setPersistHook(dir -> {
                if (cancelArmed.get() && dir.getFileName() != null && "requests".equals(dir.getFileName().toString())) {
                    if (cancelArmed.compareAndSet(true, false)) {
                        cancelEntered.countDown();
                        try {
                            assertTrue(cancelRelease.await(10, TimeUnit.SECONDS));
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            });
            WorkspaceRef cancelRef = new WorkspaceRef(TARGET, "w-cancel", 1L);
            WorkspaceRequest cancelReq = simpleRequest(cancelRef, 4096L);
            CallContext cancelCtx = new CallContext("u1", Set.of("ws"), "tc", "rc", Instant.ofEpochMilli(now + 3_600_000L), "cancel-key");
            List<CompletableFuture<WorkspaceLease>> cancelFutures = new ArrayList<>();
            cancelFutures.add(sessions.acquire(cancelReq, cancelCtx).toCompletableFuture());
            assertTrue(cancelEntered.await(10, TimeUnit.SECONDS));
            for (int i = 1; i < 32; i++) {
                cancelFutures.add(sessions.acquire(cancelReq, cancelCtx).toCompletableFuture());
            }
            // Cancel the FIRST waiter's observer stage before barrier opens!
            assertTrue(cancelFutures.get(0).cancel(true));
            cancelRelease.countDown();
            Set<WorkspaceLease> surviving = new HashSet<>();
            for (int i = 1; i < 32; i++) {
                surviving.add(cancelFutures.get(i).join());
            }
            assertEquals(1, surviving.size());
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies WS-C monotonic expiry despite wall-clock regression, successor generation gating,
     * and 100-iteration release vs pin concurrency race.
     */
    @Test
    void wsCMonotonicExpirySuccessorAndReleasePinRace(@TempDir Path tmp) throws Exception {
        Path base = createPrivateDir(tmp.resolve("ws-c-base"));
        LinuxHostGuard guard = new LinuxHostGuard();
        long now = 1_800_000_000_000L;
        MutableClock clock = new MutableClock(now);
        AtomicLong ticker = new AtomicLong(1_000_000_000L);
        ExecutorService io = Executors.newFixedThreadPool(4);

        try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, clock, ticker::get, io)) {
            host.recover().toCompletableFuture().join();
            CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(now + 3_600_000L), "k0");
            Workspaces sessions = host.sessions(auth);
            WorkspaceRef ref12 = new WorkspaceRef(TARGET, "w-8", 12L);
            WorkspaceLease lease12 = sessions.acquire(simpleRequest(ref12, 4096L),
                    new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(now + 3_600_000L), "acq-12"))
                    .toCompletableFuture().join();

            // Second generation cannot run concurrently while 12 is active -> BUSY
            WorkspaceRef ref13 = new WorkspaceRef(TARGET, "w-8", 13L);
            assertEquals("BUSY", assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.acquire(simpleRequest(ref13, 4096L),
                            new CallContext("u1", Set.of("ws"), "t2", "r2", Instant.ofEpochMilli(now + 3_600_000L), "acq-13"))
                            .toCompletableFuture().join()).getCause()).code());

            // Advance monotonic ticker past TTL (600s) while wall clock REGRESSES 10s -> deny pin & renew!
            clock.setMillis(now - 10_000L);
            ticker.addAndGet(TimeUnit.SECONDS.toNanos(601));
            CallContext call = new CallContext("u1", Set.of("ws"), "t3", "r3", Instant.ofEpochMilli(now + 3_600_000L), "k-exp");
            assertEquals("STALE_WORKSPACE", assertWorkspace(assertThrows(CompletionException.class,
                    () -> host.resolver().pin(lease12, call).toCompletableFuture().join()).getCause()).code());
            assertEquals("STALE_WORKSPACE", assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.renew(lease12.id(), Duration.ofSeconds(10), call).toCompletableFuture().join()).getCause()).code());

            // Restore clock, release gen 12, grant gen 13, reject gen 12
            clock.setMillis(now);
            assertEquals(ReleaseResult.RELEASED, sessions.release(lease12.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
            WorkspaceLease lease13 = sessions.acquire(simpleRequest(ref13, 4096L),
                    new CallContext("u1", Set.of("ws"), "t4", "r4", Instant.ofEpochMilli(now + 3_600_000L), "acq-13b"))
                    .toCompletableFuture().join();
            assertEquals(13L, lease13.ref().generation());
            assertEquals(ReleaseResult.RELEASED, sessions.release(lease13.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
            assertEquals("STALE_WORKSPACE", assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.acquire(simpleRequest(ref12, 4096L),
                            new CallContext("u1", Set.of("ws"), "t5", "r5", Instant.ofEpochMilli(now + 3_600_000L), "acq-12-again"))
                            .toCompletableFuture().join()).getCause()).code());

            // Race release and pin 100 times -> always either live protected pin or refusal, zero leaked pins!
            ExecutorService racers = Executors.newFixedThreadPool(2);
            try {
                for (int i = 0; i < 100; i++) {
                    long gen = 100L + i;
                    WorkspaceRef ref = new WorkspaceRef(TARGET, "w-race", gen);
                    WorkspaceLease l = sessions.acquire(simpleRequest(ref, 4096L),
                            new CallContext("u1", Set.of("ws"), "tr-" + i, "rr-" + i, Instant.ofEpochMilli(now + 3_600_000L), "k-race-" + i))
                            .toCompletableFuture().join();
                    CyclicBarrier barrier = new CyclicBarrier(2);
                    AtomicReference<Throwable> unexpected = new AtomicReference<>();
                    CompletableFuture<Void> pinTask = CompletableFuture.runAsync(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            RootPin p = host.resolver().pin(l,
                                    new CallContext("u1", Set.of("ws"), "tp-" + gen, "rp-" + gen, Instant.ofEpochMilli(now + 3_600_000L), "kp-" + gen))
                                    .toCompletableFuture().join();
                            try (p) {
                                Path dir = p.directory(new FileRef(ref, Area.WORKSPACE, List.of()), Access.READ);
                                assertTrue(Files.isDirectory(dir));
                            }
                        } catch (CompletionException ce) {
                            WorkspaceException we = assertWorkspace(ce.getCause());
                            assertTrue(Set.of("STALE_WORKSPACE", "BUSY", "UNSAFE_PATH").contains(we.code()),
                                    "Unexpected pin race error: " + we.code());
                        } catch (WorkspaceException we) {
                            assertTrue(Set.of("STALE_WORKSPACE", "BUSY", "UNSAFE_PATH").contains(we.code()),
                                    "Unexpected pin op race error: " + we.code());
                        } catch (Throwable t) {
                            unexpected.set(t);
                        }
                    }, racers);
                    CompletableFuture<ReleaseResult> relTask = CompletableFuture.supplyAsync(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                            return sessions.release(l.id(), ReleaseMode.DISCARD).toCompletableFuture().join();
                        } catch (Throwable t) {
                            unexpected.set(t);
                            return null;
                        }
                    }, racers);
                    pinTask.join();
                    ReleaseResult rr = relTask.join();
                    assertEquals(null, unexpected.get());
                    assertEquals(ReleaseResult.RELEASED, rr);
                }
            } finally {
                racers.shutdownNow();
            }
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies WS-M: partial grant authorization refusal (no partial filtering), full reauthorization,
     * release gen 12 -> acquire gen 13 -> replay gen 12 release as owner and foreign caller with zero
     * deletes under gen 13, repeated after compaction.
     */
    @Test
    void wsMGrantFilteringRefusalAndOldReleaseReceiptSafety(@TempDir Path tmp) throws Exception {
        Path base = createPrivateDir(tmp.resolve("ws-m-base"));
        LinuxHostGuard guard = new LinuxHostGuard();
        long now = 1_800_000_000_000L;
        MutableClock clock = new MutableClock(now);
        AtomicLong ticker = new AtomicLong(1_000_000_000L);
        ExecutorService io = Executors.newFixedThreadPool(4);

        try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, clock, ticker::get, io)) {
            host.recover().toCompletableFuture().join();
            CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(now + 3_600_000L), "k0");
            Workspaces sessions = host.sessions(auth);

            WorkspaceRef ref12 = new WorkspaceRef(TARGET, "w-8", 12L);
            Grant parentRw = new Grant(new FileRef(ref12, Area.WORKSPACE, List.of("src")), Set.of(Access.READ, Access.WRITE));
            Grant childRo = new Grant(new FileRef(ref12, Area.WORKSPACE, List.of("src", "locked")), Set.of(Access.READ));
            WorkspaceRequest req12 = new WorkspaceRequest(
                    ref12, List.of(parentRw, childRo), Duration.ofSeconds(600), 4096L, POLICY);
            WorkspaceLease lease12 = sessions.acquire(req12,
                    new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(now + 3_600_000L), "k-12"))
                    .toCompletableFuture().join();

            // Guard permits parent only (rejects any grant list containing childRo) -> deny describe, pin, renew!
            guard.setPolicy((a, c, r, grants) -> grants.stream().noneMatch(g -> g.subtree().segments().contains("locked")));
            CallContext cDeny = new CallContext("u1", Set.of("ws"), "t2", "r2", Instant.ofEpochMilli(now + 3_600_000L), "k-deny");
            assertEquals("ACCESS_DENIED", assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.describe(ref12, cDeny).toCompletableFuture().join()).getCause()).code());
            assertEquals("ACCESS_DENIED", assertWorkspace(assertThrows(CompletionException.class,
                    () -> host.resolver().pin(lease12, cDeny).toCompletableFuture().join()).getCause()).code());
            assertEquals("ACCESS_DENIED", assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.renew(lease12.id(), Duration.ofSeconds(10), cDeny).toCompletableFuture().join()).getCause()).code());

            // Reauthorize both -> describe returns BOTH parent and child!
            guard.setPolicy((a, c, r, grants) -> a.subject().equals(c.subject()) && !c.scopes().isEmpty());
            WorkspaceView view = sessions.describe(ref12, cDeny).toCompletableFuture().join();
            assertEquals(2, view.grants().size());
            assertTrue(view.grants().contains(childRo));

            // Release gen 12 with DISCARD, acquire gen 13 under fresh key, create marker file in gen 13
            assertEquals(ReleaseResult.RELEASED, sessions.release(lease12.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
            WorkspaceRef ref13 = new WorkspaceRef(TARGET, "w-8", 13L);
            WorkspaceLease lease13 = sessions.acquire(simpleRequest(ref13, 4096L),
                    new CallContext("u1", Set.of("ws"), "t3", "r3", Instant.ofEpochMilli(now + 3_600_000L), "k-13"))
                    .toCompletableFuture().join();
            try (RootPin pin13 = host.resolver().pin(lease13,
                    new CallContext("u1", Set.of("ws"), "t4", "r4", Instant.ofEpochMilli(now + 3_600_000L), "k-pin13"))
                    .toCompletableFuture().join();
                    var ch = pin13.create(new FileRef(ref13, Area.WORKSPACE, List.of("keep.txt")))) {
                ch.write(java.nio.ByteBuffer.wrap(new byte[] {'o', 'k'}));
            }
            String slotHex = MappingCodec.toHex(MappingCodec.slotDigest(TARGET, "w-8"));
            Path gen13File = base.resolve("jobs").resolve(slotHex).resolve("13/work/keep.txt");
            assertTrue(Files.isRegularFile(gen13File));

            // Replay gen 12 release as owner -> RELEASED, ZERO deletes under gen 13; foreign caller -> ACCESS_DENIED
            assertEquals(ReleaseResult.RELEASED, sessions.release(lease12.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
            assertTrue(Files.isRegularFile(gen13File));

            CallContext foreignAuth = new CallContext("foreign", Set.of("ws"), "tf", "rf", Instant.ofEpochMilli(now + 3_600_000L), "kf");
            assertEquals("ACCESS_DENIED", assertWorkspace(assertThrows(CompletionException.class,
                    () -> host.sessions(foreignAuth).release(lease12.id(), ReleaseMode.DISCARD).toCompletableFuture().join()).getCause()).code());

            // Compact slot log and repeat old release replay checks!
            ((LocalWorkspaceHost) host).coordinator().compactSlot("w-8", "compact-m").toCompletableFuture().join();
            assertEquals(ReleaseResult.RELEASED, sessions.release(lease12.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
            assertTrue(Files.isRegularFile(gen13File));
            assertEquals("ACCESS_DENIED", assertWorkspace(assertThrows(CompletionException.class,
                    () -> host.sessions(foreignAuth).release(lease12.id(), ReleaseMode.DISCARD).toCompletableFuture().join()).getCause()).code());
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Cancelling the sole observer while the resolver checks the fence must leave the same
     * lease pinnable without administrative recovery.
     *
     * @param tmp private test root
     * @throws Exception if filesystem setup, synchronization or delivery fails
     */
    @Test
    void cancelledPinDoesNotStrandTheExclusiveFence(@TempDir Path tmp) throws Exception {
        Path base = createPrivateDir(tmp.resolve("cancel-pin"));
        LinuxHostGuard guard = new LinuxHostGuard();
        CallContext call = new CallContext("u1", Set.of("ws"), "t1", "r1",
                Instant.ofEpochMilli(System.currentTimeMillis() + 60_000), "pin");
        WorkspaceRef ref = new WorkspaceRef(TARGET, "pin-slot", 1);
        try (var io = Executors.newSingleThreadExecutor();
                WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, Clock.systemUTC(), System::nanoTime, io)) {
            host.recover().toCompletableFuture().join();
            Workspaces sessions = host.sessions(call);
            WorkspaceLease lease = sessions.acquire(simpleRequest(ref, 4096), call).toCompletableFuture().join();
            CompletableFuture<Void> entered = new CompletableFuture<>();
            CompletableFuture<Void> proceed = new CompletableFuture<>();
            guard.setQuiescentPredicate(ignored -> {
                entered.complete(null);
                proceed.orTimeout(10, TimeUnit.SECONDS).join();
                return true;
            });
            CompletableFuture<RootPin> pending = host.resolver().pin(lease, call).toCompletableFuture();
            try {
                entered.get(5, TimeUnit.SECONDS);
                assertTrue(pending.cancel(false));
            } finally {
                proceed.complete(null);
            }
            try (RootPin pin = host.resolver().pin(lease, call).toCompletableFuture().get(5, TimeUnit.SECONDS)) {
                assertTrue(Files.isDirectory(pin.directory(new FileRef(ref, Area.WORKSPACE, List.of()), Access.READ)));
            }
            assertEquals(ReleaseResult.RELEASED, sessions.release(lease.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
        }
    }

    /**
     * Holds the first renewal after key admission and attempts to commit the same key for a
     * different slot. Only one journal may contain a live receipt after restart.
     *
     * @param tmp private test root
     * @throws Exception if setup, barrier coordination or recovery fails
     */
    @Test
    void renewClaimsItsKeyAcrossSlotsBeforeWriting(@TempDir Path tmp) throws Exception {
        Path base = createPrivateDir(tmp.resolve("renew-race"));
        LinuxHostGuard guard = new LinuxHostGuard();
        Instant deadline = Instant.ofEpochMilli(System.currentTimeMillis() + 120_000);
        CallContext first = new CallContext("u1", Set.of("ws"), "t1", "r1", deadline, "first");
        CallContext second = new CallContext("u1", Set.of("ws"), "t2", "r2", deadline, "second");
        AtomicBoolean pause = new AtomicBoolean();
        CompletableFuture<Void> entered = new CompletableFuture<>();
        CompletableFuture<Void> proceed = new CompletableFuture<>();
        try (var io = Executors.newFixedThreadPool(2)) {
            try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, Clock.systemUTC(), () -> {
                if (pause.compareAndSet(true, false)) {
                    entered.complete(null);
                    proceed.orTimeout(10, TimeUnit.SECONDS).join();
                }
                return System.nanoTime();
            }, io)) {
                host.recover().toCompletableFuture().join();
                Workspaces sessions = host.sessions(first);
                WorkspaceLease a = sessions.acquire(simpleRequest(new WorkspaceRef(TARGET, "a", 1), 4096), first)
                        .toCompletableFuture().join();
                WorkspaceLease b = sessions.acquire(simpleRequest(new WorkspaceRef(TARGET, "b", 1), 4096), second)
                        .toCompletableFuture().join();
                guard.setPolicy((authority, call, ref, grants) -> !authority.equals(first));
                CompletionException denied = assertThrows(CompletionException.class, () ->
                        host.sessions(second).renew(a.id(), Duration.ofSeconds(30), second).toCompletableFuture().join());
                assertEquals("ACCESS_DENIED", assertWorkspace(denied.getCause()).code());
                guard.setPolicy((authority, call, ref, grants) -> authority.subject().equals(call.subject()));
                pause.set(true);
                var winner = sessions.renew(a.id(), Duration.ofSeconds(30), first);
                try {
                    entered.get(5, TimeUnit.SECONDS);
                    CompletionException conflict = assertThrows(CompletionException.class, () ->
                            sessions.renew(b.id(), Duration.ofSeconds(30), first).toCompletableFuture().join());
                    assertEquals("IDEMPOTENCY_CONFLICT", assertWorkspace(conflict.getCause()).code());
                } finally {
                    proceed.complete(null);
                }
                assertEquals(a.id(), winner.toCompletableFuture().join().id());
            }
            try (WorkspaceHost reopened = LocalWorkspaces.open(base, TARGET, guard, Clock.systemUTC(), System::nanoTime, io)) {
                reopened.recover().toCompletableFuture().join();
                Workspaces sessions = reopened.sessions(first);
                assertEquals("STALE_WORKSPACE", assertWorkspace(assertThrows(CompletionException.class, () ->
                        sessions.acquire(simpleRequest(new WorkspaceRef(TARGET, "a", 1), 4096), first)
                                .toCompletableFuture().join()).getCause()).code());
            }
        }
    }

    /**
     * Reuses acquisition and renewal keys exactly at their 24-hour boundary without resetting
     * the generation high-water mark.
     *
     * @param tmp private test root
     * @throws IOException if the test directory cannot be created
     */
    @Test
    void expiredReceiptsDoNotBlockLaterGenerations(@TempDir Path tmp) throws IOException {
        Path base = createPrivateDir(tmp.resolve("expiry"));
        long now = 1_800_000_000_000L;
        MutableClock clock = new MutableClock(now);
        CallContext call = new CallContext("u1", Set.of("ws"), "t1", "r1",
                Instant.ofEpochMilli(now).plus(Duration.ofDays(2)), "key");
        WorkspaceRef first = new WorkspaceRef(TARGET, "expiry", 1);
        WorkspaceRequest next = simpleRequest(new WorkspaceRef(TARGET, "expiry", 2), 4096);
        try (var io = Executors.newSingleThreadExecutor();
                WorkspaceHost host = LocalWorkspaces.open(base, TARGET, new LinuxHostGuard(), clock, System::nanoTime, io)) {
            host.recover().toCompletableFuture().join();
            Workspaces sessions = host.sessions(call);
            WorkspaceLease lease = sessions.acquire(simpleRequest(first, 4096), call).toCompletableFuture().join();
            sessions.renew(lease.id(), Duration.ofSeconds(10), call).toCompletableFuture().join();
            assertEquals(ReleaseResult.RELEASED, sessions.release(lease.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
            clock.setMillis(now + 86_399_999L);
            assertEquals("IDEMPOTENCY_CONFLICT", assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.acquire(next, call).toCompletableFuture().join()).getCause()).code());
            clock.setMillis(now + 86_400_000L);
            assertEquals("STALE_WORKSPACE", assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.acquire(simpleRequest(first, 4096), call).toCompletableFuture().join()).getCause()).code());
            WorkspaceLease renewed = sessions.acquire(next, call).toCompletableFuture().join();
            assertEquals(next.ref(), sessions.renew(renewed.id(), Duration.ofSeconds(15), call)
                    .toCompletableFuture().join().ref());
        }
    }

    /**
     * A rejected worker must fail all requests that joined its queue during scheduling. The next
     * submission must be able to start a fresh worker and close the host without orphaned work.
     *
     * @param tmp private test root
     * @throws Exception if setup or the controlled scheduling race fails
     */
    @Test
    void rejectionFailsConcurrentWaitersWithTheirOwnTrace(@TempDir Path tmp) throws Exception {
        Path base = createPrivateDir(tmp.resolve("rejected"));
        Instant deadline = Instant.ofEpochMilli(System.currentTimeMillis() + 120_000);
        CallContext first = new CallContext("u1", Set.of("ws"), "t1", "r1", deadline, "key");
        CallContext second = new CallContext("u1", Set.of("ws"), "t2", "r2", deadline, "key");
        WorkspaceRequest request = simpleRequest(new WorkspaceRef(TARGET, "retry", 1), 4096);
        CompletableFuture<Void> scheduling = new CompletableFuture<>();
        CompletableFuture<Void> reject = new CompletableFuture<>();
        AtomicBoolean armed = new AtomicBoolean();
        try (var io = Executors.newFixedThreadPool(2);
                WorkspaceHost host = LocalWorkspaces.open(base, TARGET, new LinuxHostGuard(),
                        Clock.systemUTC(), System::nanoTime, task -> {
                            if (armed.compareAndSet(true, false)) {
                                scheduling.complete(null);
                                reject.orTimeout(10, TimeUnit.SECONDS).join();
                                throw new RejectedExecutionException();
                            }
                            io.execute(task);
                        })) {
            host.recover().toCompletableFuture().join();
            Workspaces sessions = host.sessions(first);
            armed.set(true);
            var initial = CompletableFuture.supplyAsync(() -> sessions.acquire(request, first), io);
            scheduling.get(5, TimeUnit.SECONDS);
            var queued = sessions.acquire(request, second).toCompletableFuture();
            reject.complete(null);
            var rejected = initial.get(5, TimeUnit.SECONDS).toCompletableFuture();
            boolean waiterFinished = queued.isDone();
            WorkspaceLease lease = sessions.acquire(request, first).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(ReleaseResult.RELEASED, sessions.release(lease.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
            assertTrue(waiterFinished);
            assertEquals("BUSY", assertWorkspace(assertThrows(CompletionException.class, rejected::join).getCause()).code());
            WorkspaceException error = assertWorkspace(assertThrows(CompletionException.class, queued::join).getCause());
            assertEquals("BUSY", error.code());
            assertEquals(second.traceId(), error.traceId());
        }
    }

    /** Creates a simple read/write WorkspaceRequest for {@code ref}. */
    private static WorkspaceRequest simpleRequest(WorkspaceRef ref, long quota) {
        Grant work = new Grant(new FileRef(ref, Area.WORKSPACE, List.of()), Set.of(Access.READ, Access.WRITE, Access.EXECUTE));
        Grant art = new Grant(new FileRef(ref, Area.ARTIFACTS, List.of()), Set.of(Access.READ, Access.WRITE, Access.EXPORT));
        return new WorkspaceRequest(ref, List.of(work, art), Duration.ofSeconds(600), quota, POLICY);
    }

    /** Reads verified slot log frames directly for assertion counts. */
    private static List<MappingCodec.ParsedFrame> readSlotFrames(Path base, String baseId, String slotHex) throws IOException {
        byte[] bytes = Files.readAllBytes(base.resolve("control/slots").resolve(slotHex + ".log"));
        int offset = MappingCodec.verifySlotHeader(bytes, baseId, TARGET, MappingCodec.fromHex64(slotHex));
        return MappingCodec.readFrames(bytes, offset);
    }

    /** Creates a private 0700 directory. */
    private static Path createPrivateDir(Path dir) throws IOException {
        return Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    /** Asserts that {@code t} is a {@link WorkspaceException}. */
    private static WorkspaceException assertWorkspace(Throwable t) {
        assertTrue(t instanceof WorkspaceException, "Expected WorkspaceException, saw " + t);
        return (WorkspaceException) t;
    }

    /** Controllable UTC clock for deterministic expiry and regression tests. */
    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        /** Creates a mutable UTC clock initialized to {@code initialMillis}. */
        private MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        /** Updates the clock's current epoch milliseconds. */
        private void setMillis(long next) {
            millis.set(next);
        }

        /** Returns {@link ZoneOffset#UTC}. */
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        /** Returns this clock unchanged since UTC is fixed. */
        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        /** Returns the current UTC instant. */
        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }
}
