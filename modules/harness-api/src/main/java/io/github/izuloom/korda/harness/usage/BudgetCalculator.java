package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.usage.BudgetEngine;

/**
 * Pure request-scoped context admission calculator.
 *
 * <p>Performs checked 64-bit arithmetic with no I/O and no mutation of session usage. Preserves
 * {@link Confidence#UPPER_BOUND} and {@link Confidence#UNKNOWN} states for soft previews and
 * rejects invalid reservations, missing required bounds on hard limits, and arithmetic overflow.</p>
 */
public final class BudgetCalculator {
    /** Prevents instantiation of this static utility class. */
    private BudgetCalculator() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Evaluates available input capacity and overflow for a pinned request snapshot.
     *
     * @param input the pure capacity input specification
     * @return the calculated {@link ContextBudget} with explicit confidence
     * @throws NullPointerException if {@code input} is null
     * @throws io.github.izuloom.korda.harness.HarnessException if reservation constraints fail
     *     ({@code INVALID_RESERVE}), required measurements or limits are absent under a hard limit
     *     ({@code COUNT_INCOMPLETE}), or checked arithmetic overflows ({@code ARITHMETIC_OVERFLOW})
     */
    public static ContextBudget calculate(BudgetInput input) {
        return BudgetEngine.calculate(input);
    }
}
