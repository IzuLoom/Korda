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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.BASE_TIME;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static io.github.izuloom.korda.harness.TestFixtures.defaultRollup;
import static io.github.izuloom.korda.harness.TestFixtures.estimatedTotalVector;
import static io.github.izuloom.korda.harness.TestFixtures.simpleTotalVector;
import static io.github.izuloom.korda.harness.TestFixtures.vectorA;
import static io.github.izuloom.korda.harness.TestFixtures.vectorB;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for observation reduction, cumulative snapshots, all 6 DELTA permutations, gap
 * withholding, duplicate corroboration, conflicting chunk quarantine, and logical-call result
 * selection covering US-D03, US-T01, US-T07, and US-R01.
 */
class ObservationReducerTest {
    private static final String FACT_A_ID =
            "f879c1a2b8e7833fa6cdd0e3c0b9d177ef2fcaaf546f2a32555c755ff00ff8c2";

    private TestFixtures.MutableClock clock;
    private ExecutorService worker;

    /** Creates the observation-reducer contract test suite. */
    ObservationReducerTest() {}

    /** Initializes shared clock and worker pool before each test. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(4, "obs-reducer-test");
    }

    /** Shuts down the test worker pool after each test. */
    @AfterEach
    void tearDown() {
        TestFixtures.shutdown(worker);
    }

    /**
     * Opens a fresh in-memory {@link UsageLedger} on partition {@code "unit"}.
     *
     * @return recovered ledger
     */
    private UsageLedger openUnitLedger() {
        UsageLedger ledger = UsageLedgers.open(
                "unit",
                new TestFixtures.InMemoryUsageStore(),
                new TestFixtures.FakeUsageAccess(clock),
                clock,
                worker);
        await(ledger.recover());
        return ledger;
    }

