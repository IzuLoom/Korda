package io.github.izuloom.korda.harness.internal.usage;

import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.Operation;
import io.github.izuloom.korda.harness.usage.TokenVector;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeSet;

/**
 * Normalization, discrepancy detection, delta accumulation, and revision-delta utilities for
 * {@link TokenVector} and {@link AttemptUsage}.
 */
public final class AttemptProjection {
    /** Discrepancy code indicating {@code cachedInput > input}. */
    public static final String CACHE_CONFLICT = "CACHE_CONFLICT";

    /** Discrepancy code indicating {@code providerTotal} disagrees with the four known generation summands. */
    public static final String TOTAL_CONFLICT = "TOTAL_CONFLICT";

    /** Discrepancy code indicating checked 64-bit arithmetic overflow during normalization. */
    public static final String ARITHMETIC_OVERFLOW = "ARITHMETIC_OVERFLOW";

    /** Discrepancy code indicating a conflicting secondary or terminal report. */
    public static final String TERMINAL_CONFLICT = "TERMINAL_CONFLICT";

    /** Ordered list of all scalar {@link TokenVector} field names used in subtotals and deltas. */
    public static final List<String> SCALAR_FIELDS = List.of(
            "input",
            "cachedInput",
            "uncachedInput",
            "candidateOutput",
            "reasoning",
            "providerToolPrompt",
            "providerTotal",
            "derivedTotal");

    private static final String SOURCE_NORMALIZER = "normalizer";
    private static final String SOURCE_DELTA_SUM = "delta_reducer";

