package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.TestFixtures;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.BASE_TIME;
import static io.github.izuloom.korda.harness.TestFixtures.assertHarnessProblem;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static io.github.izuloom.korda.harness.TestFixtures.defaultRollup;
import static io.github.izuloom.korda.harness.TestFixtures.simpleTotalVector;
import static io.github.izuloom.korda.harness.TestFixtures.vectorA;
import static io.github.izuloom.korda.harness.TestFixtures.vectorB;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Contract tests for {@link UsageLedger#recover()}, crash-cut reopen boundaries (before commit,
 * after commit before ACK, after ACK), unfinished DELTA buffer restoration, replay idempotency,
 * {@code STORE_GAP} detection, and idempotent close covering US-D07, US-T08, and US-T11.
 */
class UsageRecoveryTest {
    private TestFixtures.MutableClock clock;
    private ExecutorService worker;

    /** Creates the usage-recovery contract test suite. */
    UsageRecoveryTest() {}

    /** Initializes shared clock and worker pool before each test. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(4, "usage-recovery-test");
    }

    /** Shuts down test worker pool after each test. */
    @AfterEach
    void tearDown() {
        TestFixtures.shutdown(worker);
    }

    /**
     * US-D07, US-T08 & US-T11: simulates crash cuts before commit, after commit before ACK, and
     * after ACK by cloning committed store state into a fresh {@link UsageLedger}, verifying
     * recovered totals, stable event IDs, duplicate replay without extra writes, and
     * {@code STORE_GAP} on a missing committed sequence.
     */
    @Test
    void recoversExactPrefixAcrossCrashCutsAndFailsClosedOnStoreGap() {
        TestFixtures.InMemoryUsageStore liveStore = new TestFixtures.InMemoryUsageStore(1, true);
        TestFixtures.FakeUsageAccess access = new TestFixtures.FakeUsageAccess(clock);
        CallContext caller = defaultCaller("rec_1", clock);

        SessionId sid = new SessionId("s_rec");
        RunId rid = new RunId("r_rec");
        ModelCallId mcA = new ModelCallId("mc_a");
        ModelCallId mcB = new ModelCallId("mc_b");
        UsageScope scopeA = new UsageScope(sid, Optional.of(rid), Optional.of(mcA), "ns");
        UsageScope scopeB = new UsageScope(sid, Optional.of(rid), Optional.of(mcB), "ns");

        AttemptUsage attA = TestFixtures.attemptUsage(scopeA, new AttemptId("a"), Operation.GENERATE, Purpose.ANSWER, AttemptStatus.SUCCEEDED, vectorA(BASE_TIME), BASE_TIME, Optional.empty());
        AttemptUsage attB = TestFixtures.attemptUsage(scopeB, new AttemptId("b"), Operation.GENERATE, Purpose.ANSWER, AttemptStatus.SUCCEEDED, vectorB(BASE_TIME), BASE_TIME.plusSeconds(1), Optional.empty());
        UsageObservation obsA = TestFixtures.observation("obs_rec_a", scopeA, List.of(), "cloud", attA, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true);
        UsageObservation obsB = TestFixtures.observation("obs_rec_b", scopeB, List.of(), "cloud", attB, "wire", 1L, StreamMode.SINGLE, BASE_TIME.plusSeconds(1), true, true);

        // Cut 1: Snapshot BEFORE any commit -> reopened ledger sees 0 attempts
        TestFixtures.InMemoryUsageStore cutBeforeCommit = liveStore.copyState();
        try (UsageLedger reopened0 = UsageLedgers.open("unit", cutBeforeCommit, access, clock, worker)) {
            await(reopened0.recover());
            UsageSummary emptySum = await(reopened0.service().run(rid, defaultRollup(), caller));
            assertEquals(0L, emptySum.observedAttempts());
        }

        // Commit A and capture snapshot immediately AFTER commit and BEFORE ACK
        AtomicReference<TestFixtures.InMemoryUsageStore> cutAfterCommitBeforeAck = new AtomicReference<>();
        try (UsageLedger primary = UsageLedgers.open("unit", liveStore, access, clock, worker)) {
            await(primary.recover());
            liveStore.setAfterCommitHook(() -> cutAfterCommitBeforeAck.compareAndSet(null, liveStore.copyState()));
            await(primary.sink().record(obsA));
            liveStore.setAfterCommitHook(null);

            // Advance ACK to 1, then commit B at seq 2
            assertEquals(1L, await(liveStore.acknowledge("unit", 0L, 1L)));
            await(primary.sink().record(obsB));
            await(primary.flush());
        }

        // Cut 2: Reopen from after-commit-before-ACK snapshot -> A=1300 recovered, ACK still 0, replay is DUPLICATE
        TestFixtures.InMemoryUsageStore storeCut2 = cutAfterCommitBeforeAck.get();
        assertEquals(1L, await(storeCut2.head("unit")).committed());
        assertEquals(0L, await(storeCut2.head("unit")).acknowledged());
        String originalEventId = await(storeCut2.read("unit", 0L, 1L, 10)).getFirst().event().orElseThrow().eventId();

        try (UsageLedger reopenedAfterCommit = UsageLedgers.open("unit", storeCut2, access, clock, worker)) {
            await(reopenedAfterCommit.recover());
            UsageSummary sum = await(reopenedAfterCommit.service().run(rid, defaultRollup(), caller));
            assertEquals(1300L, sum.knownTotals().fields().get("providerTotal").value().orElseThrow());

            // Replaying obsA after restart produces DUPLICATE with zero extra writes
            IngestResult replay = await(reopenedAfterCommit.sink().record(obsA));
            assertEquals(IngestStatus.DUPLICATE, replay.status());
            assertEquals(1L, await(storeCut2.head("unit")).committed());
            assertEquals(originalEventId,
                    await(storeCut2.read("unit", 0L, 1L, 10)).getFirst().event().orElseThrow().eventId());
        }

        // Cut 3: Reopen from liveStore (after ACK 1 and commit 2) -> A+B=3050 recovered cleanly
        try (UsageLedger reopenedAfterAck = UsageLedgers.open("unit", liveStore.copyState(), access, clock, worker)) {
            await(reopenedAfterAck.recover());
            UsageSummary sum = await(reopenedAfterAck.service().run(rid, defaultRollup(), caller));
            assertEquals(3050L, sum.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(2L, sum.confirmedAttempts());
        }

        // Cut 4: Missing committed sequence in disposable copy -> recover() fails with STORE_GAP
        TestFixtures.InMemoryUsageStore gapStore = liveStore.copyState();
        gapStore.deleteSequenceForGapTest("unit", 1L);
        try (UsageLedger broken = UsageLedgers.open("unit", gapStore, access, clock, worker)) {
            assertHarnessProblem(broken.recover(), "STORE_GAP");
        }
    }

    /**
     * US-R01 & US-D07: verifies reopening across an incomplete out-of-order DELTA prefix restores
     * the buffered chunks so the final missing chunk completes revision 1 with total 5; also
     * verifies idempotent close and borrowed executor survival.
     *
     * @throws Exception if executor sentinel check fails
     */
    @Test
    void restoresUnfinishedDeltaBuffersAcrossReopenAndPreservesBorrowedExecutorOnClose() throws Exception {
        TestFixtures.InMemoryUsageStore store = new TestFixtures.InMemoryUsageStore(1, true);
        TestFixtures.FakeUsageAccess access = new TestFixtures.FakeUsageAccess(clock);
        CallContext caller = defaultCaller("rec_delta", clock);

        SessionId sid = new SessionId("s_rdelta");
        RunId rid = new RunId("r_rdelta");
        ModelCallId mcid = new ModelCallId("mc_rdelta");
        UsageScope scope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns");
        AttemptId aid = new AttemptId("a_rdelta");

        // Record chunk 3 (terminal=3, amount=3) and chunk 1 (amount=2), leaving chunk 2 missing
        AttemptUsage c3 = TestFixtures.attemptUsage(scope, aid, Operation.GENERATE, Purpose.ANSWER, AttemptStatus.SUCCEEDED, simpleTotalVector(3, BASE_TIME), BASE_TIME, Optional.empty());
        AttemptUsage c1 = TestFixtures.attemptUsage(scope, aid, Operation.GENERATE, Purpose.ANSWER, AttemptStatus.STREAMING, simpleTotalVector(2, BASE_TIME), BASE_TIME, Optional.empty());
        AttemptUsage c2 = TestFixtures.attemptUsage(scope, aid, Operation.GENERATE, Purpose.ANSWER, AttemptStatus.STREAMING, simpleTotalVector(0, BASE_TIME), BASE_TIME, Optional.empty());

        UsageLedger first = UsageLedgers.open("unit", store, access, clock, worker);
        await(first.recover());
        await(first.sink().record(TestFixtures.observation("rd_3", scope, List.of(), "cloud", c3, "delta-src", 3L, StreamMode.DELTA, BASE_TIME.plusMillis(3), true, true)));
        await(first.sink().record(TestFixtures.observation("rd_1", scope, List.of(), "cloud", c1, "delta-src", 1L, StreamMode.DELTA, BASE_TIME.plusMillis(1), false, false)));

        // Close idempotently; subsequent sink writes must fail
        first.close();
        first.close();
        assertThrows(RuntimeException.class, () -> await(first.sink().record(
                TestFixtures.observation("rd_after_close", scope, List.of(), "cloud", c2, "delta-src", 2L, StreamMode.DELTA, BASE_TIME.plusMillis(2), false, false))));

        // Reopen against the same store state, then deliver missing chunk 2 -> confirms total 5
        try (UsageLedger second = UsageLedgers.open("unit", store.copyState(), access, clock, worker)) {
            await(second.recover());
            UsageSummary beforeGapClose = await(second.service().run(rid, defaultRollup(), caller));
            assertEquals(0L, beforeGapClose.confirmedAttempts());

            IngestResult completed = await(second.sink().record(
                    TestFixtures.observation("rd_2", scope, List.of(), "cloud", c2, "delta-src", 2L, StreamMode.DELTA, BASE_TIME.plusMillis(2), false, false)));
            assertEquals(1L, completed.revision());

            UsageSummary afterGapClose = await(second.service().run(rid, defaultRollup(), caller));
            assertEquals(1L, afterGapClose.confirmedAttempts());
            assertEquals(5L, afterGapClose.knownTotals().fields().get("providerTotal").value().orElseThrow());
        }

        // Borrowed executor survives ledger close
        Future<String> sentinel = worker.submit(() -> "worker-ok");
        assertEquals("worker-ok", sentinel.get(5, TimeUnit.SECONDS));
    }
}
