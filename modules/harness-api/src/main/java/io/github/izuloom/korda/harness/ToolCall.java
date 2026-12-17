package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Optional;

/**
 * Typed immutable tool invocation request passed to {@link ToolPreparation} and {@link ToolHandler}.
 *
 * <p>Carries the decoded schema-validated {@code arguments} paired with the canonical lowercase SHA-256
 * {@code argumentsDigest} covering actual arguments and any authorized target. Raw {@code arguments}
 * are redacted from {@link #toString()}.
 *
 * @param <I> decoded tool input argument type
 * @param toolCallId durable tool call identifier
 * @param runId originating run identifier
 * @param modelCallId model call identifier that requested this tool invocation
 * @param providerCallId optional non-blank provider-assigned tool call identifier
 * @param key registered tool key
 * @param arguments non-null decoded immutable tool input arguments, redacted in {@link #toString()}
 * @param argumentsDigest lowercase 64-character SHA-256 hex digest of canonical arguments and target
 * @param target optional authorized host-bound execution target
 * @param workspace optional authorized host-bound workspace binding
 * @param idempotencyKey non-blank deterministic idempotency key for this tool call
 * @param deadline UTC instant by which the tool call must finish
 */
public record ToolCall<I>(
        ToolCallId toolCallId,
        RunId runId,
        ModelCallId modelCallId,
        Optional<String> providerCallId,
        ToolKey key,
        I arguments,
        String argumentsDigest,
        Optional<ToolTarget> target,
        Optional<WorkspaceBinding> workspace,
        String idempotencyKey,
        Instant deadline) {
    /**
     * Validates non-null components, lowercase SHA-256 {@code argumentsDigest}, non-blank {@code idempotencyKey},
     * and non-blank {@code providerCallId} when present.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code providerCallId} is present and blank, {@code argumentsDigest}
     *         is not valid SHA-256 hex, or {@code idempotencyKey} is blank
     */
    public ToolCall {
        Validation.requireNonNull(toolCallId, "toolCallId");
        Validation.requireNonNull(runId, "runId");
        Validation.requireNonNull(modelCallId, "modelCallId");
        Validation.requireOptional(providerCallId, "providerCallId");
        providerCallId.ifPresent(id -> Validation.requireNonBlank(id, "providerCallId"));
        Validation.requireNonNull(key, "key");
        Validation.requireNonNull(arguments, "arguments");
        Validation.requireSha256(argumentsDigest, "argumentsDigest");
        Validation.requireOptional(target, "target");
        Validation.requireOptional(workspace, "workspace");
        Validation.requireNonBlank(idempotencyKey, "idempotencyKey");
        Validation.requireNonNull(deadline, "deadline");
    }

    /**
     * Returns a diagnostic string with decoded tool arguments redacted.
     *
     * @return safe string representation omitting raw tool arguments
     */
    @Override
    public final String toString() {
        return "ToolCall[toolCallId=" + toolCallId
                + ", runId=" + runId
                + ", modelCallId=" + modelCallId
                + ", providerCallId=" + providerCallId
                + ", key=" + key
                + ", arguments=<redacted>"
                + ", argumentsDigest=" + argumentsDigest
                + ", target=" + target
                + ", workspace=" + workspace
                + ", idempotencyKey=" + idempotencyKey
                + ", deadline=" + deadline + "]";
    }
}
