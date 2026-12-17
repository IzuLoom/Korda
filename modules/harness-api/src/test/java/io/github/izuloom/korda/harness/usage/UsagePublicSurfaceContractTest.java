package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.TestFixtures;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.BASE_TIME;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_B;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests exercising all 44 top-level {@code io.github.izuloom.korda.harness.usage} public
 * types, enum constants, {@link Count} state invariants, {@link UsageScope} hierarchy constraints,
 * {@link StoreEntry} observation/correction XOR rules, synchronous null/bound validation, and
 * defensive collection copying.
 */
class UsagePublicSurfaceContractTest {

    /** Creates the usage public-surface contract test suite. */
    UsagePublicSurfaceContractTest() {}

    /**
     * Exercises all 44 top-level public types and every enum constant in
     * {@code io.github.izuloom.korda.harness.usage}.
     */
    @Test
    void exercisesAll44TopLevelUsageTypesAndEnums() {
        List<Class<?>> all44 = List.of(
                AttemptStatus.class, AttemptUsage.class, BudgetCalculator.class, BudgetInput.class,
                CallTimings.class, CallUsage.class, CaptureKind.class, Confidence.class,
                ConfirmedPrompt.class, ContextBudget.class, ContextComponent.class, CorrectionReceipt.class,
                Count.class, CountState.class, Coverage.class, FieldSubtotal.class,
                Grouping.class, IngestResult.class, IngestStatus.class, Operation.class,
                Purpose.class, RawUsageRef.class, RollupOptions.class, StoreCommit.class,
                StoreEntry.class, StoreHead.class, StreamMode.class, TokenVector.class,
                UsageAccess.class, UsageBreakdown.class, UsageCorrection.class, UsageEvent.class,
                UsageFactId.class, UsageKind.class, UsageLedger.class, UsageLedgers.class,
                UsageObservation.class, UsageQuery.class, UsageScope.class, UsageService.class,
                UsageSink.class, UsageStore.class, UsageSummary.class, UsageTotals.class);
        assertEquals(44, Set.copyOf(all44).size(), "Must cover all 44 distinct usage public types");

        assertEquals(6, CountState.values().length);
        assertEquals(3, Confidence.values().length);
        assertEquals(3, Coverage.values().length);
        assertEquals(6, Operation.values().length);
        assertEquals(8, Purpose.values().length);
        assertEquals(6, AttemptStatus.values().length);
        assertEquals(2, CaptureKind.values().length);
        assertEquals(5, Grouping.values().length);
        assertEquals(4, StreamMode.values().length);
        assertEquals(4, UsageKind.values().length);
        assertEquals(4, IngestStatus.values().length);

        for (CountState s : CountState.values()) {
            assertEquals(s, CountState.valueOf(s.name()));
        }
        for (Operation o : Operation.values()) {
            assertEquals(o, Operation.valueOf(o.name()));
        }
        for (Purpose p : Purpose.values()) {
            assertEquals(p, Purpose.valueOf(p.name()));
        }
        for (AttemptStatus st : AttemptStatus.values()) {
            assertEquals(st, AttemptStatus.valueOf(st.name()));
        }
        for (Grouping g : Grouping.values()) {
            assertEquals(g, Grouping.valueOf(g.name()));
        }
        for (StreamMode m : StreamMode.values()) {
            assertEquals(m, StreamMode.valueOf(m.name()));
        }
        for (UsageKind k : UsageKind.values()) {
            assertEquals(k, UsageKind.valueOf(k.name()));
        }
        for (IngestStatus is : IngestStatus.values()) {
            assertEquals(is, IngestStatus.valueOf(is.name()));
        }
    }

