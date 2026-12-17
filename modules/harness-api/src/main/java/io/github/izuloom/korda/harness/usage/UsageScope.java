package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Authorization and aggregation scope for usage observations, queries, and watch subscriptions.
 *
 * <p>The deepest present identifier selects the exact scope level: session-only, run-level, or
 * model-call-level. A {@code modelCallId} always requires its originating {@code runId}.</p>
 *
 * @param sessionId originating session identifier
 * @param runId optional originating run identifier
 * @param modelCallId optional logical model call identifier; requires {@code runId} to be present
 * @param namespace non-blank tenant or security namespace
 */
public record UsageScope(
        SessionId sessionId,
        Optional<RunId> runId,
        Optional<ModelCallId> modelCallId,
        String namespace) {
    /** Validates non-null components, non-blank namespace, and call-requires-run scope hierarchy. */
    public UsageScope {
        Validation.requireNonNull(sessionId, "sessionId");
        Validation.requireOptional(runId, "runId");
        Validation.requireOptional(modelCallId, "modelCallId");
        Validation.requireNonBlank(namespace, "namespace");
        if (modelCallId.isPresent() && runId.isEmpty()) {
            throw new IllegalArgumentException("modelCallId requires runId to be present");
        }
    }
}
