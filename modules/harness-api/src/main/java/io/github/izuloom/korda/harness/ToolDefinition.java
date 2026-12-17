package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Duration;
import java.util.Set;

/**
 * Immutable typed descriptor defining a tool's identity, schemas, effect class, approval mode, and bounds.
 *
 * <p>Enforces HNS-01 safety synchronously: {@link Effect#WRITE} and {@link Effect#EXECUTE} tools may
 * never declare {@link ApprovalMode#NEVER}. Timeout must be positive and {@code resultBytes} must be
 * within {@code [1, 16384]} (at most 16 KiB model projection).
 *
 * @param <I> decoded tool input type
 * @param <O> encoded tool output type
 * @param key unique tool namespace, name, and version key
 * @param description non-blank safe description projected to models and catalogs
 * @param input strict schema-pinned input codec
 * @param output strict schema-pinned output codec
 * @param effect side-effect classification ({@code READ}, {@code WRITE}, or {@code EXECUTE})
 * @param targets immutable set of authorized host-bound execution targets
 * @param approval approval gating policy required before dispatch
 * @param timeout positive execution timeout duration
 * @param resultBytes maximum UTF-8 byte budget for {@link ToolResult#modelText()}, in {@code [1, 16384]}
 * @param cancellable whether the tool handler supports cooperative cancellation
 */
public record ToolDefinition<I, O>(
        ToolKey key,
        String description,
        ToolCodec<I> input,
        ToolCodec<O> output,
        Effect effect,
        Set<ToolTarget> targets,
        ApprovalMode approval,
        Duration timeout,
        int resultBytes,
        boolean cancellable) {
    /**
     * Validates non-null components, rejects {@code ApprovalMode.NEVER} on mutating effects, enforces positive
     * {@code timeout} and {@code resultBytes} in {@code [1, 16384]}, and defensively copies {@code targets}.
     *
     * @throws NullPointerException if any reference component or target element is null
     * @throws IllegalArgumentException if {@code description} is blank, {@code WRITE}/{@code EXECUTE} uses
     *         {@code ApprovalMode.NEVER}, {@code timeout} is not positive, or {@code resultBytes} is outside {@code [1, 16384]}
     */
    public ToolDefinition {
        Validation.requireNonNull(key, "key");
        Validation.requireNonBlank(description, "description");
        Validation.requireNonNull(input, "input");
        Validation.requireNonNull(output, "output");
        Validation.requireNonNull(effect, "effect");
        targets = Validation.copySet(targets, "targets");
        Validation.requireNonNull(approval, "approval");
        if ((effect == Effect.WRITE || effect == Effect.EXECUTE) && approval == ApprovalMode.NEVER) {
            throw new IllegalArgumentException("WRITE and EXECUTE tools must not use ApprovalMode.NEVER");
        }
        Validation.requirePositiveDuration(timeout, "timeout");
        Validation.requireRange(resultBytes, 1, 16384, "resultBytes");
    }
}
