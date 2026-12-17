package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;

/**
 * Safe public catalog projection of a registered tool exposed by {@link ToolRegistry#list(Cursor, CallContext)}.
 *
 * <p>Exposes tool identity, description, pinned input/output JSON schemas, effect class, and approval mode
 * without exposing the underlying {@link ToolHandler} or {@link ToolPreparation}.
 *
 * @param key unique tool namespace, name, and version key
 * @param description non-blank human- and model-readable tool description
 * @param inputSchema non-blank pinned input JSON Schema string
 * @param outputSchema non-blank pinned output JSON Schema string
 * @param effect side-effect classification
 * @param approval required approval gating mode
 */
public record ToolSummary(
        ToolKey key,
        String description,
        String inputSchema,
        String outputSchema,
        Effect effect,
        ApprovalMode approval) {
    /**
     * Validates non-null components and non-blank {@code description}, {@code inputSchema}, and {@code outputSchema}.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any string component is blank or contains unpaired surrogates
     */
    public ToolSummary {
        Validation.requireNonNull(key, "key");
        Validation.requireNonBlank(description, "description");
        Validation.requireNonBlank(inputSchema, "inputSchema");
        Validation.requireNonBlank(outputSchema, "outputSchema");
        Validation.requireNonNull(effect, "effect");
        Validation.requireNonNull(approval, "approval");
    }
}
