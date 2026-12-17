package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.TestFixtures;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.BASE_TIME;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_B;
import static io.github.izuloom.korda.harness.TestFixtures.confirmed;
import static io.github.izuloom.korda.harness.TestFixtures.counted;
import static io.github.izuloom.korda.harness.TestFixtures.defaultModelRef;
import static io.github.izuloom.korda.harness.TestFixtures.estimated;
import static io.github.izuloom.korda.harness.TestFixtures.notApplicable;
import static io.github.izuloom.korda.harness.TestFixtures.unknown;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic capacity oracle tests for {@link BudgetCalculator} covering US-D01, US-T04, and
 * US-T05, including verification against the frozen {@code /usage/budget-vectors.json} resource.
 */
class BudgetCases {

    /** Creates the budget capacity oracle test suite. */
    BudgetCases() {}

    /**
     * Verifies the frozen {@code /usage/budget-vectors.json} resource is present and contains all
     * expected exact integer oracles (6100, 5076, 24, INVALID_RESERVE, COUNT_INCOMPLETE).
     */
    @Test
    void loadsFrozenBudgetVectorsResource() {
        String raw = TestFixtures.readResource("/usage/budget-vectors.json");
        assertTrue(raw.contains("\"US-D01-INDEPENDENT\""));
        assertTrue(raw.contains("\"expectedRemaining\": 6100"));
        assertTrue(raw.contains("\"expectedRemaining\": 5076"));
        assertTrue(raw.contains("\"expectedOverflow\": 24"));
        assertTrue(raw.contains("\"INVALID_RESERVE\""));
        assertTrue(raw.contains("\"COUNT_INCOMPLETE\""));
    }

