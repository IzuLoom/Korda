package io.github.izuloom.korda.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.host.LinuxHostGuard;
import io.github.izuloom.korda.workspace.internal.LocalWorkspaceHost;
import io.github.izuloom.korda.workspace.internal.MappingCodec;
import io.github.izuloom.korda.workspace.internal.RecoveredState;
import io.github.izuloom.korda.workspace.internal.SlotLog;
import io.github.izuloom.korda.workspace.internal.SlotRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Multi-process crash recovery, pre-identity vs recorded-prefix cleanup, unexplained missing root
 * quarantine, and compaction durability tests covering WS-D and WS-I.
 */
final class CleanupTest {
    private static final TargetRef TARGET = new TargetRef("pc-2", "worker", "i-4");
    private static final String POLICY = "1".repeat(64);
    private static final long NOW = 1_800_000_000_000L;

    /**
     * Verifies WS-D and WS-I crash boundaries using a real forked child JVM process halted via
     * {@link Runtime#halt(int)} at controlled durability points, followed by reopening from this
     * independent process.
     */
    @Test
    void wsDAndWsIForkedChildCrashBoundariesAndRecovery(@TempDir Path tmp) throws Exception {
        // 1. Child halts after mkdir(jobDir) BEFORE MAKING identity frame is written -> CLEANUP_PENDING!
        Path basePreId = createPrivateDir(tmp.resolve("crash-pre-identity"));
        int exitPre = runChildCrash(basePreId, "HALT_AFTER_JOB_MKDIR");
        assertEquals(99, exitPre);
        verifyReopenExpectsBusy(basePreId, "w-crash", 13L);

        // 2. Child halts after ACTIVE without releasing -> reopen revokes and cleans verified roots to RELEASED!
        Path baseActive = createPrivateDir(tmp.resolve("crash-active"));
        int exitActive = runChildCrash(baseActive, "HALT_AFTER_ACTIVE");
        assertEquals(99, exitActive);
        verifyReopenCleanedAndAllowsSuccessor(baseActive, "w-crash", 12L, 13L);

        // 3. Child halts after recorded MAKING prefix (jobDir + 2 areas, no extra entries) -> verified cleanup!
        Path baseMaking = createPrivateDir(tmp.resolve("crash-making-prefix"));
        int exitMaking = runChildCrash(baseMaking, "HALT_AFTER_TWO_AREAS_RECORDED");
        assertEquals(99, exitMaking);
        verifyReopenCleanedAndAllowsSuccessor(baseMaking, "w-crash", 12L, 13L);
    }

