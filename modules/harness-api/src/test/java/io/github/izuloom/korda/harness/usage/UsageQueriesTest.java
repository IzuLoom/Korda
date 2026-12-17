package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.TestFixtures;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.BASE_TIME;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.caller;
import static io.github.izuloom.korda.harness.TestFixtures.confirmed;
import static io.github.izuloom.korda.harness.TestFixtures.counted;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static io.github.izuloom.korda.harness.TestFixtures.defaultRollup;
import static io.github.izuloom.korda.harness.TestFixtures.defaultTimings;
import static io.github.izuloom.korda.harness.TestFixtures.notApplicable;
import static io.github.izuloom.korda.harness.TestFixtures.simpleTotalVector;
import static io.github.izuloom.korda.harness.TestFixtures.unknown;
import static io.github.izuloom.korda.harness.TestFixtures.vectorA;
import static io.github.izuloom.korda.harness.TestFixtures.vectorB;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link UsageService} rollups, ancestor hierarchies, 32-child union, session
 * gap resolution, exact fact keys, {@code ~gap} grouping, model grouping key disambiguation,
 * half-open time windows, and subtotal overflow covering US-D06, US-T03, US-T08, and US-R02.
 */
class UsageQueriesTest {
    private static final String FACT_B_ID =
            "3578216b28ab22f1186712db007ca405cb29e9912cc4edd7bb43de1bb9a366c8";
    private static final String FACT_G_ID =
            "f2b1b758b116d5f0f377579bee247ece557b716f3a16375bff4a2ccd1f018a63";
    private static final String FACT_GAP_ID =
            "f5bac88d758324af1140748526b4d778630f3a45ef78f3e90102e644cc88213e";

    private TestFixtures.MutableClock clock;
    private ExecutorService worker;

    /** Creates the usage-queries contract test suite. */
    UsageQueriesTest() {}

    /** Initializes shared clock and worker pool before each test. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(4, "usage-queries-test");
    }

    /** Shuts down worker pool after each test. */
    @AfterEach
    void tearDown() {
        TestFixtures.shutdown(worker);
    }

