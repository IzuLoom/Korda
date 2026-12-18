package io.github.izuloom.korda.harness.adk.internal.usage;

import com.google.genai.types.CountTokensResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.ModalityTokenCount;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import io.github.izuloom.korda.harness.usage.TokenVector;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Maps pinned Google Gen AI {@link GenerateContentResponseUsageMetadata}, {@link CountTokensResponse},
 * and strict wire {@link StrictUsageDecoder.DecodedUsage} subtrees into USG-01 {@link TokenVector}
 * instances preserving exact field presence, zero values, cache/total discrepancy codes, and
 * explicit first-hop prompt absence.
 */
public final class GoogleUsageMapper {
    /** Source provenance label for SDK object extraction. */
    public static final String SOURCE_SDK_SNAPSHOT = "SDK_SNAPSHOT";

    /** Source provenance label for strict wire JSON extraction. */
    public static final String SOURCE_WIRE_USAGE = "WIRE_USAGE";

    /** Prevents instantiation of this static utility class. */
    private GoogleUsageMapper() {
        throw new UnsupportedOperationException("GoogleUsageMapper cannot be instantiated");
    }

    /**
     * Maps a pinned Gen AI SDK {@link GenerateContentResponseUsageMetadata} object into a
     * {@link TokenVector}.
     *
     * <p>Uses {@code firstHopPromptTokenCount()} directly (never the SDK fallback helper
     * {@code initialPromptTokenCount()}). Quarantines negative counts explicitly as discrepancies
     * rather than promoting them to confirmed values.</p>
     *
     * @param metadata SDK usage metadata object (may be null)
     * @param asOf observation UTC instant
     * @param authoritative whether this snapshot is an authoritative terminal observation
     * @return normalized {@link TokenVector}
     */
    public static TokenVector fromSdkMetadata(
            GenerateContentResponseUsageMetadata metadata, Instant asOf, boolean authoritative) {
        AdkChecks.requireNonNull(asOf, "asOf");
        if (metadata == null) {
            return emptyUnknownVector(SOURCE_SDK_SNAPSHOT, asOf, "usageMetadata absent");
        }
        CountState knownState = authoritative ? CountState.CONFIRMED : CountState.ESTIMATED;
        Map<String, Map<String, Count>> byModality = new LinkedHashMap<>();
        collectModalityDetails("prompt", metadata.promptTokensDetails().orElse(List.of()), knownState, asOf, byModality);
        collectModalityDetails("cache", metadata.cacheTokensDetails().orElse(List.of()), knownState, asOf, byModality);
        collectModalityDetails("candidates", metadata.candidatesTokensDetails().orElse(List.of()), knownState, asOf, byModality);
        collectModalityDetails("toolUsePrompt", metadata.toolUsePromptTokensDetails().orElse(List.of()), knownState, asOf, byModality);

        return normalizeGenerate(
                optInt(metadata.promptTokenCount()),
                optInt(metadata.cachedContentTokenCount()),
                optInt(metadata.candidatesTokenCount()),
                optInt(metadata.thoughtsTokenCount()),
                optInt(metadata.toolUsePromptTokenCount()),
                optInt(metadata.totalTokenCount()),
                optInt(metadata.firstHopPromptTokenCount()),
                metadata.trafficType().map(Object::toString),
                byModality,
                SOURCE_SDK_SNAPSHOT,
                asOf,
                authoritative);
    }

    /**
     * Maps a strictly decoded raw wire {@link StrictUsageDecoder.DecodedUsage} into a
     * {@link TokenVector}.
     */
    public static TokenVector fromDecodedWire(
            StrictUsageDecoder.DecodedUsage decoded, Instant asOf, boolean authoritative) {
        AdkChecks.requireNonNull(decoded, "decoded");
        AdkChecks.requireNonNull(asOf, "asOf");
        return normalizeGenerate(
                decoded.promptTokenCount(),
                decoded.cachedContentTokenCount(),
                decoded.candidatesTokenCount(),
                decoded.thoughtsTokenCount(),
                decoded.toolUsePromptTokenCount(),
                decoded.totalTokenCount(),
                decoded.firstHopPromptTokenCount(),
                Optional.ofNullable(decoded.trafficType()),
                Map.of(),
                SOURCE_WIRE_USAGE,
                asOf,
                authoritative);
    }