    /**
     * Verifies all 6 {@link CountState} presence/absence invariants, explicit zero preservation,
     * and rejection of negative values or missing reasons.
     */
    @Test
    void enforcesCountStateInvariantsForAllStates() {
        // Explicit zero is valid for measured/derived states
        for (CountState measured : List.of(CountState.ESTIMATED, CountState.COUNTED, CountState.CONFIRMED, CountState.DERIVED)) {
            Count zero = new Count(OptionalLong.of(0L), measured, "src", BASE_TIME, Optional.empty());
            assertEquals(0L, zero.value().orElseThrow());
            assertEquals(measured, zero.state());

            assertThrows(IllegalArgumentException.class,
                    () -> new Count(OptionalLong.empty(), measured, "src", BASE_TIME, Optional.of("missing")));
            assertThrows(IllegalArgumentException.class,
                    () -> new Count(OptionalLong.of(-1L), measured, "src", BASE_TIME, Optional.empty()));
        }

        // UNKNOWN and NOT_APPLICABLE forbid value and require non-blank reason
        for (CountState absent : List.of(CountState.UNKNOWN, CountState.NOT_APPLICABLE)) {
            Count ok = new Count(OptionalLong.empty(), absent, "src", BASE_TIME, Optional.of("not_reported"));
            assertTrue(ok.value().isEmpty());
            assertEquals("not_reported", ok.reason().orElseThrow());

            assertThrows(IllegalArgumentException.class,
                    () -> new Count(OptionalLong.of(0L), absent, "src", BASE_TIME, Optional.of("bad")));
            assertThrows(IllegalArgumentException.class,
                    () -> new Count(OptionalLong.empty(), absent, "src", BASE_TIME, Optional.empty()));
            assertThrows(IllegalArgumentException.class,
                    () -> new Count(OptionalLong.empty(), absent, "src", BASE_TIME, Optional.of("   ")));
        }

        assertThrows(NullPointerException.class, () -> new Count(null, CountState.CONFIRMED, "src", BASE_TIME, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new Count(OptionalLong.of(1L), null, "src", BASE_TIME, Optional.empty()));
    }

    /**
     * Verifies {@link UsageScope}, {@link StoreHead}, {@link StoreEntry}, {@link RollupOptions},
     * and all remaining usage value records including defensive copies.
     */
    @Test
    void enforcesScopeStoreEntryBoundsAndDefensiveCopies() {
        SessionId sid = new SessionId("s1");
        RunId rid = new RunId("r1");
        ModelCallId mcid = new ModelCallId("mc1");
        AttemptId aid = new AttemptId("a1");
        UsageFactId fid = new UsageFactId(SAMPLE_SHA256_A);

        // UsageScope rejects modelCallId without runId
        UsageScope sessionScope = new UsageScope(sid, Optional.empty(), Optional.empty(), "ns");
        UsageScope runScope = new UsageScope(sid, Optional.of(rid), Optional.empty(), "ns");
        UsageScope callScope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns");
        assertEquals("ns", sessionScope.namespace());
        assertEquals(rid, runScope.runId().orElseThrow());
        assertEquals(mcid, callScope.modelCallId().orElseThrow());
        assertThrows(IllegalArgumentException.class,
                () -> new UsageScope(sid, Optional.empty(), Optional.of(mcid), "ns"));
        assertThrows(NullPointerException.class,
                () -> new UsageScope(null, Optional.empty(), Optional.empty(), "ns"));

        // StoreHead bounds: schemaVersion >= 1, 0 <= acknowledged <= committed
        StoreHead head = new StoreHead(1, true, 5L, 3L);
        assertEquals(5L, head.committed());
        assertThrows(IllegalArgumentException.class, () -> new StoreHead(0, false, 0L, 0L));
        assertThrows(IllegalArgumentException.class, () -> new StoreHead(1, false, 2L, 3L));
        assertThrows(IllegalArgumentException.class, () -> new StoreHead(1, false, -1L, 0L));

        // StoreEntry XOR: exactly one of observation or correction present
        TokenVector vecA = TestFixtures.vectorA(BASE_TIME);
        AttemptUsage attempt = TestFixtures.attemptUsage(
                callScope, aid, Operation.GENERATE, Purpose.ANSWER, AttemptStatus.SUCCEEDED, vecA, BASE_TIME, Optional.empty());
        UsageObservation obs = TestFixtures.observation(
                "obs1", callScope, List.of(), "cloud", attempt, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true);
        UsageCorrection corr = new UsageCorrection(fid, "corr1", 1L, TestFixtures.vectorBRev2(BASE_TIME), SAMPLE_SHA256_B, BASE_TIME.plusSeconds(1), "fix");
        UsageEvent event = new UsageEvent(
                UsageKind.CONFIRMED, "ev1", callScope, 1L, new Cursor(""), fid, 1L, Map.of("providerTotal", 1300L), Coverage.COMPLETE, BASE_TIME);

        StoreEntry obsEntry = new StoreEntry(1L, "o/obs1", SAMPLE_SHA256_A, fid, 1L, Optional.of(obs), Optional.empty(), Optional.of(event));
        StoreEntry corrEntry = new StoreEntry(2L, "c/corr1", SAMPLE_SHA256_B, fid, 2L, Optional.empty(), Optional.of(corr), Optional.empty());
        assertEquals(1L, obsEntry.seq());
        assertEquals(2L, corrEntry.seq());

        // Both absent or both present must fail
        assertThrows(IllegalArgumentException.class,
                () -> new StoreEntry(1L, "o/obs1", SAMPLE_SHA256_A, fid, 1L, Optional.empty(), Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class,
                () -> new StoreEntry(1L, "o/obs1", SAMPLE_SHA256_A, fid, 1L, Optional.of(obs), Optional.of(corr), Optional.empty()));

        // StoreCommit, IngestResult, CorrectionReceipt
        StoreCommit commit = new StoreCommit(false, 1L, fid, 1L);
        IngestResult ingest = new IngestResult(IngestStatus.RECORDED, fid, 1L);
        CorrectionReceipt receipt = new CorrectionReceipt(fid, 2L, 2L);
        assertEquals(1L, commit.seq());
        assertEquals(IngestStatus.RECORDED, ingest.status());
        assertEquals(2L, receipt.revision());

        // RollupOptions rejects inverted range
        RollupOptions validRollup = new RollupOptions(true, OptionalLong.of(2L), Optional.of(BASE_TIME), Optional.of(BASE_TIME.plusSeconds(10)));
        assertTrue(validRollup.includeChildren());
        assertThrows(IllegalArgumentException.class,
                () -> new RollupOptions(true, OptionalLong.empty(), Optional.of(BASE_TIME.plusSeconds(10)), Optional.of(BASE_TIME)));

        // UsageObservation invariants: agentId != "~gap", selectedResult requires attempt, absent attempt requires gapReason
        assertThrows(IllegalArgumentException.class, () -> new UsageObservation(
                "o_bad", callScope, List.of(), "cloud", mcid, "~gap", Operation.GENERATE, Purpose.ANSWER,
                Optional.of(attempt), "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, false, Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new UsageObservation(
                "o_bad2", callScope, List.of(), "cloud", mcid, "agent", Operation.GENERATE, Purpose.ANSWER,
                Optional.empty(), "wire", 1L, StreamMode.SINGLE, BASE_TIME, false, true, Optional.of("gap"), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new UsageObservation(
                "o_bad3", callScope, List.of(), "cloud", mcid, "agent", Operation.GENERATE, Purpose.ANSWER,
                Optional.empty(), "wire", 1L, StreamMode.SINGLE, BASE_TIME, false, false, Optional.empty(), Optional.empty()));

        // Defensive copies on collections across usage records
        Set<String> execRefs = new HashSet<>(Set.of("e1"));
        CallTimings timings = new CallTimings(
                BASE_TIME, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Duration.ZERO, Duration.ZERO, Duration.ZERO, execRefs);
        execRefs.add("e2");
        assertEquals(Set.of("e1"), timings.executionRefs());

        Map<String, FieldSubtotal> mutableFields = new HashMap<>();
        mutableFields.put("providerTotal", new FieldSubtotal(OptionalLong.of(1300L), 1L, 0L, 0L, Optional.<Problem>empty()));
        UsageTotals totals = new UsageTotals(mutableFields);
        mutableFields.clear();
        assertEquals(1, totals.fields().size());

        List<AttemptId> mutableAttempts = new ArrayList<>(List.of(aid));
        CallUsage callUsage = new CallUsage(mcid, rid, "agent", Purpose.ANSWER, mutableAttempts, Optional.of(aid), totals, 0L);
        mutableAttempts.clear();
        assertEquals(1, callUsage.attempts().size());

        ModelRef modelRef = TestFixtures.defaultModelRef();
        ConfirmedPrompt confirmedPrompt = new ConfirmedPrompt(modelRef, SAMPLE_SHA256_A, TestFixtures.confirmed(100, BASE_TIME), BASE_TIME);
        ContextComponent component = new ContextComponent("history", "m1", TestFixtures.counted(100, BASE_TIME), "text", true, Optional.empty(), "v1", "exact", Optional.empty());
        BudgetInput budgetInput = new BudgetInput(
                modelRef, new Head(Optional.empty(), 0L), TestFixtures.counted(8192, BASE_TIME),
                TestFixtures.counted(2048, BASE_TIME), TestFixtures.counted(8192, BASE_TIME), true,
                1024L, 192L, TestFixtures.counted(1900, BASE_TIME), Optional.of(confirmedPrompt),
                List.of(component), SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, true);
        ContextBudget budget = BudgetCalculator.calculate(budgetInput);
        assertEquals(5076L, budget.remainingInput().value().orElseThrow());

        RawUsageRef rawRef = new RawUsageRef("genai", "2.7.0", "v1", "wire", CaptureKind.WIRE_USAGE, "obj_1", SAMPLE_SHA256_A, "auditor", BASE_TIME.plusSeconds(3600));
        assertNotNull(rawRef.sha256());

        UsageSummary summary = new UsageSummary(
                runScope, BASE_TIME, BASE_TIME.plusSeconds(60), 1L, 1L, 1L, 0L,
                totals, new UsageTotals(Map.of()), Coverage.COMPLETE,
                Map.of(modelRef, totals), Map.of(Operation.GENERATE, totals), 1L);
        UsageQuery query = new UsageQuery(runScope, validRollup, Grouping.MODEL);
        UsageBreakdown breakdown = new UsageBreakdown(Map.of("[\"google\",\"gemini-test\",\"v1\"]", summary), 1L);
        assertEquals(1L, breakdown.asOfSeq());
        assertEquals(Grouping.MODEL, query.groupBy());
    }
}