    /** Prevents instantiation of this static utility class. */
    private AttemptProjection() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Normalizes a {@link TokenVector} according to USG-01 rules for {@code operation}.
     *
     * <p>Derives {@code uncachedInput} only when both {@code input} and {@code cachedInput} are
     * present with {@code 0 <= cachedInput <= input}, marking {@code CACHE_CONFLICT} otherwise.
     * For {@link Operation#GENERATE}, verifies the four primary summands against
     * {@code providerTotal}, marking {@code TOTAL_CONFLICT} on disagreement and populating
     * {@code derivedTotal} only when {@code providerTotal} is absent and all four summands exist.</p>
     *
     * @param raw the raw or pre-normalized vector
     * @param operation the operation category
     * @param asOf timestamp used for newly derived or invalidated counts
     * @return normalized {@link TokenVector} with discrepancies in stable sorted order
     */
    public static TokenVector normalize(TokenVector raw, Operation operation, Instant asOf) {
        TreeSet<String> discrepancies = new TreeSet<>(raw.discrepancies());

        Count input = raw.input();
        Count cachedInput = raw.cachedInput();
        Count uncachedInput;
        if (input.value().isPresent() && cachedInput.value().isPresent()) {
            long inVal = input.value().getAsLong();
            long cacheVal = cachedInput.value().getAsLong();
            if (cacheVal > inVal) {
                discrepancies.add(CACHE_CONFLICT);
                uncachedInput = new Count(
                        OptionalLong.empty(),
                        CountState.UNKNOWN,
                        SOURCE_NORMALIZER,
                        asOf,
                        Optional.of(CACHE_CONFLICT));
            } else {
                uncachedInput = new Count(
                        OptionalLong.of(inVal - cacheVal),
                        CountState.DERIVED,
                        SOURCE_NORMALIZER,
                        asOf,
                        Optional.empty());
            }
        } else if (input.state() == CountState.NOT_APPLICABLE && cachedInput.state() == CountState.NOT_APPLICABLE) {
            uncachedInput = (raw.uncachedInput().state() == CountState.NOT_APPLICABLE)
                    ? raw.uncachedInput()
                    : new Count(
                            OptionalLong.empty(),
                            CountState.NOT_APPLICABLE,
                            SOURCE_NORMALIZER,
                            asOf,
                            Optional.of("not_applicable"));
        } else {
            uncachedInput = (raw.uncachedInput().value().isEmpty())
                    ? raw.uncachedInput()
                    : new Count(
                            OptionalLong.empty(),
                            CountState.UNKNOWN,
                            SOURCE_NORMALIZER,
                            asOf,
                            Optional.of("missing_input_or_cache"));
        }

        Count candidateOutput = raw.candidateOutput();
        Count reasoning = raw.reasoning();
        Count providerToolPrompt = raw.providerToolPrompt();
        Count providerTotal = raw.providerTotal();
        Count derivedTotal = raw.derivedTotal();

        if (operation == Operation.GENERATE) {
            boolean allFourKnown = input.value().isPresent()
                    && candidateOutput.value().isPresent()
                    && providerToolPrompt.value().isPresent()
                    && reasoning.value().isPresent();
            if (allFourKnown) {
                try {
                    long sum = Math.addExact(
                            Math.addExact(input.value().getAsLong(), candidateOutput.value().getAsLong()),
                            Math.addExact(providerToolPrompt.value().getAsLong(), reasoning.value().getAsLong()));
                    if (providerTotal.value().isPresent()) {
                        if (providerTotal.value().getAsLong() != sum) {
                            discrepancies.add(TOTAL_CONFLICT);
                        }
                        if (derivedTotal.value().isPresent()) {
                            derivedTotal = new Count(
                                    OptionalLong.empty(),
                                    CountState.NOT_APPLICABLE,
                                    SOURCE_NORMALIZER,
                                    asOf,
                                    Optional.of("provider_total_present"));
                        }
                    } else {
                        derivedTotal = new Count(
                                OptionalLong.of(sum),
                                CountState.DERIVED,
                                SOURCE_NORMALIZER,
                                asOf,
                                Optional.empty());
                    }
                } catch (ArithmeticException e) {
                    discrepancies.add(ARITHMETIC_OVERFLOW);
                    derivedTotal = new Count(
                            OptionalLong.empty(),
                            CountState.UNKNOWN,
                            SOURCE_NORMALIZER,
                            asOf,
                            Optional.of(ARITHMETIC_OVERFLOW));
                }
            } else if (derivedTotal.value().isPresent()) {
                derivedTotal = new Count(
                        OptionalLong.empty(),
                        CountState.UNKNOWN,
                        SOURCE_NORMALIZER,
                        asOf,
                        Optional.of("missing_summand"));
            }
        }

        return new TokenVector(
                input,
                cachedInput,
                uncachedInput,
                candidateOutput,
                reasoning,
                providerToolPrompt,
                providerTotal,
                derivedTotal,
                raw.byModality(),
                raw.trafficType(),
                raw.firstHopPromptTokenCount(),
                List.copyOf(discrepancies));
    }

    /**
     * Produces a normalized {@link AttemptUsage} with updated revision, vector, coverage, and reasons.
     *
     * @param attempt input attempt usage
     * @param revision assigned ledger revision ({@code 0} provisional, {@code >= 1} definitive)
     * @param authoritative whether this projection is authoritative
     * @param extraReasons additional diagnostic reasons to preserve
     * @param asOf timestamp for derived counts
     * @return normalized immutable {@link AttemptUsage}
     */
    public static AttemptUsage normalizeAttempt(
            AttemptUsage attempt,
            long revision,
            boolean authoritative,
            List<String> extraReasons,
            Instant asOf) {
        TokenVector normalized = normalize(attempt.tokenVector(), attempt.operation(), asOf);
        TreeSet<String> allReasons = new TreeSet<>(attempt.reasons());
        allReasons.addAll(extraReasons);
        allReasons.addAll(normalized.discrepancies());
        Coverage coverage = computeAttemptCoverage(attempt.operation(), normalized, attempt.coverage(), revision, authoritative, allReasons);
        return new AttemptUsage(
                attempt.scope(),
                attempt.modelCallId(),
                attempt.attemptId(),
                attempt.providerResponseId(),
                attempt.operation(),
                attempt.purpose(),
                attempt.requestedModel(),
                attempt.resolvedModel(),
                attempt.projectRef(),
                attempt.location(),
                attempt.status(),
                normalized,
                attempt.timings(),
                attempt.rawRef(),
                revision,
                coverage,
                List.copyOf(allReasons));
    }

    /**
     * Computes coverage for a single physical attempt.
     *
     * @param operation operation category
     * @param vector normalized token vector
     * @param inputCoverage coverage asserted by the incoming observation
     * @param revision assigned revision
     * @param authoritative whether authoritative terminal evidence is present
     * @param reasons accumulated diagnostic reasons
     * @return computed {@link Coverage}
     */
    public static Coverage computeAttemptCoverage(
            Operation operation,
            TokenVector vector,
            Coverage inputCoverage,
            long revision,
            boolean authoritative,
            Iterable<String> reasons) {
        boolean hasDiscrepancy = !vector.discrepancies().isEmpty();
        boolean hasPrimary = hasPrimaryConfirmedValue(operation, vector);
        boolean hasAnyValue = hasAnyScalarValue(vector);

        if (!authoritative || revision == 0L) {
            return hasAnyValue ? Coverage.PARTIAL : Coverage.UNKNOWN;
        }
        if (hasDiscrepancy) {
            return Coverage.PARTIAL;
        }
        if (hasPrimary && inputCoverage == Coverage.COMPLETE) {
            return Coverage.COMPLETE;
        }
        if (hasPrimary || hasAnyValue) {
            return Coverage.PARTIAL;
        }
        return Coverage.UNKNOWN;
    }

    /**
     * Checks whether the vector carries an authoritative primary measurement for {@code operation}.
     *
     * @param operation operation category
     * @param vector normalized token vector
     * @return {@code true} if primary usage measurement is present and non-estimated
     */
    public static boolean hasPrimaryConfirmedValue(Operation operation, TokenVector vector) {
        return switch (operation) {
            case GENERATE -> isConfirmedOrCounted(vector.providerTotal());
            case COUNT -> isConfirmedOrCounted(vector.input());
            case EMBED, CACHE_CREATE, CACHE_DELETE, LIVE ->
                    isConfirmedOrCounted(vector.providerTotal())
                            || isConfirmedOrCounted(vector.input())
                            || isConfirmedOrCounted(vector.candidateOutput());
        };
    }

    /**
     * Checks whether {@code vector} has a disputed total conflict preventing promotion to known totals.
     *
     * @param vector normalized token vector
     * @return {@code true} if {@code TOTAL_CONFLICT} or {@code ARITHMETIC_OVERFLOW} is present
     */
    public static boolean hasDisputedTotal(TokenVector vector) {
        return vector.discrepancies().contains(TOTAL_CONFLICT)
                || vector.discrepancies().contains(ARITHMETIC_OVERFLOW);
    }

    /**
     * Checks whether any of the eight scalar fields in {@code vector} carries a numeric value.
     *
     * @param vector token vector
     * @return {@code true} if at least one scalar field has a value
     */
    public static boolean hasAnyScalarValue(TokenVector vector) {
        for (String field : SCALAR_FIELDS) {
            if (getField(vector, field).value().isPresent()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether {@code count} carries an authoritative non-estimated numeric value.
     *
     * @param count count to inspect
     * @return {@code true} if present with state {@code CONFIRMED} or {@code COUNTED}
     */
    public static boolean isConfirmedOrCounted(Count count) {
        return count.value().isPresent()
                && (count.state() == CountState.CONFIRMED || count.state() == CountState.COUNTED);
    }

    /**
     * Looks up one scalar {@link Count} by its exact {@link TokenVector} component name.
     *
     * @param vector token vector
     * @param field exact scalar component name
     * @return the corresponding {@link Count}
     */
    public static Count getField(TokenVector vector, String field) {
        return switch (field) {
            case "input" -> vector.input();
            case "cachedInput" -> vector.cachedInput();
            case "uncachedInput" -> vector.uncachedInput();
            case "candidateOutput" -> vector.candidateOutput();
            case "reasoning" -> vector.reasoning();
            case "providerToolPrompt" -> vector.providerToolPrompt();
            case "providerTotal" -> vector.providerTotal();
            case "derivedTotal" -> vector.derivedTotal();
            default -> throw new IllegalArgumentException("Unknown TokenVector field: " + field);
        };
    }

    /**
     * Adds two {@link TokenVector} chunks in {@code DELTA} stream mode using checked 64-bit arithmetic.
     *
     * <p>Per USG-01 rehearsal rules: a field inapplicable in every chunk stays {@code NOT_APPLICABLE};
     * a mixture of known and inapplicable, or any unknown chunk, yields {@code UNKNOWN} with a reason;
     * explicit zero is known and participates in checked addition.</p>
     *
     * @param accumulated current accumulated delta vector
     * @param next next contiguous delta chunk vector
     * @param asOf timestamp for combined counts
     * @return accumulated {@link TokenVector}
     */
    public static TokenVector addDeltaVectors(TokenVector accumulated, TokenVector next, Instant asOf) {
        TreeSet<String> discrepancies = new TreeSet<>(accumulated.discrepancies());
        discrepancies.addAll(next.discrepancies());

        Count input = addDeltaCount(accumulated.input(), next.input(), asOf, discrepancies);
        Count cached = addDeltaCount(accumulated.cachedInput(), next.cachedInput(), asOf, discrepancies);
        Count uncached = addDeltaCount(accumulated.uncachedInput(), next.uncachedInput(), asOf, discrepancies);
        Count candidate = addDeltaCount(accumulated.candidateOutput(), next.candidateOutput(), asOf, discrepancies);
        Count reasoning = addDeltaCount(accumulated.reasoning(), next.reasoning(), asOf, discrepancies);
        Count toolPrompt = addDeltaCount(accumulated.providerToolPrompt(), next.providerToolPrompt(), asOf, discrepancies);
        Count providerTotal = addDeltaCount(accumulated.providerTotal(), next.providerTotal(), asOf, discrepancies);
        Count derivedTotal = addDeltaCount(accumulated.derivedTotal(), next.derivedTotal(), asOf, discrepancies);

        Map<String, Map<String, Count>> mergedModality = mergeModalityDeltas(
                accumulated.byModality(), next.byModality(), asOf, discrepancies);
        Optional<String> traffic = next.trafficType().isPresent() ? next.trafficType() : accumulated.trafficType();
        OptionalLong firstHop = accumulated.firstHopPromptTokenCount().isPresent()
                ? accumulated.firstHopPromptTokenCount()
                : next.firstHopPromptTokenCount();

        return new TokenVector(
                input,
                cached,
                uncached,
                candidate,
                reasoning,
                toolPrompt,
                providerTotal,
                derivedTotal,
                mergedModality,
                traffic,
                firstHop,
                List.copyOf(discrepancies));
    }

    /**
     * Promotes counts in an accumulated delta vector to {@link CountState#CONFIRMED} where known
     * (except derived fields which normalization recomputes).
     *
     * @param vector accumulated vector
     * @param operation operation category
     * @param asOf confirmation timestamp
     * @return normalized confirmed vector
     */
    public static TokenVector finalizeDeltaVector(TokenVector vector, Operation operation, Instant asOf) {
        CountState targetState = (operation == Operation.COUNT) ? CountState.COUNTED : CountState.CONFIRMED;
        TokenVector promoted = new TokenVector(
                promoteCount(vector.input(), targetState, asOf),
                promoteCount(vector.cachedInput(), targetState, asOf),
                vector.uncachedInput(),
                promoteCount(vector.candidateOutput(), targetState, asOf),
                promoteCount(vector.reasoning(), targetState, asOf),
                promoteCount(vector.providerToolPrompt(), targetState, asOf),
                promoteCount(vector.providerTotal(), targetState, asOf),
                vector.derivedTotal(),
                vector.byModality(),
                vector.trafficType(),
                vector.firstHopPromptTokenCount(),
                vector.discrepancies());
        return normalize(promoted, operation, asOf);
    }

    /**
     * Computes signed field deltas between an older authoritative vector and a replacement vector.
     *
     * <p>A delta entry is emitted ONLY for fields known in both {@code oldVec} and {@code newVec}.
     * If any scalar field transitions between known and absent, {@link DeltaResult#coverageChanged()}
     * is {@code true} so the caller emits {@code COVERAGE_CHANGED} instead of fabricating a delta from zero.</p>
     *
     * @param oldVec prior authoritative vector
     * @param newVec replacement normalized vector
     * @return computed delta map and coverage-change flag
     */
    public static DeltaResult computeRevisionDelta(TokenVector oldVec, TokenVector newVec) {
        Map<String, Long> delta = new LinkedHashMap<>();
        boolean coverageChanged = false;
        for (String field : SCALAR_FIELDS) {
            Count oldC = getField(oldVec, field);
            Count newC = getField(newVec, field);
            boolean oldKnown = oldC.value().isPresent();
            boolean newKnown = newC.value().isPresent();
            if (oldKnown && newKnown) {
                long diff = Math.subtractExact(newC.value().getAsLong(), oldC.value().getAsLong());
                if (diff != 0L) {
                    delta.put(field, diff);
                }
            } else if (oldKnown != newKnown) {
                coverageChanged = true;
            }
        }
        return new DeltaResult(Collections.unmodifiableMap(delta), coverageChanged);
    }

    /**
     * Extracts a positive/nonnegative initial delta map for a newly confirmed vector.
     *
     * @param vector confirmed normalized vector
     * @return immutable map of known scalar fields to their values
     */
    public static Map<String, Long> initialDelta(TokenVector vector) {
        Map<String, Long> delta = new LinkedHashMap<>();
        for (String field : SCALAR_FIELDS) {
            Count c = getField(vector, field);
            if (c.value().isPresent()) {
                delta.put(field, c.value().getAsLong());
            }
        }
        return Collections.unmodifiableMap(delta);
    }

    /**
     * Checks semantic equality of two normalized {@link TokenVector} values for corroboration checks,
     * comparing numeric values, states, traffic type, first-hop count, and discrepancies while
     * ignoring transient observation timestamps and source labels.
     *
     * @param a first vector
     * @param b second vector
     * @return {@code true} if both vectors represent the same token counts
     */
    public static boolean equivalentCounts(TokenVector a, TokenVector b) {
        for (String field : SCALAR_FIELDS) {
            Count ca = getField(a, field);
            Count cb = getField(b, field);
            if (!ca.value().equals(cb.value())) {
                return false;
            }
            if (ca.value().isEmpty() && ca.state() != cb.state()) {
                return false;
            }
        }
        return a.trafficType().equals(b.trafficType())
                && a.firstHopPromptTokenCount().equals(b.firstHopPromptTokenCount());
    }

    /**
     * Adds two {@link Count} values in DELTA mode according to USG-01 chunk reduction rules.
     *
     * @param left accumulated count
     * @param right incoming chunk count
     * @param asOf timestamp
     * @param discrepancies mutable discrepancy set for overflow reporting
     * @return combined count
     */
    private static Count addDeltaCount(Count left, Count right, Instant asOf, TreeSet<String> discrepancies) {
        if (left.state() == CountState.NOT_APPLICABLE && right.state() == CountState.NOT_APPLICABLE) {
            return left;
        }
        if (left.value().isPresent() && right.value().isPresent()) {
            try {
                long sum = Math.addExact(left.value().getAsLong(), right.value().getAsLong());
                CountState state = (left.state() == CountState.ESTIMATED || right.state() == CountState.ESTIMATED)
                        ? CountState.ESTIMATED
                        : right.state();
                return new Count(OptionalLong.of(sum), state, SOURCE_DELTA_SUM, asOf, Optional.empty());
            } catch (ArithmeticException e) {
                discrepancies.add(ARITHMETIC_OVERFLOW);
                return new Count(
                        OptionalLong.empty(),
                        CountState.UNKNOWN,
                        SOURCE_DELTA_SUM,
                        asOf,
                        Optional.of(ARITHMETIC_OVERFLOW));
            }
        }
        String reason = left.reason().or(() -> right.reason()).orElse("incomplete_delta");
        return new Count(OptionalLong.empty(), CountState.UNKNOWN, SOURCE_DELTA_SUM, asOf, Optional.of(reason));
    }

    /**
     * Merges per-modality delta counts across chunks.
     *
     * @param left accumulated modality map
     * @param right incoming chunk modality map
     * @param asOf timestamp
     * @param discrepancies mutable discrepancy set
     * @return merged nested modality map
     */
    private static Map<String, Map<String, Count>> mergeModalityDeltas(
            Map<String, Map<String, Count>> left,
            Map<String, Map<String, Count>> right,
            Instant asOf,
            TreeSet<String> discrepancies) {
        if (left.isEmpty()) {
            return right;
        }
        if (right.isEmpty()) {
            return left;
        }
        Map<String, Map<String, Count>> result = new LinkedHashMap<>();
        TreeSet<String> outerKeys = new TreeSet<>();
        outerKeys.addAll(left.keySet());
        outerKeys.addAll(right.keySet());
        for (String dim : outerKeys) {
            Map<String, Count> lm = left.getOrDefault(dim, Map.of());
            Map<String, Count> rm = right.getOrDefault(dim, Map.of());
            Map<String, Count> mergedInner = new LinkedHashMap<>();
            TreeSet<String> innerKeys = new TreeSet<>();
            innerKeys.addAll(lm.keySet());
            innerKeys.addAll(rm.keySet());
            for (String mod : innerKeys) {
                Count lc = lm.get(mod);
                Count rc = rm.get(mod);
                if (lc != null && rc != null) {
                    mergedInner.put(mod, addDeltaCount(lc, rc, asOf, discrepancies));
                } else {
                    mergedInner.put(mod, lc != null ? lc : rc);
                }
            }
            result.put(dim, Collections.unmodifiableMap(mergedInner));
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * Promotes a known count to {@code targetState} when finalizing a complete DELTA stream.
     *
     * @param count input count
     * @param targetState target authoritative state
     * @param asOf confirmation timestamp
     * @return promoted count or original count if absent
     */
    private static Count promoteCount(Count count, CountState targetState, Instant asOf) {
        if (count.value().isEmpty()) {
            return count;
        }
        return new Count(count.value(), targetState, count.source(), asOf, Optional.empty());
    }

    /**
     * Pair of signed revision deltas and whether any field's availability changed.
     *
     * @param delta immutable signed field delta map
     * @param coverageChanged {@code true} if any field transitioned between known and absent
     */
    public record DeltaResult(Map<String, Long> delta, boolean coverageChanged) {
        /** Validates non-null delta map. */
        public DeltaResult {
            delta = Map.copyOf(delta);
        }
    }
}