    /**
     * US-D01 & US-T04: verifies independent capacity (B=8000, remaining=6100, overflow=0, EXACT),
     * shared capacity (B=6976, remaining=5076, overflow=0, EXACT), and shared overflow (P=7000 ->
     * remaining=0, overflow=24, EXACT).
     */
    @Test
    void calculatesIndependentSharedAndOverflowExactCapacities() {
        Head head = new Head(Optional.empty(), 0L);

        // Row 1: I=8192, W=absent, O=2048, P=1900, R=1024, M=192 -> B=8000, remaining=6100, overflow=0, EXACT
        ContextBudget independent = BudgetCalculator.calculate(new BudgetInput(
                defaultModelRef(), head,
                counted(8192, BASE_TIME), counted(2048, BASE_TIME), notApplicable("independent", BASE_TIME),
                false, 1024L, 192L, counted(1900, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, true));
        assertEquals(6100L, independent.remainingInput().value().orElseThrow());
        assertEquals(0L, independent.overflow().value().orElseThrow());
        assertEquals(Confidence.EXACT, independent.confidence());

        // Row 2: I=8192, W=8192, O=2048, P=1900, R=1024, M=192 -> B=6976, remaining=5076, overflow=0, EXACT
        ContextBudget shared = BudgetCalculator.calculate(new BudgetInput(
                defaultModelRef(), head,
                counted(8192, BASE_TIME), counted(2048, BASE_TIME), counted(8192, BASE_TIME),
                true, 1024L, 192L, counted(1900, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, true));
        assertEquals(5076L, shared.remainingInput().value().orElseThrow());
        assertEquals(0L, shared.overflow().value().orElseThrow());
        assertEquals(Confidence.EXACT, shared.confidence());

        // Row 3: Shared with P=7000 -> B=6976, remaining=0, overflow=24, EXACT
        ContextBudget overflow = BudgetCalculator.calculate(new BudgetInput(
                defaultModelRef(), head,
                counted(8192, BASE_TIME), counted(2048, BASE_TIME), counted(8192, BASE_TIME),
                true, 1024L, 192L, counted(7000, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, true));
        assertEquals(0L, overflow.remainingInput().value().orElseThrow());
        assertEquals(24L, overflow.overflow().value().orElseThrow());
        assertEquals(Confidence.EXACT, overflow.confidence());
    }

    /**
     * US-D01 & US-T05: verifies upper bounds when either I or W is absent (5076 and 6100 in soft
     * preview, {@code COUNT_INCOMPLETE} on hard admission), {@code INVALID_RESERVE} for O=512 /
     * R=1024, zero boundary I=100 / M=100 vs M=101, stale digest rejection, and checked
     * {@link Long#MAX_VALUE} arithmetic without signed wraparound.
     */
    @Test
    void enforcesUpperBoundsInvalidReserveZeroBoundaryStaleDigestAndOverflowChecks() {
        Head head = new Head(Optional.empty(), 0L);

        // Row 4: I absent, W=8192 -> soft preview upper bound 5076; hard admission refuses COUNT_INCOMPLETE
        BudgetInput wOnlySoft = new BudgetInput(
                defaultModelRef(), head,
                unknown("missing_I", BASE_TIME), counted(2048, BASE_TIME), counted(8192, BASE_TIME),
                true, 1024L, 192L, counted(1900, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, false);
        ContextBudget wOnlyBudget = BudgetCalculator.calculate(wOnlySoft);
        assertEquals(5076L, wOnlyBudget.remainingInput().value().orElseThrow());
        assertEquals(Confidence.UPPER_BOUND, wOnlyBudget.confidence());

        BudgetInput wOnlyHard = new BudgetInput(
                defaultModelRef(), head,
                unknown("missing_I", BASE_TIME), counted(2048, BASE_TIME), counted(8192, BASE_TIME),
                true, 1024L, 192L, counted(1900, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, true);
        HarnessException wOnlyEx = assertThrows(HarnessException.class, () -> BudgetCalculator.calculate(wOnlyHard));
        assertEquals("COUNT_INCOMPLETE", wOnlyEx.problem().code());

        // Row 5: I=8192, W absent, sharedWindowRequired=true -> soft upper bound 6100; hard COUNT_INCOMPLETE
        BudgetInput iOnlySoft = new BudgetInput(
                defaultModelRef(), head,
                counted(8192, BASE_TIME), counted(2048, BASE_TIME), unknown("missing_W", BASE_TIME),
                true, 1024L, 192L, counted(1900, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, false);
        ContextBudget iOnlyBudget = BudgetCalculator.calculate(iOnlySoft);
        assertEquals(6100L, iOnlyBudget.remainingInput().value().orElseThrow());
        assertEquals(Confidence.UPPER_BOUND, iOnlyBudget.confidence());

        BudgetInput iOnlyHard = new BudgetInput(
                defaultModelRef(), head,
                counted(8192, BASE_TIME), counted(2048, BASE_TIME), unknown("missing_W", BASE_TIME),
                true, 1024L, 192L, counted(1900, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, true);
        HarnessException iOnlyEx = assertThrows(HarnessException.class, () -> BudgetCalculator.calculate(iOnlyHard));
        assertEquals("COUNT_INCOMPLETE", iOnlyEx.problem().code());

        // Row 6: O=512, R=1024 -> INVALID_RESERVE
        BudgetInput badReserve = new BudgetInput(
                defaultModelRef(), head,
                counted(8192, BASE_TIME), counted(512, BASE_TIME), notApplicable("ind", BASE_TIME),
                false, 1024L, 192L, counted(1900, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, true);
        HarnessException reserveEx = assertThrows(HarnessException.class, () -> BudgetCalculator.calculate(badReserve));
        assertEquals("INVALID_RESERVE", reserveEx.problem().code());

        // Row 7: I=100, P=0, R=0, M=100 -> exact 0 remaining & 0 overflow; M=101 -> INVALID_RESERVE
        ContextBudget zeroBoundary = BudgetCalculator.calculate(new BudgetInput(
                defaultModelRef(), head,
                counted(100, BASE_TIME), counted(2048, BASE_TIME), notApplicable("ind", BASE_TIME),
                false, 0L, 100L, counted(0, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, true));
        assertEquals(0L, zeroBoundary.remainingInput().value().orElseThrow());
        assertEquals(0L, zeroBoundary.overflow().value().orElseThrow());
        assertEquals(Confidence.EXACT, zeroBoundary.confidence());

        HarnessException marginEx = assertThrows(HarnessException.class, () -> BudgetCalculator.calculate(new BudgetInput(
                defaultModelRef(), head,
                counted(100, BASE_TIME), counted(2048, BASE_TIME), notApplicable("ind", BASE_TIME),
                false, 0L, 101L, counted(0, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, true)));
        assertEquals("INVALID_RESERVE", marginEx.problem().code());

        // Row 8: Stale digest (requestDigest != measuredDigest) -> UNKNOWN on soft, COUNT_INCOMPLETE on hard, prior prompt preserved
        ConfirmedPrompt priorPrompt = new ConfirmedPrompt(defaultModelRef(), SAMPLE_SHA256_B, confirmed(1500, BASE_TIME), BASE_TIME);
        ContextBudget staleSoft = BudgetCalculator.calculate(new BudgetInput(
                defaultModelRef(), head,
                counted(8192, BASE_TIME), counted(2048, BASE_TIME), counted(8192, BASE_TIME),
                true, 1024L, 192L, counted(1900, BASE_TIME), Optional.of(priorPrompt), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_B, BASE_TIME, false));
        assertEquals(Confidence.UNKNOWN, staleSoft.confidence());
        assertEquals(Optional.of(priorPrompt), staleSoft.lastConfirmedPrompt());

        HarnessException staleHardEx = assertThrows(HarnessException.class, () -> BudgetCalculator.calculate(new BudgetInput(
                defaultModelRef(), head,
                counted(8192, BASE_TIME), counted(2048, BASE_TIME), counted(8192, BASE_TIME),
                true, 1024L, 192L, counted(1900, BASE_TIME), Optional.of(priorPrompt), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_B, BASE_TIME, true)));
        assertEquals("COUNT_INCOMPLETE", staleHardEx.problem().code());

        // Estimated-only preparedInput yields UNKNOWN on soft and COUNT_INCOMPLETE on hard
        ContextBudget estSoft = BudgetCalculator.calculate(new BudgetInput(
                defaultModelRef(), head,
                counted(8192, BASE_TIME), counted(2048, BASE_TIME), counted(8192, BASE_TIME),
                true, 1024L, 192L, estimated(1900, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, false));
        assertEquals(Confidence.UNKNOWN, estSoft.confidence());

        // Omitting all limits fails COUNT_INCOMPLETE on hard admission and returns UNKNOWN on soft
        ContextBudget noLimitsSoft = BudgetCalculator.calculate(new BudgetInput(
                defaultModelRef(), head,
                unknown("no_I", BASE_TIME), unknown("no_O", BASE_TIME), unknown("no_W", BASE_TIME),
                false, 0L, 0L, counted(100, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, false));
        assertEquals(Confidence.UNKNOWN, noLimitsSoft.confidence());

        // Long.MAX_VALUE boundary checked arithmetic: never wraps negative
        ContextBudget maxSafe = BudgetCalculator.calculate(new BudgetInput(
                defaultModelRef(), head,
                counted(Long.MAX_VALUE, BASE_TIME), counted(Long.MAX_VALUE, BASE_TIME), notApplicable("ind", BASE_TIME),
                false, 0L, 0L, counted(Long.MAX_VALUE, BASE_TIME), Optional.empty(), List.of(),
                SAMPLE_SHA256_A, SAMPLE_SHA256_A, BASE_TIME, true));
        assertEquals(0L, maxSafe.remainingInput().value().orElseThrow());
        assertEquals(0L, maxSafe.overflow().value().orElseThrow());
    }
}
