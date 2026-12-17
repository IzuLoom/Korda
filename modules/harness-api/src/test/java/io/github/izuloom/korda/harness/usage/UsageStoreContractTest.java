package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.TestFixtures;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.BASE_TIME;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_B;
import static io.github.izuloom.korda.harness.TestFixtures.assertHarnessProblem;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static io.github.izuloom.korda.harness.TestFixtures.sha256Hex;
import static io.github.izuloom.korda.harness.TestFixtures.simpleTotalVector;
import static io.github.izuloom.korda.harness.TestFixtures.vectorA;
import static io.github.izuloom.korda.harness.TestFixtures.vectorB;
import static io.github.izuloom.korda.harness.TestFixtures.vectorBRev2;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link UsageStore} and {@link UsageLedger} correction/watermark invariants
 * covering US-D04, US-T02, and US-T11: 32-writer CAS race at {@code expectedSeq=0}, duplicate-
 * before-CAS, correction B rev2 (+10 delta, watermarks 3050 vs 3060), stale revision rejection,
 * ACK forward/backward bounds, {@code STORE_GAP}, and flush failure preservation.
 */
class UsageStoreContractTest {
    private TestFixtures.MutableClock clock;
    private ExecutorService worker;

    /** Creates the usage-store contract test suite. */
    UsageStoreContractTest() {}

    /** Initializes shared clock and worker pool before each test. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(8, "usage-store-test");
    }

    /** Shuts down the test worker pool after each test. */
    @AfterEach
    void tearDown() {
        TestFixtures.shutdown(worker);
    }

