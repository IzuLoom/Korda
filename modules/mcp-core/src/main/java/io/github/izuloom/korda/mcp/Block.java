package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ValueChecks;
import java.util.Objects;

/**
 * Immutable MCP content block retaining its validated content object as raw JSON.
 *
 * <p>Only {@code text} and {@code resource_link} content types are admitted. Resource links remain
 * inert metadata and are never automatically dereferenced. Wire type agreement, executable metadata
 * rejection, and total result budgets are enforced by {@link McpValidation#result(ToolDef, ToolResult)}.
 *
 * @param type admitted block type tag ({@code "text"} or {@code "resource_link"})
 * @param json non-empty JSON representation of the content object without unpaired surrogates
 */
public record Block(String type, String json) {

    /**
     * Validates that {@code type} is an admitted block type and {@code json} is non-empty and
     * free of unpaired UTF-16 surrogates.
     *
     * @throws NullPointerException if {@code type} or {@code json} is null
     * @throws IllegalArgumentException if {@code type} is not {@code "text"} or
     *     {@code "resource_link"}, or if {@code json} is empty or contains an unpaired surrogate
     */
    public Block {
        Objects.requireNonNull(type, "type");
        if (!ValueChecks.ALLOWED_BLOCK_TYPES.contains(type)) {
            throw new IllegalArgumentException("Unsupported block type");
        }
        ValueChecks.requireNonEmptyWellFormed(json, "json");
    }

    /**
     * Returns only the simple type name so block payload contents never leak in diagnostics.
     *
     * @return the constant string {@code "Block"}
     */
    @Override
    public final String toString() {
        return "Block";
    }
}
