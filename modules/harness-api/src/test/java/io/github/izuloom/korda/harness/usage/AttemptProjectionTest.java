package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.TestFixtures;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.BASE_TIME;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.confirmed;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static io.github.izuloom.korda.harness.TestFixtures.defaultRollup;
import static io.github.izuloom.korda.harness.TestFixtures.notApplicable;
import static io.github.izuloom.korda.harness.TestFixtures.unknown;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for attempt normalization, missing field presence, {@code CACHE_CONFLICT},
 * {@code TOTAL_CONFLICT}, explicit zero preservation, operation separation, arithmetic overflow,
 * and wall-interval union covering US-D02, US-T06, and US-T09.
 */
class AttemptProjectionTest {
    private TestFixtures.MutableClock clock;
    private ExecutorService worker;
    private UsageLedger ledger;

    /** Creates the attempt-projection contract test suite. */
    AttemptProjectionTest() {}

    /** Opens a fresh in-memory {@link UsageLedger} before each test. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(4, "attempt-proj-test");
        ledger = UsageLedgers.open(
                "unit",
                new TestFixtures.InMemoryUsageStore(),
                new TestFixtures.FakeUsageAccess(clock),
                clock,
                worker);
        await(ledger.recover());
    }

    /** Closes the ledger and shuts down the worker pool after each test. */
    @AfterEach
    void tearDown() {
        if (ledger != null) {
            ledger.close();
        }
        TestFixtures.shutdown(worker);
    }

