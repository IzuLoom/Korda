package io.github.izuloom.korda.harness.adk.internal.usage;

import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.CountTokensConfig;
import com.google.genai.types.CountTokensResponse;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.usage.TokenVector;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

/**
 * CountTokens adapter verifying request projection equivalence before delegating to
 * {@code Client.models.countTokens} (UA-1 / UA-T04).
 *
 * <p>Because {@link CountTokensConfig} has no cached-content substitution field, any request
 * relying on cache substitution, ADK-only tools excluded from the declaration, or unverifiable
 * remote media parts fails closed with {@code COUNT_INCOMPLETE} rather than counting a different
 * request silently.</p>
 */
public final class GoogleCounter {
    private final Clock clock;

    /** Constructs a counter bound to {@code clock}. */
    public GoogleCounter(Clock clock) {
        this.clock = AdkChecks.requireNonNull(clock, "clock");
    }

    /**
     * Validates projection equivalence between the count request and the final generation request.
     *
     * @param usesCacheSubstitution whether the generation request substitutes cached content
     * @param hasUnprojectedAdkTools whether ADK-only tools cannot be represented in CountTokensConfig
     * @param hasUnverifiedRemoteMedia whether remote media parts lack verified metadata
     * @param traceId safe correlation trace ID
     */
    public static void requireCountEquivalence(
            boolean usesCacheSubstitution,
            boolean hasUnprojectedAdkTools,
            boolean hasUnverifiedRemoteMedia,
            String traceId) {
        if (usesCacheSubstitution) {
            throw AdkChecks.failure(
                    "COUNT_INCOMPLETE", "Cache substitution cannot be projected equivalently into CountTokensConfig", false, traceId);
        }
        if (hasUnprojectedAdkTools) {
            throw AdkChecks.failure(
                    "COUNT_INCOMPLETE", "ADK-only tools are not representable in CountTokensConfig", false, traceId);
        }
        if (hasUnverifiedRemoteMedia) {
            throw AdkChecks.failure(
                    "COUNT_INCOMPLETE", "Remote media parts cannot be verified for CountTokens equivalence", false, traceId);
        }
    }

    /**
     * Executes {@code client.models.countTokens} for an already-authorized, equivalence-checked
     * request and maps the result into a COUNT {@link TokenVector}.
     */
    public TokenVector count(
            Client client,
            ModelRef model,
            List<Content> contents,
            Optional<CountTokensConfig> config) {
        AdkChecks.requireNonNull(client, "client");
        AdkChecks.requireNonNull(model, "model");
        AdkChecks.requireNonNull(contents, "contents");
        AdkChecks.requireOptional(config, "config");
        CountTokensResponse response = client.models.countTokens(
                model.name(), contents, config.orElse(null));
        return GoogleUsageMapper.fromCountTokens(response, clock.instant());
    }
}