    /**
     * Opens a fresh recovered {@link UsageLedger} on partition {@code "unit"}.
     *
     * @return recovered ledger
     */
    private UsageLedger openLedger() {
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
     * US-D06 & US-T08: verifies ancestor paths {@code []}, {@code [r0]}, {@code [r0,r1]} with
     * middle node {@code r1} having zero direct calls (r0 inclusive=18, r0 direct=7, r1 inclusive=11,
     * session inclusive=18), invalid ancestry rejection, and 32 parallel child calls * 10 = 320.
     */
    @Test
    void rollsUpAncestorHierarchyMiddleNodeWithoutDirectCallsAnd32Children() {
        try (UsageLedger ledger = openLedger()) {
            CallContext caller = defaultCaller("q_anc", clock);
            SessionId sid = new SessionId("s_anc");
            RunId r0 = new RunId("r0");
            RunId r1 = new RunId("r1"); // middle node with NO direct model calls
            RunId r2 = new RunId("r2");

            // r0 has direct call of 7
            ModelCallId mc0 = new ModelCallId("mc_r0");
            UsageScope s0 = new UsageScope(sid, Optional.of(r0), Optional.of(mc0), "ns");
            AttemptUsage a0 = TestFixtures.attemptUsage(s0, new AttemptId("att_r0"), Operation.GENERATE, Purpose.ANSWER, AttemptStatus.SUCCEEDED, simpleTotalVector(7, BASE_TIME), BASE_TIME, Optional.empty());
            await(ledger.sink().record(TestFixtures.observation("obs_r0", s0, List.of(), "cloud", a0, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true)));

            // r2 has ancestors [r0, r1] and direct call of 11
            ModelCallId mc2 = new ModelCallId("mc_r2");
            UsageScope s2 = new UsageScope(sid, Optional.of(r2), Optional.of(mc2), "ns");
            AttemptUsage a2 = TestFixtures.attemptUsage(s2, new AttemptId("att_r2"), Operation.GENERATE, Purpose.SUBAGENT, AttemptStatus.SUCCEEDED, simpleTotalVector(11, BASE_TIME), BASE_TIME.plusSeconds(1), Optional.empty());
            await(ledger.sink().record(TestFixtures.observation("obs_r2", s2, List.of(r0, r1), "cloud", a2, "wire", 1L, StreamMode.SINGLE, BASE_TIME.plusSeconds(1), true, true)));

            UsageSummary r0Inclusive = await(ledger.service().run(r0, new RollupOptions(true, OptionalLong.empty(), Optional.empty(), Optional.empty()), caller));
            UsageSummary r0Direct = await(ledger.service().run(r0, new RollupOptions(false, OptionalLong.empty(), Optional.empty(), Optional.empty()), caller));
            UsageSummary r1Inclusive = await(ledger.service().run(r1, new RollupOptions(true, OptionalLong.empty(), Optional.empty(), Optional.empty()), caller));
            UsageSummary sessionInclusive = await(ledger.service().session(sid, defaultRollup(), caller));

            assertEquals(18L, r0Inclusive.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(7L, r0Direct.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(11L, r1Inclusive.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(18L, sessionInclusive.knownTotals().fields().get("providerTotal").value().orElseThrow());

            // Contradictory ancestry for r2 (changing [r0, r1] to [r0]) must fail SCOPE_CONFLICT
            ModelCallId mcBad = new ModelCallId("mc_bad_anc");
            UsageScope sBad = new UsageScope(sid, Optional.of(r2), Optional.of(mcBad), "ns");
            AttemptUsage aBad = TestFixtures.attemptUsage(sBad, new AttemptId("att_bad"), Operation.GENERATE, Purpose.SUBAGENT, AttemptStatus.SUCCEEDED, simpleTotalVector(5, BASE_TIME), BASE_TIME.plusSeconds(2), Optional.empty());
            TestFixtures.assertHarnessProblem(
                    ledger.sink().record(TestFixtures.observation("obs_bad_anc", sBad, List.of(r0), "cloud", aBad, "wire", 1L, StreamMode.SINGLE, BASE_TIME.plusSeconds(2), true, true)),
                    "SCOPE_CONFLICT");

            // 32 child runs * 10 = 320 under root32
            SessionId sid32 = new SessionId("s_32");
            RunId root32 = new RunId("root_32");
            for (int i = 0; i < 32; i++) {
                RunId child = new RunId("child_" + i);
                ModelCallId mc = new ModelCallId("mc_c_" + i);
                UsageScope sc = new UsageScope(sid32, Optional.of(child), Optional.of(mc), "ns");
                AttemptUsage att = TestFixtures.attemptUsage(sc, new AttemptId("att_c_" + i), Operation.GENERATE, Purpose.SUBAGENT, AttemptStatus.SUCCEEDED, simpleTotalVector(10, BASE_TIME), BASE_TIME.plusMillis(i), Optional.empty());
                await(ledger.sink().record(TestFixtures.observation("obs_c_" + i, sc, List.of(root32), "cloud", att, "wire", 1L, StreamMode.SINGLE, BASE_TIME.plusMillis(i), true, true)));
            }
            UsageSummary sum32 = await(ledger.service().run(root32, defaultRollup(), caller));
            assertEquals(32L, sum32.confirmedAttempts());
            assertEquals(320L, sum32.knownTotals().fields().get("providerTotal").value().orElseThrow());
        }
    }

    /**
     * US-T03: verifies pre-existing session 5000 + A+B (3050) = 8050, cancelled attempt C without
     * final usage yields {@code PARTIAL} with 1 unresolved attempt, and late independently
     * confirmed C=0 resolves the gap to {@code COMPLETE} with total unchanged at 8050.
     */
    @Test
    void tracksSessionSubtotal8050AndResolvesCancelledZeroAttemptToComplete() {
        try (UsageLedger ledger = openLedger()) {
            CallContext caller = defaultCaller("q_t03", clock);
            SessionId sid = new SessionId("s_t03");
            RunId rPre = new RunId("r_pre");
            RunId rCur = new RunId("r_cur");

            // Pre-existing 5000 + A (1300) + B (1750) = 8050
            recordSimple(ledger, sid, rPre, "mc_pre", "a_pre", simpleTotalVector(5000, BASE_TIME), BASE_TIME, true);
            recordSimple(ledger, sid, rCur, "mc_a", "a_a", vectorA(BASE_TIME), BASE_TIME.plusSeconds(1), true);
            recordSimple(ledger, sid, rCur, "mc_b", "a_b", vectorB(BASE_TIME), BASE_TIME.plusSeconds(2), true);

            // Cancelled attempt C with missing final counts -> unresolved, PARTIAL
            ModelCallId mcC = new ModelCallId("mc_c");
            UsageScope scC = new UsageScope(sid, Optional.of(rCur), Optional.of(mcC), "ns");
            TokenVector unknownVec = new TokenVector(
                    unknown("cancelled", BASE_TIME), unknown("cancelled", BASE_TIME), unknown("cancelled", BASE_TIME),
                    unknown("cancelled", BASE_TIME), unknown("cancelled", BASE_TIME), unknown("cancelled", BASE_TIME),
                    unknown("cancelled", BASE_TIME), unknown("cancelled", BASE_TIME),
                    Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
            AttemptUsage attCancel = TestFixtures.attemptUsage(
                    scC, new AttemptId("a_c"), Operation.GENERATE, Purpose.ANSWER,
                    AttemptStatus.CANCELLED, unknownVec, BASE_TIME.plusSeconds(3), Optional.empty());
            await(ledger.sink().record(TestFixtures.observation("obs_c_cancel", scC, List.of(), "cloud", attCancel, "wire", 1L, StreamMode.SINGLE, BASE_TIME.plusSeconds(3), false, false)));

            UsageSummary partial = await(ledger.service().session(sid, defaultRollup(), caller));
            assertEquals(8050L, partial.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(1L, partial.unresolvedAttempts());
            assertEquals(Coverage.PARTIAL, partial.coverage());

            // Late independently confirmed C = 0 removes unresolved gap without incrementing tokens
            AttemptUsage attZero = TestFixtures.attemptUsage(
                    scC, new AttemptId("a_c"), Operation.GENERATE, Purpose.ANSWER,
                    AttemptStatus.CANCELLED, simpleTotalVector(0, BASE_TIME.plusSeconds(4)), BASE_TIME.plusSeconds(3), Optional.empty());
            await(ledger.sink().record(TestFixtures.observation("obs_c_zero", scC, List.of(), "cloud", attZero, "wire", 2L, StreamMode.SINGLE, BASE_TIME.plusSeconds(4), true, false)));

            UsageSummary resolved = await(ledger.service().session(sid, defaultRollup(), caller));
            assertEquals(8050L, resolved.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(0L, resolved.unresolvedAttempts());
            assertEquals(Coverage.COMPLETE, resolved.coverage());
        }
    }

    /**
     * US-R02 & US-D06: verifies exact fact keys for {@code b} ({@code 3578216b...}), {@code g}
     * ({@code f2b1b758...}), and blind spot {@code c/o1} ({@code f5bac88d...}); verifies half-open
     * time window {@code [10ms, 20ms)} across watermarks 3 and 4; verifies {@code ~gap} grouping
     * with {@code Coverage.UNKNOWN}; verifies distinct model grouping keys for
     * {@code ("a","b:c","d")} vs {@code ("a:b","c","d")}; and verifies cross-namespace denial.
     */
    @Test
    void verifiesExactFactKeysHalfOpenTimeWindowsGapGroupAndModelKeyDisambiguation() {
        try (UsageLedger ledger = openLedger()) {
            CallContext caller = defaultCaller("q_r02", clock);
            SessionId sid = new SessionId("s_r02");
            RunId rid = new RunId("r_r02");

            Instant t10 = Instant.ofEpochMilli(10);
            Instant t20 = Instant.ofEpochMilli(20);

            // Commit a=7 at 10ms, b=11 at 20ms, COUNT g=41 at 15ms
            IngestResult resA = recordWithIds(ledger, sid, rid, "mc_a", "a", Operation.GENERATE, Purpose.ANSWER,
                    TestFixtures.defaultModelRef(), simpleTotalVector(7, t10), t10);
            IngestResult resB = recordWithIds(ledger, sid, rid, "mc_b", "b", Operation.GENERATE, Purpose.ANSWER,
                    TestFixtures.defaultModelRef(), simpleTotalVector(11, t20), t20);

            TokenVector countVec = new TokenVector(
                    counted(41, t10), notApplicable("count", t10), notApplicable("count", t10),
                    notApplicable("count", t10), notApplicable("count", t10), notApplicable("count", t10),
                    notApplicable("count", t10), notApplicable("count", t10),
                    Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
            IngestResult resG = recordWithIds(ledger, sid, rid, "mc_g", "g", Operation.COUNT, Purpose.CONTEXT,
                    TestFixtures.defaultModelRef(), countVec, Instant.ofEpochMilli(15));

            assertEquals(FACT_B_ID, resB.factId().value());
            assertEquals(FACT_G_ID, resG.factId().value());

            // At watermark 3: generation=18, COUNT.input=41
            UsageSummary wm3 = await(ledger.service().run(rid, new RollupOptions(true, OptionalLong.of(3L), Optional.empty(), Optional.empty()), caller));
            assertEquals(18L, wm3.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(41L, wm3.byOperation().get(Operation.COUNT).fields().get("input").value().orElseThrow());

            // Correct a from 7 -> 9 at commit 4
            await(ledger.sink().correct(new UsageCorrection(
                    resA.factId(), "corr_a_9", 1L, simpleTotalVector(9, Instant.ofEpochMilli(30)),
                    SAMPLE_SHA256_A, Instant.ofEpochMilli(30), "recount")));

            // Half-open [10ms, 20ms) includes a (at 10ms) and excludes b (at 20ms): 7 at wm 3, 9 at wm 4
            UsageSummary winWm3 = await(ledger.service().run(rid, new RollupOptions(true, OptionalLong.of(3L), Optional.of(t10), Optional.of(t20)), caller));
            UsageSummary winWm4 = await(ledger.service().run(rid, new RollupOptions(true, OptionalLong.of(4L), Optional.of(t10), Optional.of(t20)), caller));
            UsageSummary unboundedWm4 = await(ledger.service().run(rid, new RollupOptions(true, OptionalLong.of(4L), Optional.empty(), Optional.empty()), caller));
            assertEquals(7L, winWm3.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(9L, winWm4.knownTotals().fields().get("providerTotal").value().orElseThrow());
            assertEquals(20L, unboundedWm4.knownTotals().fields().get("providerTotal").value().orElseThrow());

            // Blind spot in separate session: modelCallId="c", observationId="o1" -> exact gap factId & ~gap group
            SessionId sidGap = new SessionId("s_blind");
            RunId ridGap = new RunId("r_blind");
            ModelCallId mcGap = new ModelCallId("c");
            UsageScope gapScope = new UsageScope(sidGap, Optional.of(ridGap), Optional.of(mcGap), "ns");
            UsageObservation gapObs = new UsageObservation(
                    "o1", gapScope, List.of(), "cloud", mcGap, "agent-gap",
                    Operation.GENERATE, Purpose.ANSWER, Optional.empty(), "sdk", 1L,
                    StreamMode.UNKNOWN, BASE_TIME, false, false, Optional.of("hidden_sdk_retry"), Optional.empty());
            IngestResult gapRes = await(ledger.sink().record(gapObs));
            assertEquals(FACT_GAP_ID, gapRes.factId().value());

            UsageSummary gapSummary = await(ledger.service().session(sidGap, defaultRollup(), caller));
            assertEquals(0L, gapSummary.observedAttempts());
            assertEquals(Coverage.UNKNOWN, gapSummary.coverage());

            UsageBreakdown gapBreakdown = await(ledger.service().breakdown(
                    new UsageQuery(new UsageScope(sidGap, Optional.empty(), Optional.empty(), "ns"),
                            defaultRollup(), Grouping.MODEL), caller));
            assertTrue(gapBreakdown.groups().containsKey("~gap"), "Blind spot must appear under ~gap group");

            // Distinct model grouping keys: ("a","b:c","d") vs ("a:b","c","d")
            SessionId sidModel = new SessionId("s_models");
            RunId ridModel = new RunId("r_models");
            recordWithIds(ledger, sidModel, ridModel, "mc_m1", "am1", Operation.GENERATE, Purpose.ANSWER,
                    new ModelRef("a", "b:c", "d"), simpleTotalVector(10, BASE_TIME), BASE_TIME);
            recordWithIds(ledger, sidModel, ridModel, "mc_m2", "am2", Operation.GENERATE, Purpose.ANSWER,
                    new ModelRef("a:b", "c", "d"), simpleTotalVector(20, BASE_TIME), BASE_TIME);

            UsageBreakdown modelBreakdown = await(ledger.service().breakdown(
                    new UsageQuery(new UsageScope(sidModel, Optional.of(ridModel), Optional.empty(), "ns"),
                            defaultRollup(), Grouping.MODEL), caller));
            assertEquals(2, modelBreakdown.groups().size(), "Colon-containing model keys must remain distinct");
            assertNotEquals(
                    modelBreakdown.groups().keySet().iterator().next(),
                    modelBreakdown.groups().keySet().stream().skip(1).findFirst().orElseThrow());

            // Caller in another namespace is denied
            CallContext foreign = caller("bob", "other-ns", 1L, "foreign_q", clock);
            TestFixtures.assertHarnessProblem(ledger.service().session(sid, defaultRollup(), foreign), "DENIED");
        }
    }

    /**
     * US-D06: verifies {@link Long#MAX_VALUE}+1 in one field exposes {@code ARITHMETIC_OVERFLOW}
     * on the affected {@link FieldSubtotal} while preserving unaffected fields cleanly.
     */
    @Test
    void isolatesSubtotalOverflowWhilePreservingUnaffectedFields() {
        try (UsageLedger ledger = openLedger()) {
            CallContext caller = defaultCaller("q_ov", clock);
            SessionId sid = new SessionId("s_ov");
            RunId rid = new RunId("r_ov");

            TokenVector v1 = new TokenVector(
                    confirmed(Long.MAX_VALUE - 5L, BASE_TIME), confirmed(0, BASE_TIME), confirmed(Long.MAX_VALUE - 5L, BASE_TIME),
                    confirmed(5, BASE_TIME), confirmed(0, BASE_TIME), confirmed(0, BASE_TIME),
                    confirmed(Long.MAX_VALUE, BASE_TIME), notApplicable("p", BASE_TIME),
                    Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
            TokenVector v2 = new TokenVector(
                    confirmed(6, BASE_TIME), confirmed(0, BASE_TIME), confirmed(6, BASE_TIME),
                    confirmed(7, BASE_TIME), confirmed(0, BASE_TIME), confirmed(0, BASE_TIME),
                    confirmed(13, BASE_TIME), notApplicable("p", BASE_TIME),
                    Map.of(), Optional.empty(), OptionalLong.empty(), List.of());

            recordSimple(ledger, sid, rid, "mc_ov_1", "a_ov_1", v1, BASE_TIME, true);
            recordSimple(ledger, sid, rid, "mc_ov_2", "a_ov_2", v2, BASE_TIME.plusSeconds(1), true);

            UsageSummary summary = await(ledger.service().run(rid, defaultRollup(), caller));
            FieldSubtotal inputSub = summary.knownTotals().fields().get("input");
            FieldSubtotal candSub = summary.knownTotals().fields().get("candidateOutput");
            assertTrue(inputSub.value().isEmpty());
            assertEquals("ARITHMETIC_OVERFLOW", inputSub.problem().orElseThrow().code());
            assertEquals(12L, candSub.value().orElseThrow(),
                    "Unaffected candidateOutput subtotal must remain exact (5 + 7 = 12)");
        }
    }

    /**
     * Helper to record a single confirmed observation with default model and providerScope {@code "cloud"}.
     *
     * @param ledger target ledger
     * @param sid session ID
     * @param rid run ID
     * @param callId model call ID
     * @param attemptId attempt ID
     * @param vec token vector
     * @param submittedAt submission instant
     * @param authoritativeFinal finality flag
     */
    private static void recordSimple(
            UsageLedger ledger, SessionId sid, RunId rid, String callId, String attemptId,
            TokenVector vec, Instant submittedAt, boolean authoritativeFinal) {
        ModelCallId mcid = new ModelCallId(callId);
        UsageScope scope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns");
        AttemptUsage att = TestFixtures.attemptUsage(
                scope, new AttemptId(attemptId), Operation.GENERATE, Purpose.ANSWER,
                AttemptStatus.SUCCEEDED, vec, submittedAt, Optional.empty());
        await(ledger.sink().record(TestFixtures.observation(
                "obs_" + attemptId, scope, List.of(), "cloud", att, "wire", 1L, StreamMode.SINGLE, submittedAt, authoritativeFinal, authoritativeFinal)));
    }

    /**
     * Helper to record an authoritative observation with explicit operation, purpose, and model ref.
     *
     * @param ledger target ledger
     * @param sid session ID
     * @param rid run ID
     * @param callId model call ID
     * @param attemptId attempt ID
     * @param op operation
     * @param purpose purpose
     * @param modelRef model reference
     * @param vec token vector
     * @param submittedAt submission instant
     * @return ingest result containing the exact computed {@link UsageFactId}
     */
    private static IngestResult recordWithIds(
            UsageLedger ledger, SessionId sid, RunId rid, String callId, String attemptId,
            Operation op, Purpose purpose, ModelRef modelRef, TokenVector vec, Instant submittedAt) {
        ModelCallId mcid = new ModelCallId(callId);
        UsageScope scope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns");
        AttemptUsage att = new AttemptUsage(
                scope, mcid, new AttemptId(attemptId), Optional.of("resp_" + attemptId),
                op, purpose, modelRef, Optional.of(modelRef), "proj-unit", "us-central1",
                AttemptStatus.SUCCEEDED, vec, defaultTimings(submittedAt), Optional.empty(),
                0L, Coverage.COMPLETE, List.of());
        return await(ledger.sink().record(TestFixtures.observation(
                "obs_" + attemptId, scope, List.of(), "cloud", att, "wire", 1L, StreamMode.SINGLE, submittedAt, true, true)));
    }
}