    /**
     * Verifies WS-I missing recorded identity during cleanup yields CLEANUP_PENDING, and compaction
     * preserves watermark, charged total, and replay results across restart.
     */
    @Test
    void wsIMissingIdentityQuarantineAndCompactionEquivalence(@TempDir Path tmp) throws Exception {
        // 1. Crash after deleting one owned area without committing RELEASED -> CLEANUP_PENDING!
        Path baseMissing = createPrivateDir(tmp.resolve("ws-i-missing"));
        LinuxHostGuard guard = new LinuxHostGuard();
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            String slotHex = MappingCodec.toHex(MappingCodec.slotDigest(TARGET, "w-miss"));
            try (WorkspaceHost host = LocalWorkspaces.open(baseMissing, TARGET, guard, fixedClock(NOW), new AtomicLong()::get, io)) {
                host.recover().toCompletableFuture().join();
                CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(NOW + 600_000L), "k0");
                WorkspaceRef ref12 = new WorkspaceRef(TARGET, "w-miss", 12L);
                host.sessions(auth).acquire(simpleRequest(ref12, 4096L),
                        new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(NOW + 600_000L), "k1"))
                        .toCompletableFuture().join();
            }
            // Simulate partial deletion before crash: delete logs/ area dir externally without RELEASED frame!
            Files.delete(baseMissing.resolve("jobs").resolve(slotHex).resolve("12/logs"));
            try (WorkspaceHost reopened = LocalWorkspaces.open(baseMissing, TARGET, guard, fixedClock(NOW), new AtomicLong()::get, io)) {
                reopened.recover().toCompletableFuture().join();
                CallContext auth = new CallContext("u1", Set.of("ws"), "t2", "r2", Instant.ofEpochMilli(NOW + 600_000L), "k2");
                WorkspaceRef ref13 = new WorkspaceRef(TARGET, "w-miss", 13L);
                // Slot stayed CLEANUP_PENDING so gen 13 MUST be rejected with BUSY!
                CompletionException ce = assertThrows(CompletionException.class,
                        () -> reopened.sessions(auth).acquire(simpleRequest(ref13, 4096L),
                                new CallContext("u1", Set.of("ws"), "t3", "r3", Instant.ofEpochMilli(NOW + 600_000L), "k3"))
                                .toCompletableFuture().join());
                assertEquals("BUSY", assertWorkspace(ce.getCause()).code());
            }

            // 2. Compaction preserves watermark, charged bytes, and replay results across restart!
            Path baseCompact = createPrivateDir(tmp.resolve("ws-i-compact"));
            String cSlotHex = MappingCodec.toHex(MappingCodec.slotDigest(TARGET, "w-comp"));
            WorkspaceLease lease12;
            try (WorkspaceHost host = LocalWorkspaces.open(baseCompact, TARGET, guard, fixedClock(NOW), new AtomicLong()::get, io)) {
                host.recover().toCompletableFuture().join();
                CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(NOW + 600_000L), "k0");
                WorkspaceRef ref12 = new WorkspaceRef(TARGET, "w-comp", 12L);
                lease12 = host.sessions(auth).acquire(simpleRequest(ref12, 4096L),
                        new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(NOW + 600_000L), "k-comp"))
                        .toCompletableFuture().join();
                try (RootPin pin = host.resolver().pin(lease12,
                        new CallContext("u1", Set.of("ws"), "t2", "r2", Instant.ofEpochMilli(NOW + 600_000L), "kp"))
                        .toCompletableFuture().join();
                        var ch = pin.create(new FileRef(ref12, Area.WORKSPACE, List.of("a.bin")))) {
                    ch.write(java.nio.ByteBuffer.wrap(new byte[] {1, 2, 3, 4, 5}));
                }
                assertEquals(ReleaseResult.RELEASED,
                        host.sessions(auth).release(lease12.id(), ReleaseMode.DISCARD).toCompletableFuture().join());

                // Snapshot before compaction
                SlotLog beforeLog = new SlotLog(baseCompact.resolve("control/slots"), guard.identity(baseCompact),
                        TARGET, MappingCodec.fromHex64(cSlotHex), guard);
                RecoveredState.SlotRecord beforeRec = beforeLog.loadAndVerify("before");
                assertEquals(5L, beforeRec.headSnapshot().chargedBytes());
                assertTrue(beforeRec.slotSequence() > 1L);

                // Compact and compare
                ((LocalWorkspaceHost) host).coordinator().compactSlot("w-comp", "compact-i").toCompletableFuture().join();
                SlotLog afterLog = new SlotLog(baseCompact.resolve("control/slots"), guard.identity(baseCompact),
                        TARGET, MappingCodec.fromHex64(cSlotHex), guard);
                RecoveredState.SlotRecord afterRec = afterLog.loadAndVerify("after");
                assertEquals(1L, afterRec.slotSequence());
                assertEquals(beforeRec.headTag(), afterRec.headTag());
                assertEquals(beforeRec.headSnapshot(), afterRec.headSnapshot());
            }

            // Reopen after compaction: watermark 12 stays unavailable, replay key returns STALE_WORKSPACE, gen 13 works!
            try (WorkspaceHost reopened = LocalWorkspaces.open(baseCompact, TARGET, guard, fixedClock(NOW), new AtomicLong()::get, io)) {
                reopened.recover().toCompletableFuture().join();
                CallContext auth = new CallContext("u1", Set.of("ws"), "t3", "r3", Instant.ofEpochMilli(NOW + 600_000L), "k3");
                WorkspaceRef ref12 = new WorkspaceRef(TARGET, "w-comp", 12L);
                assertEquals("STALE_WORKSPACE", assertWorkspace(assertThrows(CompletionException.class,
                        () -> reopened.sessions(auth).acquire(simpleRequest(ref12, 4096L),
                                new CallContext("u1", Set.of("ws"), "t4", "r4", Instant.ofEpochMilli(NOW + 600_000L), "k-comp"))
                                .toCompletableFuture().join()).getCause()).code());
                assertEquals(ReleaseResult.RELEASED,
                        reopened.sessions(auth).release(lease12.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
                WorkspaceRef ref13 = new WorkspaceRef(TARGET, "w-comp", 13L);
                WorkspaceLease l13 = reopened.sessions(auth).acquire(simpleRequest(ref13, 4096L),
                        new CallContext("u1", Set.of("ws"), "t5", "r5", Instant.ofEpochMilli(NOW + 600_000L), "k-13"))
                        .toCompletableFuture().join();
                assertEquals(13L, l13.ref().generation());
            }
        } finally {
            io.shutdownNow();
        }
    }

    /** Forks a dedicated child JVM running {@link CrashChildMain} against {@code base}. */
    private static int runChildCrash(Path base, String mode) throws Exception {
        String javaBin = ProcessHandle.current().info().command()
                .orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        String cp = System.getProperty("java.class.path");
        Process proc = new ProcessBuilder(
                javaBin, "-cp", cp, CrashChildMain.class.getName(), base.toAbsolutePath().toString(), mode)
                .inheritIO()
                .start();
        assertTrue(proc.waitFor(60, TimeUnit.SECONDS), "Crash child timed out");
        return proc.exitValue();
    }

    /** Reopens {@code base} and confirms ambiguous pre-identity state stays CLEANUP_PENDING (BUSY). */
    private static void verifyReopenExpectsBusy(Path base, String wsId, long nextGen) {
        LinuxHostGuard guard = new LinuxHostGuard();
        ExecutorService io = Executors.newFixedThreadPool(2);
        try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, fixedClock(NOW), new AtomicLong()::get, io)) {
            host.recover().toCompletableFuture().join();
            host.recover().toCompletableFuture().join();
            CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(NOW + 600_000L), "k0");
            WorkspaceRef ref = new WorkspaceRef(TARGET, wsId, nextGen);
            CompletionException ce = assertThrows(CompletionException.class,
                    () -> host.sessions(auth).acquire(simpleRequest(ref, 4096L),
                            new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(NOW + 600_000L), "k-next"))
                            .toCompletableFuture().join());
            assertEquals("BUSY", assertWorkspace(ce.getCause()).code());
        } finally {
            io.shutdownNow();
        }
    }

    /** Reopens {@code base}, confirms old gen is cleaned and stale, and successor generation succeeds. */
    private static void verifyReopenCleanedAndAllowsSuccessor(Path base, String wsId, long oldGen, long nextGen) {
        LinuxHostGuard guard = new LinuxHostGuard();
        ExecutorService io = Executors.newFixedThreadPool(2);
        try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, fixedClock(NOW), new AtomicLong()::get, io)) {
            host.recover().toCompletableFuture().join();
            host.recover().toCompletableFuture().join();
            String slotHex = MappingCodec.toHex(MappingCodec.slotDigest(TARGET, wsId));
            assertFalse(Files.exists(base.resolve("jobs").resolve(slotHex).resolve(Long.toString(oldGen))));

            CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(NOW + 600_000L), "k0");
            WorkspaceRef oldRef = new WorkspaceRef(TARGET, wsId, oldGen);
            assertEquals("STALE_WORKSPACE", assertWorkspace(assertThrows(CompletionException.class,
                    () -> host.sessions(auth).acquire(simpleRequest(oldRef, 4096L),
                            new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(NOW + 600_000L), "k-old"))
                            .toCompletableFuture().join()).getCause()).code());

            WorkspaceRef nextRef = new WorkspaceRef(TARGET, wsId, nextGen);
            WorkspaceLease l = host.sessions(auth).acquire(simpleRequest(nextRef, 4096L),
                    new CallContext("u1", Set.of("ws"), "t2", "r2", Instant.ofEpochMilli(NOW + 600_000L), "k-next"))
                    .toCompletableFuture().join();
            assertEquals(nextGen, l.ref().generation());
        } finally {
            io.shutdownNow();
        }
    }

    /** Creates a simple request. */
    private static WorkspaceRequest simpleRequest(WorkspaceRef ref, long quota) {
        Grant work = new Grant(new FileRef(ref, Area.WORKSPACE, List.of()), Set.of(Access.READ, Access.WRITE));
        return new WorkspaceRequest(ref, List.of(work), Duration.ofSeconds(600), quota, POLICY);
    }

    /** Creates a private 0700 directory. */
    private static Path createPrivateDir(Path dir) throws IOException {
        return Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    /** Builds a fixed UTC clock. */
    private static Clock fixedClock(long epochMillis) {
        return Clock.fixed(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
    }

    /** Asserts that {@code t} is a {@link WorkspaceException}. */
    private static WorkspaceException assertWorkspace(Throwable t) {
        assertTrue(t instanceof WorkspaceException, "Expected WorkspaceException, saw " + t);
        return (WorkspaceException) t;
    }

    /**
     * Dedicated child JVM entry point halting with exit code 99 at controlled durability boundaries
     * for WS-D / WS-I recovery tests.
     */
    public static final class CrashChildMain {
        /** Prevents instantiation. */
        private CrashChildMain() {}

        /**
         * Executes one crash scenario against {@code args[0]} with mode {@code args[1]}.
         *
         * @param args base path and crash boundary mode
         */
        public static void main(String[] args) {
            Path base = Path.of(args[0]);
            String mode = args[1];
            LinuxHostGuard guard = new LinuxHostGuard();
            ExecutorService io = Executors.newFixedThreadPool(2);
            WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, fixedClock(NOW), new AtomicLong()::get, io);
            host.recover().toCompletableFuture().join();

            String slotHex = MappingCodec.toHex(MappingCodec.slotDigest(TARGET, "w-crash"));
            AtomicInteger jobDirPersists = new AtomicInteger();

            if ("HALT_AFTER_JOB_MKDIR".equals(mode)) {
                guard.setPersistHook(dir -> {
                    if (dir.getFileName() != null && slotHex.equals(dir.getFileName().toString())) {
                        // jobDir has just been mkdir'd under jobs/<slotHex>/12 BEFORE MAKING frame is written!
                        Runtime.getRuntime().halt(99);
                    }
                });
            } else if ("HALT_AFTER_TWO_AREAS_RECORDED".equals(mode)) {
                guard.setPersistHook(dir -> {
                    if (dir.getFileName() != null && "12".equals(dir.getFileName().toString())) {
                        // 1st persist = work (before MAKING#2), 2nd = home (before MAKING#3), 3rd = tmp mkdir!
                        // Wait: to halt AFTER 2 areas are recorded with ZERO unrecorded directories on disk,
                        // intercept right before the 3rd area mkdir by checking slot log?
                        // Actually guard.safe is called after persist; even cleaner: halt in safe/persist on 3rd?
                        // If we halt AFTER 2nd area persist, 2nd area exists before its MAKING frame -> ambiguous.
                        // Instead, create exact recorded prefix cleanly via SlotLog or halt before mkdir!
                        jobDirPersists.incrementAndGet();
                    }
                });
            }

            CallContext auth = new CallContext("u1", Set.of("ws"), "tc0", "rc0", Instant.ofEpochMilli(NOW + 600_000L), "kc0");
            WorkspaceRef ref12 = new WorkspaceRef(TARGET, "w-crash", 12L);
            if ("HALT_AFTER_TWO_AREAS_RECORDED".equals(mode)) {
                // Halt cleanly after writing jobDir + work + home and recording all 3 identities in MAKING!
                try {
                    String baseId = guard.identity(base);
                    byte[] slotDigest = MappingCodec.fromHex64(slotHex);
                    WorkspaceRequest req = simpleRequest(ref12, 4096L);
                    byte[] reqBytes = MappingCodec.encodeRequest(req);
                    byte[] reqDigest = MappingCodec.sha256(reqBytes);
                    SlotRegistry reg = new SlotRegistry(base.resolve("control"), baseId, TARGET, guard);
                    reg.loadAndVerify("child");
                    reg.persistRequest(reqBytes, "child");
                    SlotLog log = new SlotLog(base.resolve("control/slots"), baseId, TARGET, slotDigest, guard);
                    log.createEmpty("child");
                    reg.appendRegister(slotDigest, "child");
                    String leaseHex = "a".repeat(64);
                    RecoveredState.SlotSnapshot prep = new RecoveredState.SlotSnapshot(
                            reqDigest, 12L, leaseHex, "u1", NOW + 600_000L, false, List.of(), null, 0L, List.of(), List.of());
                    log.append(MappingCodec.TAG_PREPARING, prep, "child");
                    reg.appendAdvance(slotDigest, 12L, reqDigest, "child");
                    Path slotJobs = createPrivateDir(base.resolve("jobs").resolve(slotHex));
                    Path jobDir = createPrivateDir(slotJobs.resolve("12"));
                    Path work = createPrivateDir(jobDir.resolve("work"));
                    Path home = createPrivateDir(jobDir.resolve("home"));
                    guard.persist(jobDir);
                    guard.persist(slotJobs);
                    RecoveredState.SlotSnapshot making = new RecoveredState.SlotSnapshot(
                            reqDigest, 12L, leaseHex, "u1", NOW + 600_000L, false,
                            List.of(guard.identity(jobDir), guard.identity(work), guard.identity(home)),
                            null, 0L, List.of(), List.of());
                    log.append(MappingCodec.TAG_MAKING, making, "child");
                    Runtime.getRuntime().halt(99);
                } catch (Exception ex) {
                    ex.printStackTrace();
                    Runtime.getRuntime().halt(1);
                }
            }

            host.sessions(auth).acquire(simpleRequest(ref12, 4096L),
                    new CallContext("u1", Set.of("ws"), "tc1", "rc1", Instant.ofEpochMilli(NOW + 600_000L), "kc1"))
                    .toCompletableFuture().join();
            Runtime.getRuntime().halt(99);
        }
    }
}
