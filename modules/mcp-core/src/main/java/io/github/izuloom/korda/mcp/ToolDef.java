package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ValueChecks;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable definition of an MCP tool retaining exact UTF-8 schema strings for identity and
 * offline validation.
 *
 * <p>Construction enforces non-null fields, well-formed UTF-16 text, and UTF-8 byte bounds
 * (description up to 2048 bytes, each schema up to 32768 bytes). Validate schema syntax and
 * vocabulary with {@link McpValidation#definition(ToolDef)} before registration or assignment.
 *
 * @param key pinned immutable tool key
 * @param description human-readable description of at most 2048 UTF-8 bytes
 * @param inputSchemaJson exact non-empty input JSON Schema of at most 32768 UTF-8 bytes
 * @param outputSchemaJson optional exact non-empty output JSON Schema of at most 32768 UTF-8 bytes
 * @param readOnlyHint advisory hint only; conveys no authorization grant
 */
public record ToolDef(
        ToolKey key,
        String description,
        String inputSchemaJson,
        Optional<String> outputSchemaJson,
        boolean readOnlyHint) {

    /**
     * Validates non-null references, surrogate well-formedness, and UTF-8 byte limits while
     * preserving exact schema strings verbatim.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if description or schema bounds are exceeded, a schema is
     *     empty, or an unpaired surrogate is present
     */
    public ToolDef {
        Objects.requireNonNull(key, "key");
        ValueChecks.requireBoundedUtf8(description, "description", ValueChecks.MAX_DESCRIPTION_BYTES, true);
        ValueChecks.requireBoundedUtf8(inputSchemaJson, "inputSchemaJson", ValueChecks.MAX_SCHEMA_BYTES, false);
        Objects.requireNonNull(outputSchemaJson, "outputSchemaJson");
        if (outputSchemaJson.isPresent()) {
            ValueChecks.requireBoundedUtf8(
                    outputSchemaJson.get(), "outputSchemaJson", ValueChecks.MAX_SCHEMA_BYTES, false);
        }
    }

    /**
     * Returns only the simple type name so tool descriptions and schemas never leak in diagnostics.
     *
     * @return the constant string {@code "ToolDef"}
     */
    @Override
    public final String toString() {
        return "ToolDef";
    }
}
