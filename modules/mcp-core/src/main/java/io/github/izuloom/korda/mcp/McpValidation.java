package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ContentChecks;
import io.github.izuloom.korda.mcp.internal.JsonLimits;
import io.github.izuloom.korda.mcp.internal.SchemaSet;
import java.util.Objects;
import tools.jackson.databind.JsonNode;

/**
 * Static, deterministic, concurrent, offline validation entry point for MCP tool definitions,
 * request arguments, and tool results.
 *
 * <p>All methods perform zero network or external schema resolution, operate solely on the
 * contract's bounded JSON Schema 2020-12 subset, and emit sanitized {@link McpFailure} instances
 * with trace identifier {@code "local"} without leaking argument values, remote diagnostics, or
 * validator exception causes.
 *
 * <p>Call {@link #definition} before publishing a tool. Every schema node must declare a single
 * type, the root must be an object and arrays need an items schema. For tools you own, set
 * {@code additionalProperties} to {@code false} on every object. Pass the original JSON text to
 * {@link #arguments} before dispatch and {@link #result} before returning output. A host must
 * independently check authorization and deadlines.
 */
public final class McpValidation {

    /** Prevents instantiation of this static validation utility. */
    private McpValidation() {
        throw new UnsupportedOperationException("McpValidation cannot be instantiated");
    }

    /**
     * Validates a tool definition's input schema and optional output schema offline against the
     * bounded JSON Schema 2020-12 subset.
     *
     * @param def non-null tool definition to validate
     * @throws NullPointerException if {@code def} is null
     * @throws McpFailure with code {@code BAD_SCHEMA} and trace {@code "local"} if either schema
     *     is malformed, exceeds bounds, or uses forbidden or unsafe vocabulary
     */
    public static void definition(ToolDef def) {
        Objects.requireNonNull(def, "def");
        SchemaSet.validateDefinition(def);
    }

    /**
     * Validates a tool request against its pinned definition by checking exact {@link ToolKey}
     * equality first, then strict JSON object parsing and input schema validation.
     *
     * @param def non-null tool definition supplying the expected key and input schema
     * @param request non-null tool request to validate
     * @throws NullPointerException if {@code def} or {@code request} is null
     * @throws McpFailure with code {@code VERSION} if {@code def.key()} differs from
     *     {@code request.key()}, code {@code BAD_SCHEMA} if {@code def} has an invalid input schema,
     *     or code {@code BAD_INPUT} if arguments fail strict parsing, bounds, numeric exactness, or
     *     schema validation (all with trace {@code "local"})
     */
    public static void arguments(ToolDef def, ToolRequest request) {
        Objects.requireNonNull(def, "def");
        Objects.requireNonNull(request, "request");
        if (!def.key().equals(request.key())) {
            throw new McpFailure("VERSION", "local");
        }
        SchemaSet.CompiledSchema inputSchema = SchemaSet.compileInputSchema(def);
        JsonNode argsNode = JsonLimits.parseObject(request.argumentsJson(), "BAD_INPUT");
        inputSchema.validate(argsNode, "BAD_INPUT");
    }

    /**
     * Validates a tool result's content block types, wire JSON integrity, serialized 256 KiB
     * budget, structured output presence, and declared output schema compliance.
     * The budget includes the outcome, content array, optional structured data and receipt ID.
     * All raw JSON whitespace counts. Oversized results are rejected before parsing their content.
     *
     * @param def non-null tool definition declaring any required output schema
     * @param result non-null tool result to validate
     * @throws NullPointerException if {@code def} or {@code result} is null
     * @throws McpFailure with code {@code BAD_SCHEMA} if {@code def} has an invalid output schema,
     *     or code {@code BAD_OUTPUT} if content blocks, size limits, structured JSON, or output
     *     schema checks fail (all with trace {@code "local"})
     */
    public static void result(ToolDef def, ToolResult result) {
        Objects.requireNonNull(def, "def");
        Objects.requireNonNull(result, "result");
        ContentChecks.validateResult(def, result);
    }
}