    /**
     * US-D04 & US-T11: races 32 independent writers contending for {@code expectedSeq=0} on
     * {@link UsageStore#append}, verifies 1 commit + 31 {@code STORE_CONFLICT}, duplicate-before-
     * CAS even with stale {@code expectedSeq}, changed digest conflict, ACK forward/backward
     * enforcement, {@code STORE_GAP} on missing sequence, and flush failure preserving committed
     * entries.
     *
     * @throws Exception if race barrier fails
     */
    @Test
    void verifies32WriterCasRaceDuplicateBeforeCasAckBoundsStoreGapAndFlushFailure() throws Exception {
        TestFixtures.InMemoryUsageStore store = new TestFixtures.InMemoryUsageStore(1, true);
        String partition = "unit-cas";
        StoreHead initial = await(store.head(partition));
        assertEquals(1, initial.schemaVersion());
        assertTrue(initial.durable());
        assertEquals(0L, initial.committed());
        assertEquals(0L, initial.acknowledged());

        SessionId sid = new SessionId("s_cas");
        RunId rid = new RunId("r_cas");
        int writers = 32;
        ExecutorService pool = TestFixtures.newWorker(writers, "usage-cas-writer");
        StoreEntry winningEntry;
        try {
            CyclicBarrier barrier = new CyclicBarrier(writers);
            AtomicInteger wins = new AtomicInteger();
            AtomicInteger conflicts = new AtomicInteger();
            List<Future<StoreEntry>> futs = new ArrayList<>();

            for (int i = 0; i < writers; i++) {
                final int idx = i;
                futs.add(pool.submit(() -> {
                    ModelCallId mcid = new ModelCallId("mc_" + idx);
                    UsageScope scope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns");
                    AttemptUsage att = TestFixtures.attemptUsage(
                            scope, new AttemptId("att_" + idx), Operation.GENERATE, Purpose.ANSWER,
                            AttemptStatus.SUCCEEDED, simpleTotalVector(10, BASE_TIME), BASE_TIME, Optional.empty());
                    UsageObservation obs = TestFixtures.observation(
                            "obs_" + idx, scope, List.of(), "cloud", att, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true);
                    StoreEntry entry = new StoreEntry(
                            1L, "o/obs_" + idx, sha256Hex("obs_" + idx),
                            new UsageFactId(sha256Hex("fact_" + idx)), 1L,
                            Optional.of(obs), Optional.empty(), Optional.empty());
                    barrier.await();
                    try {
                        StoreCommit commit = await(store.append(partition, 0L, entry));
                        assertFalse(commit.duplicate());
                        assertEquals(1L, commit.seq());
                        wins.incrementAndGet();
                        return entry;
                    } catch (HarnessException he) {
                        assertEquals("STORE_CONFLICT", he.problem().code());
                        conflicts.incrementAndGet();
                        return null;
                    }
                }));
            }

            StoreEntry found = null;
            for (Future<StoreEntry> f : futs) {
                StoreEntry e = f.get();
                if (e != null) {
                    found = e;
                }
            }
            assertEquals(1, wins.get());
            assertEquals(writers - 1, conflicts.get());
            winningEntry = found;
        } finally {
            TestFixtures.shutdown(pool);
        }

        // Duplicate-before-CAS: redelivering winningEntry with stale expectedSeq=0 returns duplicate=true, seq=1
        StoreCommit dup = await(store.append(partition, 0L, winningEntry));
        assertTrue(dup.duplicate());
        assertEquals(1L, dup.seq());

        // Changed digest for same sourceId fails OBSERVATION_CONFLICT
        StoreEntry tampered = new StoreEntry(
                2L, winningEntry.sourceId(), SAMPLE_SHA256_B, winningEntry.factId(), 1L,
                winningEntry.observation(), Optional.empty(), Optional.empty());
        assertHarnessProblem(store.append(partition, 1L, tampered), "OBSERVATION_CONFLICT");

        // Advance ACK 0 -> 1 succeeds; backward ACK 1 -> 0 and beyond committed (1 -> 2) fail
        assertEquals(1L, await(store.acknowledge(partition, 0L, 1L)));
        assertHarnessProblem(store.acknowledge(partition, 1L, 0L), "STORE_CONFLICT");
        assertHarnessProblem(store.acknowledge(partition, 1L, 2L), "STORE_CONFLICT");

        // Flush failure returns STORE_UNAVAILABLE while preserving committed entries
        store.setFailFlush(true);
        assertHarnessProblem(store.flush(partition, 1L), "STORE_UNAVAILABLE");
        store.setFailFlush(false);
        await(store.flush(partition, 1L));
        assertEquals(1, await(store.read(partition, 0L, 1L, 10)).size());

        // Inject missing sequence -> STORE_GAP
        store.deleteSequenceForGapTest(partition, 1L);
        assertHarnessProblem(store.read(partition, 0L, 1L, 10), "STORE_GAP");
    }

