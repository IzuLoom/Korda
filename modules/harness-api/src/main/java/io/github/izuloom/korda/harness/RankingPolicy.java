package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Policy governing retrieval reranking strategy, optional reranker model, and output cardinality.
 *
 * <p>Reranking requires an authorized strategy and independent usage metering whenever a model
 * reference is invoked.
 *
 * @param version non-blank ranking policy version identifier
 * @param reranker optional model reference used to score candidate hits
 * @param topK maximum number of reranked hits to retain, within {@code [1, 100]}
 */
public record RankingPolicy(String version, Optional<ModelRef> reranker, int topK) {
    /**
     * Validates non-blank {@code version}, non-null {@code reranker}, and {@code topK} within {@code [1, 100]}.
     *
     * @throws NullPointerException if {@code version} or {@code reranker} is null
     * @throws IllegalArgumentException if {@code version} is blank or {@code topK} is outside {@code [1, 100]}
     */
    public RankingPolicy {
        Validation.requireNonBlank(version, "version");
        Validation.requireOptional(reranker, "reranker");
        Validation.requireRange(topK, 1, 100, "topK");
    }
}
