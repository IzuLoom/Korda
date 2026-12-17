package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Structured correlation identifiers linking telemetry spans across sessions, runs, model calls, tool calls, and executions.
 *
 * <p>Carries opaque identifiers only, never raw user content.
 *
 * @param sessionId owning session identifier
 * @param runId owning run identifier
 * @param modelCallId optional correlated model call identifier
 * @param toolCallId optional correlated tool call identifier
 * @param executionId optional non-blank correlated external execution identifier
 */
public record TraceLink(
        SessionId sessionId,
        RunId runId,
        Optional<ModelCallId> modelCallId,
        Optional<ToolCallId> toolCallId,
        Optional<String> executionId) {
    /**
     * Validates non-null components and non-blank {@code executionId} when present.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code executionId} is present and blank or invalid UTF-8
     */
    public TraceLink {
        Validation.requireNonNull(sessionId, "sessionId");
        Validation.requireNonNull(runId, "runId");
        Validation.requireOptional(modelCallId, "modelCallId");
        Validation.requireOptional(toolCallId, "toolCallId");
        Validation.requireOptional(executionId, "executionId");
        executionId.ifPresent(id -> Validation.requireNonBlank(id, "executionId"));
    }
}