    /**
     * US-D03 & US-T01: verifies exact fact ID {@code f879c1a2...}, cumulative snapshot ordering
     * (900 -&gt; 1300 -&gt; late 900 -&gt; confirmed 1300 -&gt; ADK echo), adding B (1750), and
     * replaying all events twice yields 2 unique attempts, total 3050, and uncached input 2200.
     */
    @Test
    void reducesCumulativeSnapshotsEchoAndDoubleReplayTo3050AndUncached2200() {
        try (UsageLedger ledger = openUnitLedger()) {
            CallContext caller = defaultCaller("red_cum", clock);
            SessionId sid = new SessionId("s_cum");
            RunId rid = new RunId("r_cum");
            ModelCallId mcA = new ModelCallId("mc_a");
            ModelCallId mcB = new ModelCallId("mc_b");
            UsageScope scopeA = new UsageScope(sid, Optional.of(rid), Optional.of(mcA), "ns");
            UsageScope scopeB = new UsageScope(sid, Optional.of(rid), Optional.of(mcB), "ns");

            AttemptUsage a900 = TestFixtures.attemptUsage(
                    scopeA, new AttemptId("a"), Operation.GENERATE, Purpose.ANSWER,
                    AttemptStatus.STREAMING, estimatedTotalVector(900, BASE_TIME), BASE_TIME, Optional.empty());
            AttemptUsage a1300Prev = TestFixtures.attemptUsage(
                    scopeA, new AttemptId("a"), Operation.GENERATE, Purpose.ANSWER,
                    AttemptStatus.STREAMING, estimatedTotalVector(1300, BASE_TIME), BASE_TIME, Optional.empty());
            AttemptUsage a1300Final = TestFixtures.attemptUsage(
                    scopeA, new AttemptId("a"), Operation.GENERATE, Purpose.ANSWER,
                    AttemptStatus.SUCCEEDED, vectorA(BASE_TIME), BASE_TIME, Optional.empty());
            AttemptUsage bFinal = TestFixtures.attemptUsage(
                    scopeB, new AttemptId("b"), Operation.GENERATE, Purpose.ANSWER,
                    AttemptStatus.SUCCEEDED, vectorB(BASE_TIME), BASE_TIME.plusSeconds(1), Optional.empty());

            UsageObservation o1 = TestFixtures.observation("o_a1", scopeA, List.of(), "cloud", a900, "wire", 1L, StreamMode.CUMULATIVE, BASE_TIME, false, false);
            UsageObservation o2 = TestFixtures.observation("o_a2", scopeA, List.of(), "cloud", a1300Prev, "wire", 2L, StreamMode.CUMULATIVE, BASE_TIME.plusMillis(1), false, false);
            UsageObservation oLate = TestFixtures.observation("o_a_late", scopeA, List.of(), "cloud", a900, "wire", 1L, StreamMode.CUMULATIVE, BASE_TIME.plusMillis(2), false, false);
            UsageObservation oConfirm = TestFixtures.observation("o_a_fin", scopeA, List.of(), "cloud", a1300Final, "wire", 3L, StreamMode.CUMULATIVE, BASE_TIME.plusMillis(3), true, true);
            UsageObservation oEcho = TestFixtures.observation("o_a_echo", scopeA, List.of(), "cloud", a1300Final, "adk-echo", 1L, StreamMode.SINGLE, BASE_TIME.plusMillis(4), true, false);
            UsageObservation oB = TestFixtures.observation("o_b_fin", scopeB, List.of(), "cloud", bFinal, "wire", 1L, StreamMode.SINGLE, BASE_TIME.plusSeconds(1), true, true);

            IngestResult r1 = await(ledger.sink().record(o1));
            assertEquals(FACT_A_ID, r1.factId().value(), "Exact SHA-256 factId must match US-D03 vector");
            assertEquals(IngestStatus.PROVISIONAL, r1.status());

            await(ledger.sink().record(o2));
            await(ledger.sink().record(oLate)); // out-of-order older preview
            IngestResult rConf = await(ledger.sink().record(oConfirm));
            assertEquals(IngestStatus.RECORDED, rConf.status());
            assertEquals(1L, rConf.revision());

            await(ledger.sink().record(oEcho)); // corroborating ADK echo
            await(ledger.sink().record(oB));

            // Replay all events twice -> all deduplicate cleanly
            for (int round = 0; round < 2; round++) {
                for (UsageObservation obs : List.of(o1, o2, oLate, oConfirm, oEcho, oB)) {
                    IngestResult dup = await(ledger.sink().record(obs));
                    assertEquals(IngestStatus.DUPLICATE, dup.status());
                }
            }

            UsageSummary summary = await(ledger.service().run(rid, defaultRollup(), caller));
            assertEquals(2L, summary.observedAttempts());
            assertEquals(2L, summary.confirmedAttempts());
            assertEquals(0L, summary.unresolvedAttempts());
            assertEquals(3050L, summary.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(2200L, summary.knownTotals().fields().get("uncachedInput").value().orElseThrow());
            assertEquals(Coverage.COMPLETE, summary.coverage());
        }
    }

    /**
     * US-R01 & US-T07: executes all 6 permutations of DELTA chunks {@code (1,2)}, {@code (2,0)},
     * {@code (3,3)} with terminal index 3 verifying every permutation yields definitive revision 1
     * with {@code providerTotal=5}; then verifies withholding chunk 2 blocks confirmation,
     * reinserting explicit zero confirms, duplicating chunk 2 is eventless, and conflicting chunk 2
     * is quarantined.
     */
    @Test
    void verifiesAll6DeltaPermutationsWithheldGapDuplicateAndConflictQuarantine() {
        List<int[]> permutations = List.of(
                new int[]{1, 2, 3}, new int[]{1, 3, 2},
                new int[]{2, 1, 3}, new int[]{2, 3, 1},
                new int[]{3, 1, 2}, new int[]{3, 2, 1});
        long[] amounts = {0L, 2L, 0L, 3L}; // index 1->2, 2->0, 3->3

        for (int p = 0; p < permutations.size(); p++) {
            int[] order = permutations.get(p);
            try (UsageLedger ledger = openUnitLedger()) {
                CallContext caller = defaultCaller("perm_" + p, clock);
                SessionId sid = new SessionId("s_perm_" + p);
                RunId rid = new RunId("r_perm_" + p);
                ModelCallId mcid = new ModelCallId("mc_perm_" + p);
                UsageScope scope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns");

                IngestResult lastResult = null;
                for (int seq : order) {
                    boolean isFinal = (seq == 3);
                    AttemptUsage chunk = TestFixtures.attemptUsage(
                            scope, new AttemptId("att_p_" + p), Operation.GENERATE, Purpose.ANSWER,
                            isFinal ? AttemptStatus.SUCCEEDED : AttemptStatus.STREAMING,
                            simpleTotalVector(amounts[seq], BASE_TIME), BASE_TIME, Optional.empty());
                    UsageObservation obs = TestFixtures.observation(
                            "obs_p" + p + "_" + seq, scope, List.of(), "cloud", chunk,
                            "delta-src", seq, StreamMode.DELTA, BASE_TIME.plusMillis(seq), isFinal, isFinal);
                    lastResult = await(ledger.sink().record(obs));
                }
                assertEquals(1L, lastResult.revision(), "Complete 1..3 DELTA sequence must promote to revision 1");
                UsageSummary sum = await(ledger.service().run(rid, defaultRollup(), caller));
                assertEquals(1L, sum.confirmedAttempts());
                assertEquals(5L, sum.knownTotals().fields().get("providerTotal").value().orElseThrow());
            }
        }

        // Withhold chunk 2 -> provisional; reinsert chunk 2=0 -> confirms 5; duplicate chunk 2 -> eventless; conflict chunk 2=1 -> QUARANTINED
        try (UsageLedger ledger = openUnitLedger()) {
            CallContext caller = defaultCaller("delta_gap", clock);
            SessionId sid = new SessionId("s_gap");
            RunId rid = new RunId("r_gap");
            ModelCallId mcid = new ModelCallId("mc_gap");
            UsageScope scope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns");
            AttemptId aid = new AttemptId("att_gap");

            AttemptUsage c1 = TestFixtures.attemptUsage(scope, aid, Operation.GENERATE, Purpose.ANSWER, AttemptStatus.STREAMING, simpleTotalVector(2, BASE_TIME), BASE_TIME, Optional.empty());
            AttemptUsage c3 = TestFixtures.attemptUsage(scope, aid, Operation.GENERATE, Purpose.ANSWER, AttemptStatus.SUCCEEDED, simpleTotalVector(3, BASE_TIME), BASE_TIME, Optional.empty());
            AttemptUsage c2Zero = TestFixtures.attemptUsage(scope, aid, Operation.GENERATE, Purpose.ANSWER, AttemptStatus.STREAMING, simpleTotalVector(0, BASE_TIME), BASE_TIME, Optional.empty());
            AttemptUsage c2Bad = TestFixtures.attemptUsage(scope, aid, Operation.GENERATE, Purpose.ANSWER, AttemptStatus.STREAMING, simpleTotalVector(1, BASE_TIME), BASE_TIME, Optional.empty());

            await(ledger.sink().record(TestFixtures.observation("dg_1", scope, List.of(), "cloud", c1, "delta-src", 1L, StreamMode.DELTA, BASE_TIME, false, false)));
            IngestResult after3 = await(ledger.sink().record(TestFixtures.observation("dg_3", scope, List.of(), "cloud", c3, "delta-src", 3L, StreamMode.DELTA, BASE_TIME.plusMillis(3), true, true)));
            assertEquals(IngestStatus.PROVISIONAL, after3.status(), "Withheld chunk 2 must block confirmation");

            UsageSummary provisional = await(ledger.service().run(rid, defaultRollup(), caller));
            assertEquals(0L, provisional.confirmedAttempts());

            // Reinsert chunk 2 as explicit zero -> promotes to confirmed total 5
            IngestResult confirmed = await(ledger.sink().record(TestFixtures.observation("dg_2", scope, List.of(), "cloud", c2Zero, "delta-src", 2L, StreamMode.DELTA, BASE_TIME.plusMillis(2), false, false)));
            assertEquals(1L, confirmed.revision());

            // Duplicate chunk 2 under a second observationId -> no added tokens
            await(ledger.sink().record(TestFixtures.observation("dg_2_dup", scope, List.of(), "cloud", c2Zero, "delta-src", 2L, StreamMode.DELTA, BASE_TIME.plusMillis(4), false, false)));

            // Conflicting chunk 2 with value 1 -> QUARANTINED and total remains 5
            IngestResult conflict = await(ledger.sink().record(TestFixtures.observation("dg_2_bad", scope, List.of(), "cloud", c2Bad, "delta-src", 2L, StreamMode.DELTA, BASE_TIME.plusMillis(5), false, false)));
            assertEquals(IngestStatus.QUARANTINED, conflict.status());

            UsageSummary finalSum = await(ledger.service().run(rid, defaultRollup(), caller));
            assertEquals(5L, finalSum.knownTotals().fields().get("providerTotal").value().orElseThrow());
        }
    }

    /**
     * US-D03: verifies one logical call with failed physical attempt A1 (12) and succeeded physical
     * attempt A2 (18): selecting A2 + replaying selection produces known physical total 30,
     * {@code selectedResult=A2}, 2 observed attempts, and attempting to select A1 next fails/conflicts.
     */
    @Test
    void aggregatesFailedAndSucceededAttemptsAndEnforcesSingleSelectedResult() {
        try (UsageLedger ledger = openUnitLedger()) {
            CallContext caller = defaultCaller("sel_1", clock);
            SessionId sid = new SessionId("s_sel");
            RunId rid = new RunId("r_sel");
            ModelCallId mcid = new ModelCallId("mc_sel");
            UsageScope scope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns");

            AttemptId a1 = new AttemptId("A1");
            AttemptId a2 = new AttemptId("A2");
            AttemptUsage u1 = TestFixtures.attemptUsage(
                    scope, a1, Operation.GENERATE, Purpose.ANSWER, AttemptStatus.FAILED,
                    simpleTotalVector(12, BASE_TIME), BASE_TIME, Optional.empty());
            AttemptUsage u2 = TestFixtures.attemptUsage(
                    scope, a2, Operation.GENERATE, Purpose.ANSWER, AttemptStatus.SUCCEEDED,
                    simpleTotalVector(18, BASE_TIME), BASE_TIME.plusSeconds(1), Optional.empty());

            await(ledger.sink().record(TestFixtures.observation("o_a1", scope, List.of(), "cloud", u1, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, false)));
            await(ledger.sink().record(TestFixtures.observation("o_a2", scope, List.of(), "cloud", u2, "wire", 1L, StreamMode.SINGLE, BASE_TIME.plusSeconds(1), true, true)));
            // Replay selection of A2 under a new observationId -> idempotent, zero added tokens
            await(ledger.sink().record(TestFixtures.observation("o_a2_sel_replay", scope, List.of(), "cloud", u2, "wire", 2L, StreamMode.SINGLE, BASE_TIME.plusSeconds(2), true, true)));

            // Attempting to select A1 after A2 is already adopted must fail or quarantine without changing selection
            UsageObservation conflictingSelection = TestFixtures.observation(
                    "o_a1_conflict_sel", scope, List.of(), "cloud", u1, "wire", 2L, StreamMode.SINGLE, BASE_TIME.plusSeconds(3), true, true);
            try {
                IngestResult res = await(ledger.sink().record(conflictingSelection));
                assertEquals(IngestStatus.QUARANTINED, res.status());
            } catch (RuntimeException expected) {
                assertTrue(expected instanceof io.github.izuloom.korda.harness.HarnessException);
            }

            CallUsage callUsage = await(ledger.service().call(mcid, caller));
            assertEquals(2, callUsage.attempts().size());
            assertEquals(Optional.of(a2), callUsage.selectedResult());
            assertEquals(30L, callUsage.knownUsage().fields().get("providerTotal").value().orElseThrow());
        }
    }
}
