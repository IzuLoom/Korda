package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.internal.RecoveryLoop;
import io.github.izuloom.korda.execution.journal.CrashCutHelper;
import io.github.izuloom.korda.execution.journal.DurableFileJournal;
import io.github.izuloom.korda.execution.journal.TestClock;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Process-death crash-cut recovery tests, epoch-fenced dual-owner takeover races, and 257-job
 * finite keyset pagination sweeps (XA-E, XA-M).
 */
class RecoveryTest {
    private static final Instant T0 = Instant.ofEpochMilli(1_700_000_000_000L);

    /** Spawns real child JVMs halted abruptly after each durability boundary and verifies restart recovery (XA-E, XA-M). */
    @Test
    void childProcessCrashCutsRecoverCleanlyWithoutDuplicateStarts(@TempDir Path dir) throws Exception {
        // 1. Crash after reservation (pre-intent) -> reopening can advance and run ONCE!
        Path preIntentDir = dir.resolve("after-reserve");
        runCrashChild(preIntentDir, "after-reserve");
        TestClock clock1 = new TestClock(T0.plusSeconds(35));
        DurableFileJournal j1 = new DurableFileJournal(
                preIntentDir, TestFixtures.TARGET, clock1, 8, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        assertEquals(Phase.QUEUED, j1.load(TestFixtures.EXEC_E9).phase());
        long[] preCounts = j1.countsFor(TestFixtures.EXEC_E9);
        assertEquals(1L, preCounts[0]);
        assertEquals(1L, preCounts[1]);
        assertEquals(0L, preCounts[2]);

        TestFixtures.FakeBackend b1 = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock1);
        TestFixtures.StubWorkspaceAccess ws = new TestFixtures.StubWorkspaceAccess(clock1);
        TestFixtures.NoopArtifactStore art = new TestFixtures.NoopArtifactStore(clock1);
        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try {
            try (ExecutionRuntime rt = ExecutionRuntime.open(
                    b1, new HostServices(j1, j1, ws, art, j1, j1, clock1, clock1, io, timers, 8, 2))) {
                assertTrue(rt != null);
                long dl = System.currentTimeMillis() + 5_000L;
                while (j1.load(TestFixtures.EXEC_E9).phase() != Phase.RECORDED && System.currentTimeMillis() < dl) {
                    Thread.sleep(20L);
                }
                assertEquals(Phase.RECORDED, j1.load(TestFixtures.EXEC_E9).phase());
                assertEquals(1, b1.startCount());
            }

            // 2. Crash after intent / OS creation / identity before publish / exit before terminal -> UNKNOWN & ZERO starts!
            for (String cut : List.of("after-intent", "after-os-before-identity", "after-identity-before-publish", "after-exit-before-terminal")) {
                Path cutDir = dir.resolve(cut);
                runCrashChild(cutDir, cut);
                TestClock clock = new TestClock(T0.plusSeconds(35));
                DurableFileJournal j = new DurableFileJournal(
                        cutDir, TestFixtures.TARGET, clock, 8, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
                TestFixtures.FakeBackend b = new TestFixtures.FakeBackend(ExecutionMode.SANDBOX_REQUIRED, clock);
                try (ExecutionRuntime rt = ExecutionRuntime.open(
                        b, new HostServices(j, j, ws, art, j, j, clock, clock, io, timers, 8, 2))) {
                    assertTrue(rt != null);
                    long dl = System.currentTimeMillis() + 5_000L;
                    while (b.recoverCount() == 0 && System.currentTimeMillis() < dl) {
                        Thread.sleep(20L);
                    }
                    assertTrue(b.recoverCount() >= 1, "Expected recover on " + cut);
                    assertEquals(0, b.startCount(), "Must NEVER launch a second process on " + cut);
                    // Wait for UNKNOWN observation commit.
                    long dl2 = System.currentTimeMillis() + 5_000L;
                    while (j.load(TestFixtures.EXEC_E9).observation() != Observation.UNKNOWN
                            && System.currentTimeMillis() < dl2) {
                        Thread.sleep(20L);
                    }
                    assertEquals(Observation.UNKNOWN, j.load(TestFixtures.EXEC_E9).observation());
                }
            }

            // 3. Crash after outbox commit before ack -> receipt & outbox remain durably committed atomically!
            Path postCommitDir = dir.resolve("after-outbox-before-ack");
            runCrashChild(postCommitDir, "after-outbox-before-ack");
            TestClock clockOut = new TestClock(T0.plusSeconds(35));
            DurableFileJournal jOut = new DurableFileJournal(
                    postCommitDir, TestFixtures.TARGET, clockOut, 8, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
            assertEquals(Phase.RECORDED, jOut.load(TestFixtures.EXEC_E9).phase());
            long[] postCounts = jOut.countsFor(TestFixtures.EXEC_E9);
            assertEquals(4L, postCounts[0]); // revision 4
            assertEquals(5L, postCounts[1]); // 5 events
            assertEquals(1L, postCounts[2]); // 1 unacknowledged outbox row

            // 4. Two recovery owners racing: old epoch cannot mutate state after takeover!
            Path raceDir = dir.resolve("epoch-race");
            runCrashChild(raceDir, "after-intent");
            TestClock clockRace = new TestClock(T0.plusSeconds(35));
            DurableFileJournal jRace = new DurableFileJournal(
                    raceDir, TestFixtures.TARGET, clockRace, 8, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
            RuntimeRow before = jRace.row(TestFixtures.EXEC_E9);
            RuntimeRow ownerA = jRace.claim(TestFixtures.EXEC_E9, before.snapshot().revision(), "owner-A", clockRace.instant().plusSeconds(30)).orElseThrow();
            // Owner B cannot claim while owner A's lease is live.
            assertTrue(jRace.claim(TestFixtures.EXEC_E9, ownerA.snapshot().revision(), "owner-B", clockRace.instant().plusSeconds(30)).isEmpty());
            // Advance past owner A's lease -> owner B takes over and advances epoch!
            clockRace.advance(Duration.ofSeconds(31));
            RuntimeRow ownerB = jRace.claim(TestFixtures.EXEC_E9, ownerA.snapshot().revision(), "owner-B", clockRace.instant().plusSeconds(30)).orElseThrow();
            assertTrue(ownerB.epoch() > ownerA.epoch());
            // Stale owner A commit with old epoch returns false!
            RuntimeRow staleCommit = new RuntimeRow(
                    new ExecutionSnapshot(TestFixtures.EXEC_E9, ownerA.snapshot().revision() + 1L, Phase.STARTING, Observation.UNKNOWN, Optional.empty(), new Cursor(""), Optional.empty()),
                    ownerA.spec(), ownerA.grant(), ownerA.owner(), ownerA.epoch(), ownerA.leaseUntil(),
                    ownerA.queuedAt(), ownerA.startedAt(), ownerA.jobDeadline(), ownerA.stop(), ownerA.stopCause(), ownerA.creationFingerprint());
            assertFalse(jRace.commit(ownerA.snapshot().revision(), staleCommit, List.of()));
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Verifies XA-M 257-job finite keyset pagination with limit=1 and limit=256, deletions, and invalid tokens. */
    @Test
    void twoHundredFiftySevenJobPaginationAndContinuationIntegrityMatchXaM(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir.resolve("j257"), TestFixtures.TARGET, clock, 300, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        DurableFileJournal otherPartition = new DurableFileJournal(
                dir.resolve("other"), TestFixtures.TARGET, clock, 300, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);

        // Seed 257 pending jobs in increasing admission ordinal order.
        for (int i = 1; i <= 257; i++) {
            ExecutionId id = new ExecutionId("job-" + i);
            ExecutionSpec spec = TestFixtures.simpleSpec(
                    id, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(60), Duration.ofMinutes(5));
            ApprovedPlan ap = new ApprovedPlan(
                    "pl-" + i, ExecutionDigests.spec(spec), TestFixtures.WORKSPACE,
                    TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST, "g-" + i, T0.plusSeconds(300));
            RuntimeRow row = new RuntimeRow(
                    new ExecutionSnapshot(id, 1L, Phase.QUEUED, Observation.OBSERVED, Optional.empty(), new Cursor(""), Optional.empty()),
                    spec, ap, "o1", 1L, T0.plusSeconds(30), T0, Optional.empty(), T0.plusSeconds(300),
                    Optional.empty(), Optional.empty(), Optional.empty());
            journal.seedJob(row, "alice");
        }

        // 1. Pass with limit=1 visits 1..257 in exact order; job-258 inserted after page 1 is excluded from this pass!
        List<String> visited1 = new ArrayList<>();
        Optional<String> cont = Optional.empty();
        int pages1 = 0;
        String savedTokenAfter2 = null;
        do {
            JournalPage<ExecutionSnapshot> page = journal.pending(cont, 1);
            pages1++;
            for (ExecutionSnapshot s : page.values()) {
                visited1.add(s.id().value());
            }
            if (pages1 == 1) {
                // Insert job-258 AFTER first page captured ceiling C=257.
                ExecutionId id258 = new ExecutionId("job-258");
                ExecutionSpec s258 = TestFixtures.simpleSpec(
                        id258, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                        InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(60), Duration.ofMinutes(5));
                ApprovedPlan ap258 = new ApprovedPlan(
                        "pl-258", ExecutionDigests.spec(s258), TestFixtures.WORKSPACE,
                        TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST, "g-258", T0.plusSeconds(300));
                journal.seedJob(new RuntimeRow(
                        new ExecutionSnapshot(id258, 1L, Phase.QUEUED, Observation.OBSERVED, Optional.empty(), new Cursor(""), Optional.empty()),
                        s258, ap258, "o1", 1L, T0.plusSeconds(30), T0, Optional.empty(), T0.plusSeconds(300),
                        Optional.empty(), Optional.empty(), Optional.empty()), "alice");
            }
            if (pages1 == 2) {
                savedTokenAfter2 = page.next().orElseThrow();
            }
            // Advance store time by 60 s between pages so job 1 is always eligible again.
            clock.advance(Duration.ofSeconds(60));
            cont = page.next();
        } while (cont.isPresent());

        assertEquals(257, visited1.size());
        assertEquals("job-1", visited1.get(0));
        assertEquals("job-257", visited1.get(256));
        assertFalse(visited1.contains("job-258"));

        // 2. Delete a previously seen key (job-2) and reopen with its continuation -> next key is still job-3!
        journal.deleteJob(new ExecutionId("job-2"));
        JournalPage<ExecutionSnapshot> resumed = journal.pending(Optional.of(savedTokenAfter2), 1);
        assertEquals("job-3", resumed.values().get(0).id().value());

        // 3. Pass with limit=256 visits all remaining rows (256 rows including job-258 now in new pass: 256 + 1)!
        Set<String> visited256 = new HashSet<>();
        Optional<String> cont256 = Optional.empty();
        int pages256 = 0;
        do {
            JournalPage<ExecutionSnapshot> page = journal.pending(cont256, 256);
            pages256++;
            page.values().forEach(s -> visited256.add(s.id().value()));
            cont256 = page.next();
        } while (cont256.isPresent());
        assertEquals(2, pages256);
        assertEquals(257, visited256.size());
        assertTrue(visited256.contains("job-258"));

        // 4. Limits 0 and 257 rejected; wrong lane (outbox), other partition, and tampered MAC fail CURSOR_EXPIRED!
        assertThrows(IllegalArgumentException.class, () -> journal.pending(Optional.empty(), 0));
        assertThrows(IllegalArgumentException.class, () -> journal.pending(Optional.empty(), 257));
        final String validToken = savedTokenAfter2;
        assertEquals("CURSOR_EXPIRED",
                assertThrows(ExecutionException.class, () -> journal.outbox(Optional.of(validToken), 1)).problem().code());
        assertEquals("CURSOR_EXPIRED",
                assertThrows(ExecutionException.class, () -> otherPartition.pending(Optional.of(validToken), 1)).problem().code());

        byte[] tampered = Base64.getUrlDecoder().decode(validToken);
        tampered[tampered.length - 1] ^= 0x01;
        String tamperedToken = Base64.getUrlEncoder().withoutPadding().encodeToString(tampered);
        assertEquals("CURSOR_EXPIRED",
                assertThrows(ExecutionException.class, () -> journal.pending(Optional.of(tamperedToken), 1)).problem().code());
    }

    /** Launches {@link CrashCutHelper} in an isolated child JVM and verifies it halted with exit 99. */
    private static void runCrashChild(Path storeDir, String cut) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");
        Process proc = new ProcessBuilder(
                javaBin, "-cp", cp, CrashCutHelper.class.getName(),
                storeDir.toAbsolutePath().toString(), cut, Long.toString(T0.toEpochMilli()))
                .redirectErrorStream(true)
                .start();
        String output = new String(proc.getInputStream().readAllBytes());
        int exit = proc.waitFor();
        assertEquals(99, exit, "CrashCutHelper exited unexpectedly (" + exit + "): " + output);
    }
}
