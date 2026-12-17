package io.github.izuloom.korda.mcp.internal;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolResult;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Offline validation and canonical logical-budget accounting for {@link Block} and
 * {@link ToolResult} values.
 *
 * <p>Enforces admitted block types ({@code text} and {@code resource_link}), wire type agreement,
 * inert resource-link metadata without executable fields, strict JSON limits, declared output
 * schema compliance on {@link Outcome#SUCCESS}, and the combined 262144-byte serialized result cap.
 */
public final class ContentChecks {
    private static final Set<String> TEXT_FIELDS = Set.of("type", "text");
    private static final Set<String> RESOURCE_LINK_FIELDS =
            Set.of("type", "uri", "name", "mimeType", "description", "title");
    private static final Set<String> FORBIDDEN_URI_SCHEMES =
            Set.of("javascript", "vbscript", "data", "file");

    /** Prevents instantiation of this stateless content-validation utility. */
    private ContentChecks() {
        throw new UnsupportedOperationException("ContentChecks cannot be instantiated");
    }

    /**
     * Validates all content blocks, optional structured JSON, declared output schema, and combined
     * 262144-byte serialized result budget for {@code result} against {@code def}.
     *
     * @param def non-null tool definition
     * @param result non-null tool result to validate
     * @throws McpFailure with code {@code BAD_SCHEMA} if {@code def} has an invalid output schema,
     *     or {@code BAD_OUTPUT} if any content, size, or schema constraint fails (trace {@code "local"})
     */
    public static void validateResult(ToolDef def, ToolResult result) {
        if (result.content().size() > ValueChecks.MAX_RESULT_BLOCKS) {
            throw new McpFailure("BAD_OUTPUT", "local");
        }

        for (Block block : result.content()) {
            validateBlock(block);
        }

        ObjectNode structuredNode = null;
        if (result.structuredJson().isPresent()) {
            structuredNode = JsonLimits.parseObject(result.structuredJson().get(), "BAD_OUTPUT");
        }

        if (def.outputSchemaJson().isPresent()) {
            SchemaSet.CompiledSchema outputSchema = SchemaSet.compileOutputSchema(def);
            if (result.outcome() == Outcome.SUCCESS) {
                if (structuredNode == null) {
                    throw new McpFailure("BAD_OUTPUT", "local");
                }
                outputSchema.validate(structuredNode, "BAD_OUTPUT");
            }
        }

        byte[] encoded = encodeLogicalResult(result);
        if (encoded.length > ValueChecks.MAX_RESULT_BYTES) {
            throw new McpFailure("BAD_OUTPUT", "local");
        }
    }

    /**
     * Encodes the shared compact logical {@link ToolResult} representation used to meter the
     * 262144-byte combined result limit.
     *
     * <p>Keys appear in fixed order: {@code outcome}, {@code content} (raw block JSON objects),
     * optional {@code structuredJson} (raw validated JSON object), and optional {@code receiptId}
     * (JSON string), with zero whitespace outside the retained raw values.
     *
     * @param result non-null tool result
     * @return exact compact UTF-8 logical bytes
     */
    public static byte[] encodeLogicalResult(ToolResult result) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        writeAscii(out, "{\"outcome\":\"");
        writeAscii(out, result.outcome().name());
        writeAscii(out, "\",\"content\":[");
        var blocks = result.content();
        for (int i = 0; i < blocks.size(); i++) {
            if (i > 0) {
                out.write(',');
            }
            byte[] rawBlock = blocks.get(i).json().getBytes(StandardCharsets.UTF_8);
            out.writeBytes(rawBlock);
        }
        out.write(']');
        if (result.structuredJson().isPresent()) {
            writeAscii(out, ",\"structuredJson\":");
            out.writeBytes(result.structuredJson().get().getBytes(StandardCharsets.UTF_8));
        }
        if (result.receiptId().isPresent()) {
            writeAscii(out, ",\"receiptId\":\"");
            writeAscii(out, result.receiptId().get());
            out.write('"');
        }
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Validates one content block's strict JSON syntax, matching wire {@code type}, and allowed
     * non-executable field schema.
     *
     * @param block content block to check
     * @throws McpFailure with code {@code BAD_OUTPUT} and trace {@code "local"} on any violation
     */
    private static void validateBlock(Block block) {
        if (!ValueChecks.ALLOWED_BLOCK_TYPES.contains(block.type())) {
            throw new McpFailure("BAD_OUTPUT", "local");
        }
        ObjectNode obj = JsonLimits.parseObject(block.json(), "BAD_OUTPUT");
        JsonNode wireType = obj.get("type");
        if (wireType == null || !wireType.isString() || !block.type().equals(wireType.stringValue())) {
            throw new McpFailure("BAD_OUTPUT", "local");
        }
        if ("text".equals(block.type())) {
            validateTextBlock(obj);
        } else if ("resource_link".equals(block.type())) {
            validateResourceLinkBlock(obj);
        } else {
            throw new McpFailure("BAD_OUTPUT", "local");
        }
    }

    /**
     * Enforces that a {@code text} block contains only {@code type} and a string {@code text} field.
     *
     * @param obj parsed block object
     */
    private static void validateTextBlock(ObjectNode obj) {
        for (var entry : obj.properties()) {
            if (!TEXT_FIELDS.contains(entry.getKey())) {
                throw new McpFailure("BAD_OUTPUT", "local");
            }
        }
        JsonNode textNode = obj.get("text");
        if (textNode == null || !textNode.isString()) {
            throw new McpFailure("BAD_OUTPUT", "local");
        }
    }

    /**
     * Enforces that a {@code resource_link} block carries only inert metadata ({@code type},
     * non-empty safe {@code uri}, non-empty {@code name}, and optional {@code mimeType},
     * {@code description}, or {@code title}) with zero embedded binary or executable payloads.
     *
     * @param obj parsed block object
     */
    private static void validateResourceLinkBlock(ObjectNode obj) {
        for (var entry : obj.properties()) {
            String key = entry.getKey();
            if (!RESOURCE_LINK_FIELDS.contains(key)) {
                throw new McpFailure("BAD_OUTPUT", "local");
            }
            if (!entry.getValue().isString()) {
                throw new McpFailure("BAD_OUTPUT", "local");
            }
        }
        JsonNode uriNode = obj.get("uri");
        JsonNode nameNode = obj.get("name");
        if (uriNode == null || uriNode.stringValue().isEmpty()
                || nameNode == null || nameNode.stringValue().isEmpty()) {
            throw new McpFailure("BAD_OUTPUT", "local");
        }
        validateInertUri(uriNode.stringValue());
        JsonNode descNode = obj.get("description");
        if (descNode != null && ValueChecks.utf8ByteLength(descNode.stringValue()) > ValueChecks.MAX_DESCRIPTION_BYTES) {
            throw new McpFailure("BAD_OUTPUT", "local");
        }
    }

    /**
     * Verifies that a resource link URI is syntactically valid, absolute, free of control
     * characters, and does not use an executable or local-file scheme.
     *
     * @param rawUri candidate resource link URI
     */
    private static void validateInertUri(String rawUri) {
        for (int i = 0; i < rawUri.length(); i++) {
            char c = rawUri.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new McpFailure("BAD_OUTPUT", "local");
            }
        }
        URI parsed;
        try {
            parsed = new URI(rawUri);
        } catch (URISyntaxException ex) {
            throw new McpFailure("BAD_OUTPUT", "local");
        }
        String scheme = parsed.getScheme();
        if (scheme == null || scheme.isEmpty()) {
            throw new McpFailure("BAD_OUTPUT", "local");
        }
        if (FORBIDDEN_URI_SCHEMES.contains(scheme.toLowerCase(Locale.ROOT))) {
            throw new McpFailure("BAD_OUTPUT", "local");
        }
    }

    /**
     * Writes an ASCII literal into {@code out}.
     *
     * @param out target byte buffer
     * @param ascii ASCII string to append
     */
    private static void writeAscii(ByteArrayOutputStream out, String ascii) {
        out.writeBytes(ascii.getBytes(StandardCharsets.US_ASCII));
    }
}
