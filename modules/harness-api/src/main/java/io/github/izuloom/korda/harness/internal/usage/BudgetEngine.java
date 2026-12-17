package io.github.izuloom.korda.harness.internal.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.usage.BudgetInput;
import io.github.izuloom.korda.harness.usage.Confidence;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Pure request-scoped context capacity calculation engine backing {@link io.github.izuloom.korda.harness.usage.BudgetCalculator}.
 *
 * <p>Implements USG-01 admission arithmetic using checked signed 64-bit math with no I/O and no
 * dependency on historical session consumption.</p>
 */
public final class BudgetEngine {
    private static final String SOURCE_CALCULATOR = "budget_calculator";
    private static final String SOURCE_UPPER_BOUND = "UPPER_BOUND";
    private static final String SOURCE_LOWER_BOUND = "LOWER_BOUND";

    /** Prevents instantiation of this static utility class. */
    private BudgetEngine() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Calculates the {@link ContextBudget} for a pure {@link BudgetInput}.
     *
     * @param input non-null capacity input specification
     * @return calculated {@link ContextBudget}
     */
    public static ContextBudget calculate(BudgetInput input) {
        Validation.requireNonNull(input, "input");

        long r = input.reservedOutput();
        long m = input.safetyMargin();
        if (r < 0L || m < 0L) {
            throw UsageProblems.exception("INVALID_RESERVE", "Reserved output and safety margin must be nonnegative");
        }

        if (isOfficialLimit(input.outputLimit())) {
            long outputLimit = input.outputLimit().value().getAsLong();
            if (r > outputLimit) {
                throw UsageProblems.exception("INVALID_RESERVE", "Reserved output exceeds documented output limit");
            }
        }

        Instant snapshotTime = input.snapshotTime();
        boolean digestMatches = input.requestDigest().equals(input.measuredDigest());
        boolean exactPrepared = digestMatches && isExactPreparedInput(input.preparedInput());

        if (!exactPrepared) {
            String reason = !digestMatches ? "stale_measured_digest" : "inexact_prepared_input";
            if (input.hardLimit()) {
                throw UsageProblems.exception(
                        "COUNT_INCOMPLETE",
                        !digestMatches
                                ? "Measured digest does not match request digest"
                                : "Prepared input count is not officially measured");
            }
            return unknownBudget(input, reason);
        }

        boolean hasInputLimit = isOfficialLimit(input.inputLimit());
        boolean hasCombinedLimit = isOfficialLimit(input.combinedLimit());

        long cap;
        Confidence confidence;

        if (hasInputLimit && hasCombinedLimit) {
            long i = input.inputLimit().value().getAsLong();
            long w = input.combinedLimit().value().getAsLong();
            checkAddOverflow(r, m);
            long shared = subtractChecked(w, r);
            cap = Math.min(i, shared);
            confidence = Confidence.EXACT;
        } else if (hasInputLimit) {
            long i = input.inputLimit().value().getAsLong();
            if (input.sharedWindowRequired()) {
                if (input.hardLimit()) {
                    throw UsageProblems.exception(
                            "COUNT_INCOMPLETE",
                            "Combined window limit is required for hard admission");
                }
                cap = i;
                confidence = Confidence.UPPER_BOUND;
            } else {
                cap = i;
                confidence = Confidence.EXACT;
            }
        } else if (hasCombinedLimit) {
            if (input.hardLimit()) {
                throw UsageProblems.exception(
                        "COUNT_INCOMPLETE",
                        "Documented input limit is required for hard admission");
            }
            long w = input.combinedLimit().value().getAsLong();
            checkAddOverflow(r, m);
            cap = subtractChecked(w, r);
            confidence = Confidence.UPPER_BOUND;
        } else {
            if (input.hardLimit()) {
                throw UsageProblems.exception(
                        "COUNT_INCOMPLETE",
                        "Model capacity limits are unknown");
            }
            return unknownBudget(input, "missing_capacity_limits");
        }

        long availableBudget = subtractChecked(cap, m);
        if (availableBudget < 0L) {
            throw UsageProblems.exception(
                    "INVALID_RESERVE",
                    "Available input capacity after reserve and safety margin is negative");
        }

        long prepared = input.preparedInput().value().getAsLong();
        long remainingVal;
        long overflowVal;
        if (prepared > availableBudget) {
            remainingVal = 0L;
            overflowVal = subtractChecked(prepared, availableBudget);
        } else {
            remainingVal = subtractChecked(availableBudget, prepared);
            overflowVal = 0L;
        }

        String remainingSource = (confidence == Confidence.UPPER_BOUND) ? SOURCE_UPPER_BOUND : SOURCE_CALCULATOR;
        String overflowSource = (confidence == Confidence.UPPER_BOUND) ? SOURCE_LOWER_BOUND : SOURCE_CALCULATOR;

        Count remainingCount = new Count(
                OptionalLong.of(remainingVal),
                CountState.DERIVED,
                remainingSource,
                snapshotTime,
                Optional.empty());
        Count overflowCount = new Count(
                OptionalLong.of(overflowVal),
                CountState.DERIVED,
                overflowSource,
                snapshotTime,
                Optional.empty());

        return new ContextBudget(
                input.modelRef(),
                input.branchHead(),
                input.inputLimit(),
                input.outputLimit(),
                input.combinedLimit(),
                r,
                m,
                input.preparedInput(),
                input.lastConfirmedPrompt(),
                remainingCount,
                overflowCount,
                input.components(),
                input.requestDigest(),
                snapshotTime,
                confidence);
    }

