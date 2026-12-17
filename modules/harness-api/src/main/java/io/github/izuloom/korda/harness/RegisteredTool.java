package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Optional;

/**
 * Typed binding pairing a {@link ToolDefinition}, optional {@link ToolPreparation}, and {@link ToolHandler}.
 *
 * <p>Enforces HNS-01 safety invariants synchronously: tools with {@link Effect#WRITE} or {@link Effect#EXECUTE}
 * cannot use {@link ApprovalMode#NEVER} and must supply a {@link ToolPreparation}; any tool whose approval
 * mode is not {@link ApprovalMode#NEVER} must also supply a {@link ToolPreparation}.
 *
 * @param <I> decoded tool input type
 * @param <O> encoded tool output type
 * @param definition tool metadata, codecs, effect classification, and limits
 * @param preparation optional effect planner required for mutating or approval-gated tools
 * @param handler execution handler paired strictly with {@code definition}
 */
public record RegisteredTool<I, O>(
        ToolDefinition<I, O> definition,
        Optional<ToolPreparation<I>> preparation,
        ToolHandler<I, O> handler) {
    /**
     * Validates non-null components and enforces HNS-01 effect, approval, and preparation invariants.
     *
     * @throws NullPointerException if {@code definition}, {@code preparation}, or {@code handler} is null
     * @throws IllegalArgumentException if a {@code WRITE} or {@code EXECUTE} tool uses {@code ApprovalMode.NEVER},
     *         or if a mutating or gated tool omits {@code preparation}
     */
    public RegisteredTool {
        Validation.requireNonNull(definition, "definition");
        Validation.requireOptional(preparation, "preparation");
        Validation.requireNonNull(handler, "handler");
        if (definition.effect() == Effect.WRITE || definition.effect() == Effect.EXECUTE) {
            if (definition.approval() == ApprovalMode.NEVER) {
                throw new IllegalArgumentException("WRITE and EXECUTE tools must not use ApprovalMode.NEVER");
            }
            if (preparation.isEmpty()) {
                throw new IllegalArgumentException("WRITE and EXECUTE tools require preparation");
            }
        }
        if (definition.approval() != ApprovalMode.NEVER && preparation.isEmpty()) {
            throw new IllegalArgumentException("Gated tools require preparation");
        }
    }
}