    /**
     * US-D04 & US-T02: records A (1300) and B (1750), corrects B to rev 2 (1760), verifies +10
     * delta, watermark 2 = 3050 vs watermark 3 = 3060, repeated correction ID deduplication, and
     * stale {@code expectedRevision} failing with {@code REVISION_CONFLICT}.
     */
    @Test
    void appliesCorrectionBRev2PreservingHistoricalWatermarksAndRejectingStaleRevision() {
        String frozen = TestFixtures.readResource("/usage/ledger-vectors.json");
        assertTrue(frozen.contains("\"afterAB\": 3050"));
        assertTrue(frozen.contains("\"afterBRev2\": 3060"));
        assertTrue(frozen.contains("\"bRev2Delta\": 10"));

        TestFixtures.InMemoryUsageStore store = new TestFixtures.InMemoryUsageStore(1, false);
        try (UsageLedger ledger = UsageLedgers.open(
                "unit", store, new TestFixtures.FakeUsageAccess(clock), clock, worker)) {
            await(ledger.recover());
            CallContext caller = defaultCaller("corr_1", clock);
            SessionId sid = new SessionId("s_corr");
            RunId rid = new RunId("r_corr");
            ModelCallId mcA = new ModelCallId("mc_a");
            ModelCallId mcB = new ModelCallId("mc_b");
            UsageScope scopeA = new UsageScope(sid, Optional.of(rid), Optional.of(mcA), "ns");
            UsageScope scopeB = new UsageScope(sid, Optional.of(rid), Optional.of(mcB), "ns");

            AttemptUsage attA = TestFixtures.attemptUsage(
                    scopeA, new AttemptId("a"), Operation.GENERATE, Purpose.ANSWER,
                    AttemptStatus.SUCCEEDED, vectorA(BASE_TIME), BASE_TIME, Optional.empty());
            AttemptUsage attB = TestFixtures.attemptUsage(
                    scopeB, new AttemptId("b"), Operation.GENERATE, Purpose.ANSWER,
                    AttemptStatus.SUCCEEDED, vectorB(BASE_TIME), BASE_TIME.plusSeconds(1), Optional.empty());

            await(ledger.sink().record(TestFixtures.observation("obs_a", scopeA, List.of(), "cloud", attA, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true)));
            IngestResult resB = await(ledger.sink().record(TestFixtures.observation("obs_b", scopeB, List.of(), "cloud", attB, "wire", 1L, StreamMode.SINGLE, BASE_TIME.plusSeconds(1), true, true)));
            long wmAfterAB = await(store.head("unit")).committed();
            assertEquals(2L, wmAfterAB);

            // Correct B from rev 1 (1750) to rev 2 (1760)
            UsageCorrection corr = new UsageCorrection(
                    resB.factId(), "corr_b_rev2", 1L, vectorBRev2(BASE_TIME.plusSeconds(2)),
                    SAMPLE_SHA256_A, BASE_TIME.plusSeconds(2), "candidate recount");
            CorrectionReceipt receipt1 = await(ledger.sink().correct(corr));
            assertEquals(2L, receipt1.revision());
            assertEquals(3L, receipt1.sequence());

            // Repeating identical correctionId deduplicates without creating revision 3
            CorrectionReceipt receiptDup = await(ledger.sink().correct(corr));
            assertEquals(2L, receiptDup.revision());
            assertEquals(receipt1.sequence(), receiptDup.sequence());

            // Distinct correction with stale expectedRevision=1 fails REVISION_CONFLICT
            UsageCorrection staleCorr = new UsageCorrection(
                    resB.factId(), "corr_b_stale", 1L, vectorBRev2(BASE_TIME.plusSeconds(3)),
                    SAMPLE_SHA256_B, BASE_TIME.plusSeconds(3), "stale attempt");
            assertHarnessProblem(ledger.sink().correct(staleCorr), "REVISION_CONFLICT");

            // Watermark reads: wm 1 -> 1300, wm 2 -> 3050, wm 3 -> 3060
            UsageSummary at1 = await(ledger.service().run(rid, new RollupOptions(true, OptionalLong.of(1L), Optional.empty(), Optional.empty()), caller));
            UsageSummary at2 = await(ledger.service().run(rid, new RollupOptions(true, OptionalLong.of(2L), Optional.empty(), Optional.empty()), caller));
            UsageSummary at3 = await(ledger.service().run(rid, new RollupOptions(true, OptionalLong.of(3L), Optional.empty(), Optional.empty()), caller));
            assertEquals(1300L, at1.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(3050L, at2.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(3060L, at3.knownTotals().fields().get("providerTotal").value().orElseThrow());

            // Verify the committed correction event carries +10 delta on providerTotal and candidateOutput
            StoreEntry corrEntry = await(store.read("unit", 2L, 3L, 10)).getFirst();
            UsageEvent corrEvent = corrEntry.event().orElseThrow();
            assertEquals(UsageKind.CORRECTED, corrEvent.kind());
            assertEquals(10L, corrEvent.delta().get("providerTotal"));
            assertEquals(10L, corrEvent.delta().get("candidateOutput"));
            assertEquals("", corrEvent.cursor().value(), "Persisted UsageEvent must store an empty cursor");
        }
    }
}