    /**
     * Computes a display-only utilization ratio {@code numerator / denominator} with scale 6 and
     * {@link RoundingMode#HALF_EVEN}, returning empty when the denominator is absent or zero.
     *
     * @param numerator count in the numerator
     * @param denominator count in the denominator
     * @return optional display ratio, never used for admission decisions
     */
    public static Optional<BigDecimal> displayRatio(Count numerator, Count denominator) {
        Validation.requireNonNull(numerator, "numerator");
        Validation.requireNonNull(denominator, "denominator");
        if (numerator.value().isEmpty() || denominator.value().isEmpty()) {
            return Optional.empty();
        }
        long den = denominator.value().getAsLong();
        if (den <= 0L) {
            return Optional.empty();
        }
        long num = numerator.value().getAsLong();
        return Optional.of(BigDecimal.valueOf(num)
                .divide(BigDecimal.valueOf(den), 6, RoundingMode.HALF_EVEN));
    }

    /**
     * Determines whether {@code count} carries an official documented limit value.
     *
     * @param count limit count to inspect
     * @return {@code true} if present and official (not estimated)
     */
    private static boolean isOfficialLimit(Count count) {
        return count.value().isPresent()
                && (count.state() == CountState.CONFIRMED
                        || count.state() == CountState.COUNTED
                        || count.state() == CountState.DERIVED);
    }

    /**
     * Determines whether {@code count} is an exact officially measured prepared input.
     *
     * @param count prepared input count
     * @return {@code true} if present with state {@code COUNTED} or {@code CONFIRMED}
     */
    private static boolean isExactPreparedInput(Count count) {
        return count.value().isPresent()
                && (count.state() == CountState.COUNTED || count.state() == CountState.CONFIRMED);
    }

    /**
     * Builds an indeterminate {@link ContextBudget} with {@link Confidence#UNKNOWN}.
     *
     * @param input original budget input
     * @param reason non-blank diagnostic reason
     * @return budget with unknown remaining and overflow counts
     */
    private static ContextBudget unknownBudget(BudgetInput input, String reason) {
        Instant snapshotTime = input.snapshotTime();
        Count unknown = new Count(
                OptionalLong.empty(),
                CountState.UNKNOWN,
                SOURCE_CALCULATOR,
                snapshotTime,
                Optional.of(reason));
        return new ContextBudget(
                input.modelRef(),
                input.branchHead(),
                input.inputLimit(),
                input.outputLimit(),
                input.combinedLimit(),
                input.reservedOutput(),
                input.safetyMargin(),
                input.preparedInput(),
                input.lastConfirmedPrompt(),
                unknown,
                unknown,
                input.components(),
                input.requestDigest(),
                snapshotTime,
                Confidence.UNKNOWN);
    }

    /**
     * Performs checked subtraction, translating overflow into {@code ARITHMETIC_OVERFLOW}.
     *
     * @param left minuend
     * @param right subtrahend
     * @return exact difference
     */
    private static long subtractChecked(long left, long right) {
        try {
            return Math.subtractExact(left, right);
        } catch (ArithmeticException e) {
            throw UsageProblems.exception("ARITHMETIC_OVERFLOW", "Checked 64-bit subtraction overflowed");
        }
    }

    /**
     * Verifies that {@code left + right} does not overflow signed 64-bit arithmetic.
     *
     * @param left first addend
     * @param right second addend
     */
    private static void checkAddOverflow(long left, long right) {
        try {
            Math.addExact(left, right);
        } catch (ArithmeticException e) {
            throw UsageProblems.exception("ARITHMETIC_OVERFLOW", "Checked 64-bit addition overflowed");
        }
    }
}