    /**
     * Maps a {@link CountTokensResponse} into a COUNT-operation {@link TokenVector} recording
     * {@code totalTokens} strictly as {@code COUNTED} input with non-applicable generation fields.
     */
    public static TokenVector fromCountTokens(CountTokensResponse response, Instant asOf) {
        AdkChecks.requireNonNull(asOf, "asOf");
        Count input;
        if (response != null && response.totalTokens().isPresent() && response.totalTokens().get() >= 0) {
            input = new Count(
                    OptionalLong.of(response.totalTokens().get()),
                    CountState.COUNTED,
                    SOURCE_SDK_SNAPSHOT,
                    asOf,
                    Optional.empty());
        } else {
            input = unknownCount(SOURCE_SDK_SNAPSHOT, asOf, "totalTokens absent or negative");
        }
        Count na = notApplicableCount(SOURCE_SDK_SNAPSHOT, asOf, "not applicable to COUNT");
        return new TokenVector(
                input, na, na, na, na, na, na, na, Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
    }

    /** Core normalization shared by SDK snapshot and strict wire decoders. */
    private static TokenVector normalizeGenerate(
            OptionalLong rawInput,
            OptionalLong rawCached,
            OptionalLong rawCandidates,
            OptionalLong rawThoughts,
            OptionalLong rawToolPrompt,
            OptionalLong rawTotal,
            OptionalLong rawFirstHop,
            Optional<String> trafficClass,
            Map<String, Map<String, Count>> byModality,
            String source,
            Instant asOf,
            boolean authoritative) {
        CountState knownState = authoritative ? CountState.CONFIRMED : CountState.ESTIMATED;
        List<String> discrepancies = new ArrayList<>();

        Count input = mapScalar(rawInput, "promptTokenCount", knownState, source, asOf, discrepancies);
        Count cached = mapScalar(rawCached, "cachedContentTokenCount", knownState, source, asOf, discrepancies);
        Count candidates = mapScalar(rawCandidates, "candidatesTokenCount", knownState, source, asOf, discrepancies);
        Count reasoning = mapScalar(rawThoughts, "thoughtsTokenCount", knownState, source, asOf, discrepancies);
        Count toolPrompt = mapScalar(rawToolPrompt, "toolUsePromptTokenCount", knownState, source, asOf, discrepancies);
        Count providerTotal = mapScalar(rawTotal, "totalTokenCount", knownState, source, asOf, discrepancies);

        Count uncached;
        if (input.value().isPresent() && cached.value().isPresent()) {
            long inVal = input.value().getAsLong();
            long cVal = cached.value().getAsLong();
            if (cVal > inVal) {
                discrepancies.add("CACHE_CONFLICT");
                uncached = unknownCount(source, asOf, "cachedContentTokenCount exceeds promptTokenCount");
            } else {
                uncached = new Count(
                        OptionalLong.of(Math.subtractExact(inVal, cVal)),
                        CountState.DERIVED,
                        source,
                        asOf,
                        Optional.empty());
            }
        } else {
            uncached = unknownCount(source, asOf, "input or cachedInput absent");
        }

        Count derivedTotal;
        if (input.value().isPresent()
                && candidates.value().isPresent()
                && reasoning.value().isPresent()
                && toolPrompt.value().isPresent()) {
            try {
                long sum = Math.addExact(
                        Math.addExact(input.value().getAsLong(), candidates.value().getAsLong()),
                        Math.addExact(reasoning.value().getAsLong(), toolPrompt.value().getAsLong()));
                if (providerTotal.value().isPresent() && providerTotal.value().getAsLong() != sum) {
                    discrepancies.add("TOTAL_CONFLICT");
                }
                derivedTotal = new Count(
                        OptionalLong.of(sum), CountState.DERIVED, source, asOf, Optional.empty());
            } catch (ArithmeticException overflow) {
                discrepancies.add("ARITHMETIC_OVERFLOW");
                derivedTotal = unknownCount(source, asOf, "summand overflow");
            }
        } else {
            derivedTotal = unknownCount(source, asOf, "summands incomplete");
        }

        OptionalLong firstHop = OptionalLong.empty();
        if (rawFirstHop.isPresent()) {
            long fh = rawFirstHop.getAsLong();
            if (fh < 0L) {
                discrepancies.add("NEGATIVE_COUNT:firstHopPromptTokenCount");
            } else {
                firstHop = OptionalLong.of(fh);
            }
        }

        return new TokenVector(
                input,
                cached,
                uncached,
                candidates,
                reasoning,
                toolPrompt,
                providerTotal,
                derivedTotal,
                byModality,
                trafficClass.filter(s -> !s.isBlank()),
                firstHop,
                discrepancies);
    }

    /** Converts one optional integer field into a {@link Count}, flagging negative values safely. */
    private static Count mapScalar(
            OptionalLong raw,
            String field,
            CountState state,
            String source,
            Instant asOf,
            List<String> discrepancies) {
        if (raw.isEmpty()) {
            return unknownCount(source, asOf, field + " absent");
        }
        long val = raw.getAsLong();
        if (val < 0L) {
            discrepancies.add("NEGATIVE_COUNT:" + field);
            return unknownCount(source, asOf, field + " negative");
        }
        return new Count(OptionalLong.of(val), state, source, asOf, Optional.empty());
    }

    /** Collects non-negative per-modality token detail counters into nested dimension maps. */
    private static void collectModalityDetails(
            String dimension,
            List<ModalityTokenCount> details,
            CountState state,
            Instant asOf,
            Map<String, Map<String, Count>> out) {
        if (details == null || details.isEmpty()) {
            return;
        }
        Map<String, Count> inner = new LinkedHashMap<>();
        for (ModalityTokenCount item : details) {
            if (item == null) {
                continue;
            }
            String modality = item.modality().map(Object::toString).orElse("UNKNOWN");
            Optional<Integer> count = item.tokenCount();
            if (count.isPresent() && count.get() >= 0) {
                inner.put(modality, new Count(
                        OptionalLong.of(count.get().longValue()), state, SOURCE_SDK_SNAPSHOT, asOf, Optional.empty()));
            }
        }
        if (!inner.isEmpty()) {
            out.put(dimension, Collections.unmodifiableMap(inner));
        }
    }

    /** Converts {@code Optional<Integer>} into {@link OptionalLong}. */
    private static OptionalLong optInt(Optional<Integer> opt) {
        return opt.isPresent() ? OptionalLong.of(opt.get().longValue()) : OptionalLong.empty();
    }

    /** Returns an all-UNKNOWN {@link TokenVector}. */
    public static TokenVector emptyUnknownVector(String source, Instant asOf, String reason) {
        Count u = unknownCount(source, asOf, reason);
        return new TokenVector(u, u, u, u, u, u, u, u, Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
    }

    /** Constructs an {@link CountState#UNKNOWN} count with a safe reason. */
    private static Count unknownCount(String source, Instant asOf, String reason) {
        return new Count(OptionalLong.empty(), CountState.UNKNOWN, source, asOf, Optional.of(reason));
    }

    /** Constructs a {@link CountState#NOT_APPLICABLE} count with a safe reason. */
    private static Count notApplicableCount(String source, Instant asOf, String reason) {
        return new Count(OptionalLong.empty(), CountState.NOT_APPLICABLE, source, asOf, Optional.of(reason));
    }
}
