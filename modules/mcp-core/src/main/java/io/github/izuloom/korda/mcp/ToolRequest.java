package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ValueChecks;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable request to invoke a pinned MCP tool with exact raw JSON arguments, opaque call
 * correlation, an explicit idempotency key, and an exclusive absolute UTC deadline.
 *
 * <p>Construction enforces shape and UTF-8 byte bounds (arguments up to 65536 bytes). Strict JSON
 * object parsing and input schema enforcement are performed by
 * {@link McpValidation#arguments(ToolDef, ToolRequest)}. Supplying {@code idempotencyKey} records
 * caller operation intent and does not guarantee third-party deduplication.
 *
 * @param key pinned target tool key
 * @param argumentsJson exact non-empty JSON arguments payload of at most 65536 UTF-8 bytes
 * @param toolCallId opaque call identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param idempotencyKey separate stable operation key matching {@code [A-Za-z0-9_-]{1,128}}
 * @param deadline exclusive absolute UTC deadline checked at dispatch
 */
public record ToolRequest(
        ToolKey key,
        String argumentsJson,
        String toolCallId,
        String idempotencyKey,
        Instant deadline) {

    /**
     * Validates non-null fields, identifier syntax, surrogate well-formedness, and the 65536-byte
     * UTF-8 arguments cap.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if arguments are empty, exceed 65536 UTF-8 bytes, contain an
     *     unpaired surrogate, or if an identifier is malformed
     */
    public ToolRequest {
        Objects.requireNonNull(key, "key");
        ValueChecks.requireBoundedUtf8(argumentsJson, "argumentsJson", ValueChecks.MAX_ARGUMENTS_BYTES, false);
        ValueChecks.requireOpaqueId(toolCallId, "toolCallId");
        ValueChecks.requireOpaqueId(idempotencyKey, "idempotencyKey");
        Objects.requireNonNull(deadline, "deadline");
    }

    /**
     * Returns only the simple type name so request arguments and identifiers never leak in diagnostics.
     *
     * @return the constant string {@code "ToolRequest"}
     */
    @Override
    public final String toString() {
        return "ToolRequest";
    }
}
