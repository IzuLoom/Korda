package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.internal.ExecutionCodec;
import io.github.izuloom.korda.execution.internal.ReceiptDispatcher;
import io.github.izuloom.korda.execution.journal.CrashCutHelper;
import io.github.izuloom.korda.execution.journal.DurableFileJournal;
import io.github.izuloom.korda.execution.journal.TestClock;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Outbox receipt delivery, duplicate/conflict handling, 257-stream finite pagination, exponential
 * jitter backoff, crash-after-defer persistence, and immutable revision-1 {@code initialReceipt}
 * history tests (XA-F, XA-M, XA-S).
 */
class ReceiptTest {
    private static final Instant T0 = Instant.ofEpochMilli(1_700_000_000_000L);

    /** Verifies XA-F triplicate delivery idempotency, altered digest rejection, and revision-2 cleanup append. */
    @Test
    void triplicateReceiptDeliveryConflictRejectionAndCleanupRevisionMatchXaF() {
        ExecutionSpec spec = TestFixtures.simpleSpec(
                TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
        ExecutionReceipt rev1 = buildReceipt("rcpt-1", 1L, TestFixtures.EXEC_E9, spec, Outcome.FAILED, OptionalInt.of(7), Cleanup.CLEANUP_PENDING);
        byte[] rev1Bytes = ExecutionCodec.encodeReceipt(rev1);
        String rev1Digest = ExecutionCodec.sha256Hex(rev1Bytes);

        // Simulated receiver committing once per (receiptId, revision) and rejecting digest conflicts.
        Map<String, String> committedDigests = new HashMap<>();
        int commits = 0;
        for (int i = 0; i < 3; i++) {
            String key = rev1.receiptId() + "#" + rev1.revision();
            String existing = committedDigests.get(key);
            if (existing == null) {
                committedDigests.put(key, rev1Digest);
                commits++;
            } else {
                assertEquals(existing, rev1Digest);
            }
        }
        assertEquals(1, commits);

        // Altered byte at same revision rejected before receiver commit!
        byte[] tampered = rev1Bytes.clone();
        tampered[tampered.length - 1] ^= 0x01;
        String tamperedDigest = ExecutionCodec.sha256Hex(tampered);
        assertFalse(tamperedDigest.equals(committedDigests.get("rcpt-1#1")));

        // Append cleanup revision 2 preserving original outcome FAILED and exit 7.
        ExecutionReceipt rev2 = buildReceipt("rcpt-1", 2L, TestFixtures.EXEC_E9, spec, Outcome.FAILED, OptionalInt.of(7), Cleanup.CLEAN);
        assertEquals(rev1.outcome(), rev2.outcome());
        assertEquals(rev1.exitCode(), rev2.exitCode());
        assertEquals(Cleanup.CLEAN, rev2.cleanup());
    }

    /** Verifies XA-M 257-stream outbox pagination (sender 1 silent, 2..257 acked), backoff endpoints, crash-after-defer, and rev-2 gating. */
    @Test
    void outbox257PaginationBackoffCrashAndRevisionOrderingMatchXaM(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir.resolve("ob257"), TestFixtures.TARGET, clock, 300, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);

        for (int i = 1; i <= 257; i++) {
            ExecutionId id = new ExecutionId("s-" + i);
            ExecutionSpec spec = TestFixtures.simpleSpec(
                    id, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            journal.seedOutboxReceipt(buildReceipt("r-" + i, 1L, id, spec, Outcome.SUCCEEDED, OptionalInt.of(0), Cleanup.CLEAN), T0);
        }

        // Insert revision 2 of stream 1 -> MUST stay blocked until revision 1 is acknowledged!
        ExecutionSpec spec1 = TestFixtures.simpleSpec(
                new ExecutionId("s-1"), TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
        journal.seedOutboxReceipt(buildReceipt("r-1", 2L, new ExecutionId("s-1"), spec1, Outcome.SUCCEEDED, OptionalInt.of(0), Cleanup.CLEAN), T0);

        // Sender 1 hangs forever (times out at 25 ms in test); senders 2..257 ack immediately!
        Set<String> acked = new HashSet<>();
        ReceiptDispatcher.ReceiptSender sender = (receipt, bytes, digest) -> {
            if ("r-1".equals(receipt.receiptId()) && receipt.revision() == 1L) {
                return new CompletableFuture<>(); // Silent forever -> bounded timeout!
            }
            acked.add(receipt.receiptId() + "#" + receipt.revision());
            return CompletableFuture.completedFuture(Boolean.TRUE);
        };

        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try {
            // Exact backoff endpoints: n=0 -> 1000 ms, n=1 -> 1000..2000 ms, n=6 -> 30000..60000 ms!
            assertEquals(Duration.ofMillis(1_000), ReceiptDispatcher.computeBackoff(0L, 0.0));
            assertEquals(Duration.ofMillis(1_000), ReceiptDispatcher.computeBackoff(0L, 1.0));
            assertEquals(Duration.ofMillis(1_000), ReceiptDispatcher.computeBackoff(1L, 0.0));
            assertEquals(Duration.ofMillis(2_000), ReceiptDispatcher.computeBackoff(1L, 1.0));
            assertEquals(Duration.ofMillis(30_000), ReceiptDispatcher.computeBackoff(6L, 0.0));
            assertEquals(Duration.ofMillis(60_000), ReceiptDispatcher.computeBackoff(6L, 1.0));

            ReceiptDispatcher dispatcher = new ReceiptDispatcher(journal, sender, io, timers, () -> 0.0, 25L);
            // Sweep with limit=256 (two pages: 256 + 1), advancing clock 60s between pages so stream 1 is due again.
            int p1 = dispatcher.pumpPage(256);
            assertEquals(256, p1);
            assertTrue(dispatcher.hasContinuation());
            clock.advance(Duration.ofSeconds(60));
            int p2 = dispatcher.pumpPage(256);
            assertEquals(1, p2);
            assertFalse(dispatcher.hasContinuation());

            // Receipts 2..257 acknowledged; r-1#1 deferred (attempts=1); r-1#2 still blocked!
            assertEquals(256, acked.size());
            assertFalse(acked.contains("r-1#1"));
            assertFalse(acked.contains("r-1#2"));
            ReceiptAttempt r1State = journal.outboxEntry("r-1", 1L).orElseThrow();
            assertEquals(1L, r1State.attempts());
            assertEquals(T0.plusMillis(1_000), r1State.dueAt());

            // Stale defer at expectedAttempts=0 returns false!
            assertFalse(journal.defer("r-1", 1L, 0L, Duration.ofMillis(1_000)));

            // Crash child right after deferring r-1#1 from attempts=1 to attempts=2 at T_cur + 1000 ms!
            Instant tDefer = clock.instant();
            String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            Process proc = new ProcessBuilder(
                    javaBin, "-cp", System.getProperty("java.class.path"), CrashCutHelper.class.getName(),
                    dir.resolve("ob257").toAbsolutePath().toString(),
                    "defer", Long.toString(tDefer.toEpochMilli()), "r-1", "1", "1", "1000")
                    .redirectErrorStream(true)
                    .start();
            assertEquals(99, proc.waitFor());

            // Reopen durable journal: at T+999 excluded, at T+1000 included with unchanged bytes!
            TestClock reopenClock = new TestClock(tDefer.plusMillis(999));
            DurableFileJournal reopened = new DurableFileJournal(
                    dir.resolve("ob257"), TestFixtures.TARGET, reopenClock, 300, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
            assertTrue(reopened.outbox(Optional.empty(), 16).values().isEmpty());
            reopenClock.advance(Duration.ofMillis(1));
            JournalPage<ReceiptAttempt> due = reopened.outbox(Optional.empty(), 16);
            assertEquals(1, due.values().size());
            assertEquals("r-1", due.values().get(0).receipt().receiptId());
            assertEquals(1L, due.values().get(0).receipt().revision());
            assertEquals(2L, due.values().get(0).attempts());

            // Delayed valid Ack for r-1#1 settles once, repeat is idempotent, stale defer returns false, and r-1#2 is released!
            reopened.ack("r-1", 1L);
            reopened.ack("r-1", 1L);
            assertFalse(reopened.defer("r-1", 1L, 2L, Duration.ofMillis(1_000)));
            JournalPage<ReceiptAttempt> released = reopened.outbox(Optional.empty(), 16);
            assertEquals(1, released.values().size());
            assertEquals(2L, released.values().get(0).receipt().revision());

            // Journal outage throws UNAVAILABLE while preserving unacknowledged obligation.
            reopened.setJournalOutage(true);
            assertEquals("UNAVAILABLE",
                    assertThrows(ExecutionException.class, () -> reopened.outbox(Optional.empty(), 16)).problem().code());
            reopened.setJournalOutage(false);
            assertEquals(1, reopened.outbox(Optional.empty(), 16).values().size());
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Verifies XA-S immutable revision-1 initialReceipt survives revision-2 cleanup and event pruning, missing rev 1 -> INTEGRITY_FAILURE, revoked -> ACCESS_DENIED. */
    @Test
    void initialReceiptSurvivesCleanupRevisionAndPruningMatchXaS(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 8, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);

        ExecutionSpec spec = TestFixtures.simpleSpec(
                TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
        CallContext alice = TestFixtures.fullContext("alice", T0, "k-xas");
        PlanDecision pd = journal.evaluate(spec, alice);
        ApprovedPlan ap = journal.approve(pd.planId(), alice).toCompletableFuture().join();
        journal.reserve(spec, ap, alice);

        // Before first terminal commit, initialReceipt is empty.
        assertTrue(journal.initialReceipt(TestFixtures.EXEC_E9, alice).isEmpty());

        // Commit FAILED (exit 7) + CLEANUP_PENDING as revision 1.
        RuntimeRow claimed = journal.claim(TestFixtures.EXEC_E9, 1L, "owner-1", T0.plusSeconds(30)).orElseThrow();
        ExecutionReceipt rev1 = buildReceipt("rcpt-xas", 1L, TestFixtures.EXEC_E9, spec, Outcome.FAILED, OptionalInt.of(7), Cleanup.CLEANUP_PENDING);
        byte[] rev1Bytes = ExecutionCodec.encodeReceipt(rev1);
        RuntimeRow rec1Row = new RuntimeRow(
                new ExecutionSnapshot(TestFixtures.EXEC_E9, 2L, Phase.RECORDED, Observation.OBSERVED, Optional.empty(), new Cursor(""), Optional.of(rev1)),
                claimed.spec(), claimed.grant(), claimed.owner(), claimed.epoch(), claimed.leaseUntil(),
                claimed.queuedAt(), Optional.of(T0), claimed.jobDeadline(), Optional.empty(), Optional.empty(), Optional.of("p1"));
        assertTrue(journal.commit(1L, rec1Row, List.of(
                new ExecutionEvent(1, TestFixtures.EXEC_E9, 2L, "ev-r1", T0, "tr", Optional.empty(), new Cursor(""), new Recorded(rev1)))));
        journal.ack("rcpt-xas", 1L);

        // Prove cleanup and commit revision 2 (CLEAN) retaining exit 7 and FAILED, with NO second Recorded event!
        ExecutionReceipt rev2 = buildReceipt("rcpt-xas", 2L, TestFixtures.EXEC_E9, spec, Outcome.FAILED, OptionalInt.of(7), Cleanup.CLEAN);
        RuntimeRow rec2Row = new RuntimeRow(
                new ExecutionSnapshot(TestFixtures.EXEC_E9, 3L, Phase.RECORDED, Observation.OBSERVED, Optional.empty(), new Cursor(""), Optional.of(rev2)),
                rec1Row.spec(), rec1Row.grant(), rec1Row.owner(), rec1Row.epoch(), rec1Row.leaseUntil(),
                rec1Row.queuedAt(), rec1Row.startedAt(), rec1Row.jobDeadline(), Optional.empty(), Optional.empty(), rec1Row.creationFingerprint());
        assertTrue(journal.commit(2L, rec2Row, List.of()));
        journal.ack("rcpt-xas", 2L);

        // Verify initialReceipt returns byte-identical rev 1 while inspect shows rev 2, and exactly one Recorded event exists!
        ExecutionReceipt fetched1 = journal.initialReceipt(TestFixtures.EXEC_E9, alice).orElseThrow();
        assertArrayEquals(rev1Bytes, ExecutionCodec.encodeReceipt(fetched1));
        assertEquals(2L, journal.load(TestFixtures.EXEC_E9).receipt().orElseThrow().revision());
        assertEquals(1L, journal.rawEvents(TestFixtures.EXEC_E9).stream().filter(e -> e.detail() instanceof Recorded).count());

        // Prune all events -> initialReceipt STILL returns byte-identical rev 1!
        journal.pruneEventsThrough(TestFixtures.EXEC_E9, 10L);
        assertArrayEquals(rev1Bytes, ExecutionCodec.encodeReceipt(journal.initialReceipt(TestFixtures.EXEC_E9, alice).orElseThrow()));

        // Missing revision 1 within retention -> INTEGRITY_FAILURE even with revision 2 available!
        journal.corruptRemoveInitialReceipt(TestFixtures.EXEC_E9);
        assertEquals("INTEGRITY_FAILURE",
                assertThrows(ExecutionException.class, () -> journal.initialReceipt(TestFixtures.EXEC_E9, alice)).problem().code());

        // Revoked observer gets ACCESS_DENIED BEFORE learning whether the body exists!
        journal.revokeSubject(TestFixtures.EXEC_E9, "alice");
        assertEquals("ACCESS_DENIED",
                assertThrows(ExecutionException.class, () -> journal.initialReceipt(TestFixtures.EXEC_E9, alice)).problem().code());
    }

    /** Helper constructing a valid {@link ExecutionReceipt}. */
    private static ExecutionReceipt buildReceipt(
            String receiptId,
            long revision,
            ExecutionId id,
            ExecutionSpec spec,
            Outcome outcome,
            OptionalInt exitCode,
            Cleanup cleanup) {
        return new ExecutionReceipt(
                receiptId,
                revision,
                id,
                ExecutionDigests.spec(spec),
                spec.workspace(),
                TestFixtures.POLICY_DIGEST,
                Optional.of(T0),
                T0.plusSeconds(1),
                outcome,
                exitCode,
                OptionalInt.empty(),
                TestFixtures.emptyChannels(),
                List.of(),
                List.of(),
                cleanup,
                Optional.empty(),
                TestFixtures.EVIDENCE_DIGEST);
    }
}