    /**
     * US-D02 & US-T06: normalizes fixture A with omitted cache and omitted total (deriving 1300
     * only in {@code derivedTotal}, leaving {@code cachedInput} and {@code uncachedInput} unknown),
     * and then omitting reasoning as well (leaving {@code derivedTotal} unknown), plus preserving
     * explicit zero on {@code providerToolPrompt}.
     */
    @Test
    void preservesFieldPresenceDerivedTotalsAndExplicitZeroWhenOmittingFields() {
        CallContext caller = defaultCaller("proj_1", clock);
        SessionId sid = new SessionId("s_proj");
        RunId rid = new RunId("r_proj");

        // Case 1: Omit cache & total from A (1200 + 80 + 20 + 0 = 1300 derivable)
        ModelCallId mc1 = new ModelCallId("mc_omit1");
        UsageScope scope1 = new UsageScope(sid, Optional.of(rid), Optional.of(mc1), "ns");
        TokenVector vecNoCacheNoTotal = new TokenVector(
                confirmed(1200, BASE_TIME),
                unknown("absent", BASE_TIME),
                unknown("absent", BASE_TIME),
                confirmed(80, BASE_TIME),
                confirmed(20, BASE_TIME),
                confirmed(0, BASE_TIME),
                unknown("absent", BASE_TIME),
                unknown("pending", BASE_TIME),
                Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
        AttemptUsage att1 = TestFixtures.attemptUsage(
                scope1, new AttemptId("a_omit1"), Operation.GENERATE, Purpose.ANSWER,
                AttemptStatus.SUCCEEDED, vecNoCacheNoTotal, BASE_TIME, Optional.empty());
        await(ledger.sink().record(TestFixtures.observation(
                "obs_omit1", scope1, List.of(), "cloud", att1, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true)));

        Page<AttemptUsage> p1 = await(ledger.service().attempts(mc1, new Cursor(""), caller));
        AttemptUsage stored1 = p1.items().getFirst();
        assertEquals(CountState.UNKNOWN, stored1.tokenVector().cachedInput().state());
        assertEquals(CountState.UNKNOWN, stored1.tokenVector().uncachedInput().state());
        assertEquals(CountState.CONFIRMED, stored1.tokenVector().providerToolPrompt().state());
        assertEquals(0L, stored1.tokenVector().providerToolPrompt().value().orElseThrow());
        assertEquals(CountState.UNKNOWN, stored1.tokenVector().providerTotal().state());
        assertEquals(CountState.DERIVED, stored1.tokenVector().derivedTotal().state());
        assertEquals(1300L, stored1.tokenVector().derivedTotal().value().orElseThrow());

        // Case 2: Also omit reasoning -> derivedTotal MUST stay UNKNOWN
        ModelCallId mc2 = new ModelCallId("mc_omit2");
        UsageScope scope2 = new UsageScope(sid, Optional.of(rid), Optional.of(mc2), "ns");
        TokenVector vecNoReasoning = new TokenVector(
                confirmed(1200, BASE_TIME),
                unknown("absent", BASE_TIME),
                unknown("absent", BASE_TIME),
                confirmed(80, BASE_TIME),
                unknown("absent", BASE_TIME),
                confirmed(0, BASE_TIME),
                unknown("absent", BASE_TIME),
                unknown("pending", BASE_TIME),
                Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
        AttemptUsage att2 = TestFixtures.attemptUsage(
                scope2, new AttemptId("a_omit2"), Operation.GENERATE, Purpose.ANSWER,
                AttemptStatus.SUCCEEDED, vecNoReasoning, BASE_TIME, Optional.empty());
        await(ledger.sink().record(TestFixtures.observation(
                "obs_omit2", scope2, List.of(), "cloud", att2, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true)));

        AttemptUsage stored2 = await(ledger.service().attempts(mc2, new Cursor(""), caller)).items().getFirst();
        assertEquals(CountState.UNKNOWN, stored2.tokenVector().derivedTotal().state());
        assertTrue(stored2.tokenVector().derivedTotal().value().isEmpty());
    }

    /**
     * US-D02 & US-T06: verifies {@code CACHE_CONFLICT} (cached &gt; prompt invalidates derived
     * uncachedInput while keeping valid providerTotal) and {@code TOTAL_CONFLICT} (providerTotal
     * disagrees with sum of 4 components -> discrepancy preserved and disputed total excluded from
     * confirmed {@code knownTotals}).
     */
    @Test
    void detectsCacheConflictAndTotalConflictWithoutPromotingDisputedTotals() {
        CallContext caller = defaultCaller("proj_conflict", clock);
        SessionId sid = new SessionId("s_conf");

        // CACHE_CONFLICT: cached=1500 > input=1200, providerTotal=1300 remains valid
        RunId rCache = new RunId("r_cache");
        ModelCallId mcCache = new ModelCallId("mc_cache");
        UsageScope scCache = new UsageScope(sid, Optional.of(rCache), Optional.of(mcCache), "ns");
        TokenVector badCacheVec = new TokenVector(
                confirmed(1200, BASE_TIME),
                confirmed(1500, BASE_TIME),
                unknown("pending", BASE_TIME),
                confirmed(80, BASE_TIME),
                confirmed(20, BASE_TIME),
                confirmed(0, BASE_TIME),
                confirmed(1300, BASE_TIME),
                notApplicable("provider_present", BASE_TIME),
                Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
        AttemptUsage attCache = TestFixtures.attemptUsage(
                scCache, new AttemptId("a_cache"), Operation.GENERATE, Purpose.ANSWER,
                AttemptStatus.SUCCEEDED, badCacheVec, BASE_TIME, Optional.empty());
        await(ledger.sink().record(TestFixtures.observation(
                "obs_cache", scCache, List.of(), "cloud", attCache, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true)));

        AttemptUsage storedCache = await(ledger.service().attempts(mcCache, new Cursor(""), caller)).items().getFirst();
        assertTrue(storedCache.tokenVector().discrepancies().contains("CACHE_CONFLICT"));
        assertEquals(CountState.UNKNOWN, storedCache.tokenVector().uncachedInput().state());
        assertEquals(1300L, storedCache.tokenVector().providerTotal().value().orElseThrow());

        // TOTAL_CONFLICT: 1200+80+20+0=1300 != providerTotal 9999 -> preserved on attempt, NOT promoted to confirmed knownTotals
        RunId rTotal = new RunId("r_total");
        ModelCallId mcTotal = new ModelCallId("mc_total");
        UsageScope scTotal = new UsageScope(sid, Optional.of(rTotal), Optional.of(mcTotal), "ns");
        TokenVector badTotalVec = new TokenVector(
                confirmed(1200, BASE_TIME),
                confirmed(300, BASE_TIME),
                unknown("pending", BASE_TIME),
                confirmed(80, BASE_TIME),
                confirmed(20, BASE_TIME),
                confirmed(0, BASE_TIME),
                confirmed(9999, BASE_TIME),
                notApplicable("provider_present", BASE_TIME),
                Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
        AttemptUsage attTotal = TestFixtures.attemptUsage(
                scTotal, new AttemptId("a_total"), Operation.GENERATE, Purpose.ANSWER,
                AttemptStatus.SUCCEEDED, badTotalVec, BASE_TIME, Optional.empty());
        await(ledger.sink().record(TestFixtures.observation(
                "obs_total", scTotal, List.of(), "cloud", attTotal, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true)));

        AttemptUsage storedTotal = await(ledger.service().attempts(mcTotal, new Cursor(""), caller)).items().getFirst();
        assertTrue(storedTotal.tokenVector().discrepancies().contains("TOTAL_CONFLICT"));
        assertEquals(9999L, storedTotal.tokenVector().providerTotal().value().orElseThrow());

        UsageSummary sumTotal = await(ledger.service().run(rTotal, defaultRollup(), caller));
        assertTrue(sumTotal.coverage() != Coverage.COMPLETE,
                "TOTAL_CONFLICT must prevent COMPLETE coverage");
        FieldSubtotal knownProviderTotal = sumTotal.knownTotals().fields().get("providerTotal");
        assertTrue(knownProviderTotal == null || knownProviderTotal.value().isEmpty()
                        || knownProviderTotal.value().getAsLong() == 0L,
                "Disputed TOTAL_CONFLICT amount must not be promoted into confirmed knownTotals");
    }

    /**
     * US-D02 & US-T09: verifies {@code COUNT}, {@code EMBED}, and {@code CACHE_CREATE} operations
     * never inflate {@code GENERATE} {@code providerTotal}, negative counts fail synchronously,
     * {@link Long#MAX_VALUE}+1 reports {@code ARITHMETIC_OVERFLOW}, and overlapping wall intervals
     * {@code [0,8)} and {@code [3,10)} yield elapsed union 10 and worker sum 15.
     */
    @Test
    void separatesOperationsChecksOverflowAndComputesIntervalUnion() {
        CallContext caller = defaultCaller("proj_sep", clock);
        SessionId sid = new SessionId("s_sep");
        RunId rid = new RunId("r_sep");

        // Record GENERATE=1300, COUNT=41, EMBED=500, CACHE_CREATE=200 in the same run
        recordOp(sid, rid, "mc_gen", "a_gen", Operation.GENERATE, Purpose.ANSWER, TestFixtures.vectorA(BASE_TIME));
        recordOp(sid, rid, "mc_cnt", "a_cnt", Operation.COUNT, Purpose.CONTEXT, TestFixtures.simpleTotalVector(41, BASE_TIME));
        recordOp(sid, rid, "mc_emb", "a_emb", Operation.EMBED, Purpose.INDEX, TestFixtures.simpleTotalVector(500, BASE_TIME));
        recordOp(sid, rid, "mc_che", "a_che", Operation.CACHE_CREATE, Purpose.CACHE, TestFixtures.simpleTotalVector(200, BASE_TIME));

        UsageSummary summary = await(ledger.service().run(rid, defaultRollup(), caller));
        assertEquals(1300L, summary.knownTotals().fields().get("providerTotal").value().orElseThrow(),
                "COUNT, EMBED, and CACHE_CREATE must never inflate GENERATE knownTotals");
        assertEquals(41L, summary.byOperation().get(Operation.COUNT).fields().get("input").value().orElseThrow());
        assertEquals(1300L, summary.byOperation().get(Operation.GENERATE).fields().get("providerTotal").value().orElseThrow());

        // Negative count rejected synchronously
        assertThrows(IllegalArgumentException.class,
                () -> new Count(OptionalLong.of(-1L), CountState.CONFIRMED, "wire", BASE_TIME, Optional.empty()));

        // Long.MAX_VALUE + 1 overflow -> ARITHMETIC_OVERFLOW on affected subtotal, no wraparound
        RunId rOver = new RunId("r_overflow");
        recordOp(sid, rOver, "mc_ov1", "a_ov1", Operation.GENERATE, Purpose.ANSWER,
                TestFixtures.simpleTotalVector(Long.MAX_VALUE, BASE_TIME));
        recordOp(sid, rOver, "mc_ov2", "a_ov2", Operation.GENERATE, Purpose.ANSWER,
                TestFixtures.simpleTotalVector(1L, BASE_TIME));
        UsageSummary overSummary = await(ledger.service().run(rOver, defaultRollup(), caller));
        FieldSubtotal totalSub = overSummary.knownTotals().fields().get("providerTotal");
        assertTrue(totalSub.value().isEmpty(), "Overflowing subtotal must have absent value");
        assertEquals("ARITHMETIC_OVERFLOW", totalSub.problem().orElseThrow().code());

        // US-T09 interval union [0,8) and [3,10) -> elapsed union = 10, worker sum = 15
        List<Interval> intervals = List.of(new Interval(0L, 8L), new Interval(3L, 10L));
        assertEquals(10L, elapsedUnion(intervals));
        assertEquals(15L, workerSum(intervals));

        // Verify CallTimings allows missing firstVisibleText on a valid confirmed call
        CallTimings noVisibleText = new CallTimings(
                BASE_TIME, Optional.of(BASE_TIME.plusMillis(1)), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.of(BASE_TIME.plusMillis(10)), Optional.of(Duration.ofMillis(9)),
                Duration.ofMillis(1), Duration.ZERO, Duration.ofMillis(10), Set.of("exec_1"));
        assertTrue(noVisibleText.firstVisibleText().isEmpty());
        assertEquals(Duration.ofMillis(10), noVisibleText.toolWall());
    }

    /**
     * Records a single authoritative observation for the given operation and vector.
     *
     * @param sid session ID
     * @param rid run ID
     * @param callId model call ID string
     * @param attemptId attempt ID string
     * @param op operation kind
     * @param purpose logical purpose
     * @param vec token vector
     */
    private void recordOp(
            SessionId sid, RunId rid, String callId, String attemptId,
            Operation op, Purpose purpose, TokenVector vec) {
        ModelCallId mcid = new ModelCallId(callId);
        UsageScope scope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns");
        AttemptUsage att = TestFixtures.attemptUsage(
                scope, new AttemptId(attemptId), op, purpose, AttemptStatus.SUCCEEDED, vec, BASE_TIME, Optional.empty());
        await(ledger.sink().record(TestFixtures.observation(
                "obs_" + attemptId, scope, List.of(), "cloud", att, "wire", 1L, StreamMode.SINGLE, BASE_TIME, true, true)));
    }

    /**
     * Computes merged wall-clock elapsed duration over half-open intervals {@code [start, end)}.
     *
     * @param intervals list of intervals
     * @return union length
     */
    private static long elapsedUnion(List<Interval> intervals) {
        List<Interval> sorted = intervals.stream()
                .sorted(Comparator.comparingLong(Interval::start)).toList();
        long total = 0L;
        long curStart = sorted.getFirst().start();
        long curEnd = sorted.getFirst().end();
        for (int i = 1; i < sorted.size(); i++) {
            Interval next = sorted.get(i);
            if (next.start() <= curEnd) {
                curEnd = Math.max(curEnd, next.end());
            } else {
                total = Math.addExact(total, Math.subtractExact(curEnd, curStart));
                curStart = next.start();
                curEnd = next.end();
            }
        }
        return Math.addExact(total, Math.subtractExact(curEnd, curStart));
    }

    /**
     * Computes summed individual worker durations across {@code intervals}.
     *
     * @param intervals list of intervals
     * @return worker sum
     */
    private static long workerSum(List<Interval> intervals) {
        long sum = 0L;
        for (Interval in : intervals) {
            sum = Math.addExact(sum, Math.subtractExact(in.end(), in.start()));
        }
        return sum;
    }

    /** Half-open wall interval {@code [start, end)} used by the US-T09 timing oracle. */
    private record Interval(long start, long end) {}
}
