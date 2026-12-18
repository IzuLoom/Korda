package io.github.izuloom.korda.mcp.internal;

import io.github.izuloom.korda.mcp.McpFailure;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Strict UTF-8 JSON preflight parser enforcing MCP-01 depth, node, string, duplicate-key, trailing
 * data, and exact numeric boundaries before schema validation or SDK coercion.
 *
 * <p>All failures emit sanitized {@link McpFailure} instances with trace {@code "local"} and zero
 * argument text, exception causes, or raw diagnostic details.
 */
public final class JsonLimits {
    /** Maximum permitted JSON container nesting depth counting the root object as depth 1. */
    public static final int MAX_DEPTH = 32;

    /** Maximum permitted JSON value nodes (objects, arrays, and scalars; field names excluded). */
    public static final int MAX_NODES = 4096;

    /** Maximum permitted character length of any numeric token before parsing. */
    public static final int MAX_NUMBER_CHARS = 64;

    /** Maximum permitted magnitude of a decimal exponent before {@link BigDecimal} conversion. */
    public static final int MAX_EXPONENT_ABS = 1024;

    /** Maximum permitted UTF-8 byte length of any single decoded string value or field name. */
    public static final int MAX_STRING_BYTES = 65_536;

    private static final JsonFactory STRICT_FACTORY = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_DEPTH)
                    .maxNumberLength(MAX_NUMBER_CHARS)
                    .maxStringLength(MAX_STRING_BYTES)
                    .maxNameLength(MAX_STRING_BYTES)
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            // The UTF-8 preflight is authoritative, including when raw NULs resemble UTF-16 or UTF-32.
            .disable(TokenStreamFactory.Feature.CHARSET_DETECTION)
            .build();

    private static final JsonNodeFactory NODE_FACTORY = JsonNodeFactory.instance;

    /** Prevents instantiation of this stateless parser utility. */
    private JsonLimits() {
        throw new UnsupportedOperationException("JsonLimits cannot be instantiated");
    }

    /**
     * Strictly decodes raw UTF-8 bytes with malformed and unmappable actions set to REPORT,
     * rejecting empty input, UTF-8 BOMs, and unpaired surrogates.
     *
     * @param bytes raw UTF-8 input bytes
     * @param failureCode allowlisted {@link McpFailure} code thrown on invalid UTF-8
     * @return decoded text guaranteed to be valid UTF-8 without BOM or unpaired surrogates
     * @throws McpFailure with {@code failureCode} and trace {@code "local"} on any encoding error
     */
    public static String decodeStrictUtf8(byte[] bytes, String failureCode) {
        if (bytes == null || bytes.length == 0) {
            throw new McpFailure(failureCode, "local");
        }
        if (bytes.length >= 3
                && bytes[0] == (byte) 0xEF
                && bytes[1] == (byte) 0xBB
                && bytes[2] == (byte) 0xBF) {
            throw new McpFailure(failureCode, "local");
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer chars = decoder.decode(ByteBuffer.wrap(bytes));
            String decoded = chars.toString();
            if (ValueChecks.hasUnpairedSurrogate(decoded)) {
                throw new McpFailure(failureCode, "local");
            }
            return decoded;
        } catch (CharacterCodingException ex) {
            throw new McpFailure(failureCode, "local");
        }
    }

    /**
     * Parses a strict UTF-8 JSON document and requires the root value to be a JSON object.
     *
     * @param json candidate JSON string
     * @param failureCode allowlisted {@link McpFailure} code to raise on any violation
     * @return validated immutable-semantics {@link ObjectNode}
     * @throws McpFailure with {@code failureCode} and trace {@code "local"} if parsing fails,
     *     limits are exceeded, or the root value is not a JSON object
     */
    public static ObjectNode parseObject(String json, String failureCode) {
        JsonNode root = parseValue(json, failureCode);
        if (!(root instanceof ObjectNode objectNode)) {
            throw new McpFailure(failureCode, "local");
        }
        return objectNode;
    }

    /**
     * Parses a single strict UTF-8 JSON value enforcing all MCP-01 token, depth, node, duplicate
     * key, surrogate, trailing-data, and exact numeric constraints.
     *
     * @param json candidate JSON text
     * @param failureCode allowlisted {@link McpFailure} code to raise on any violation
     * @return parsed {@link JsonNode} with exact numeric representations
     * @throws McpFailure with {@code failureCode} and trace {@code "local"} on any violation
     */
    public static JsonNode parseValue(String json, String failureCode) {
        if (json == null || json.isEmpty() || json.charAt(0) == '\uFEFF') {
            throw new McpFailure(failureCode, "local");
        }
        if (ValueChecks.hasUnpairedSurrogate(json)) {
            throw new McpFailure(failureCode, "local");
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        return parseUtf8Bytes(bytes, failureCode);
    }

    /**
     * Parses a single strict UTF-8 JSON value directly from UTF-8 bytes after strict UTF-8 validation.
     *
     * @param bytes raw UTF-8 JSON bytes
     * @param failureCode allowlisted {@link McpFailure} code to raise on any violation
     * @return parsed {@link JsonNode}
     * @throws McpFailure with {@code failureCode} and trace {@code "local"} on any violation
     */
    public static JsonNode parseUtf8Bytes(byte[] bytes, String failureCode) {
        decodeStrictUtf8(bytes, failureCode);
        try (JsonParser parser = STRICT_FACTORY.createParser(ObjectReadContext.empty(), bytes)) {
            JsonToken first = parser.nextToken();
            if (first == null) {
                throw new McpFailure(failureCode, "local");
            }
            int[] nodes = new int[1];
            JsonNode root = readNode(parser, first, 0, nodes, failureCode);
            if (parser.nextToken() != null) {
                throw new McpFailure(failureCode, "local");
            }
            return root;
        } catch (McpFailure failure) {
            throw failure;
        } catch (RuntimeException ex) {
            throw new McpFailure(failureCode, "local");
        }
    }

    /**
     * Recursively reads one JSON node while enforcing depth, node count, duplicate key, string,
     * and exact numeric bounds.
     *
     * @param parser active strict Jackson parser
     * @param token current token
     * @param depth current container nesting depth prior to this node
     * @param nodes single-element mutable node counter
     * @param failureCode failure code to emit on any violation
     * @return parsed {@link JsonNode}
     */
    private static JsonNode readNode(
            JsonParser parser,
            JsonToken token,
            int depth,
            int[] nodes,
            String failureCode) {
        nodes[0]++;
        if (nodes[0] > MAX_NODES) {
            throw new McpFailure(failureCode, "local");
        }
        return switch (token) {
            case START_OBJECT -> readObject(parser, depth + 1, nodes, failureCode);
            case START_ARRAY -> readArray(parser, depth + 1, nodes, failureCode);
            case VALUE_STRING -> readStringNode(parser, failureCode);
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> readExactNumberNode(parser, failureCode);
            case VALUE_TRUE -> NODE_FACTORY.booleanNode(true);
            case VALUE_FALSE -> NODE_FACTORY.booleanNode(false);
            case VALUE_NULL -> NODE_FACTORY.nullNode();
            default -> throw new McpFailure(failureCode, "local");
        };
    }

    /**
     * Reads a JSON object node enforcing container depth, unique keys, and key UTF-8 bounds.
     *
     * @param parser active strict parser positioned at {@code START_OBJECT}
     * @param depth nesting depth of this object (root is 1)
     * @param nodes single-element node counter
     * @param failureCode failure code to emit on any violation
     * @return populated {@link ObjectNode}
     */
    private static ObjectNode readObject(
            JsonParser parser,
            int depth,
            int[] nodes,
            String failureCode) {
        if (depth > MAX_DEPTH) {
            throw new McpFailure(failureCode, "local");
        }
        ObjectNode object = NODE_FACTORY.objectNode();
        while (true) {
            JsonToken next = parser.nextToken();
            if (next == null) {
                throw new McpFailure(failureCode, "local");
            }
            if (next == JsonToken.END_OBJECT) {
                return object;
            }
            if (next != JsonToken.PROPERTY_NAME) {
                throw new McpFailure(failureCode, "local");
            }
            String fieldName = parser.currentName();
            validateStringValue(fieldName, failureCode);
            if (object.has(fieldName)) {
                throw new McpFailure(failureCode, "local");
            }
            JsonToken valueToken = parser.nextToken();
            if (valueToken == null) {
                throw new McpFailure(failureCode, "local");
            }
            object.set(fieldName, readNode(parser, valueToken, depth, nodes, failureCode));
        }
    }

    /**
     * Reads a JSON array node enforcing container depth and element accounting.
     *
     * @param parser active strict parser positioned at {@code START_ARRAY}
     * @param depth nesting depth of this array (root is 1)
     * @param nodes single-element node counter
     * @param failureCode failure code to emit on any violation
     * @return populated {@link ArrayNode}
     */
    private static ArrayNode readArray(
            JsonParser parser,
            int depth,
            int[] nodes,
            String failureCode) {
        if (depth > MAX_DEPTH) {
            throw new McpFailure(failureCode, "local");
        }
        ArrayNode array = NODE_FACTORY.arrayNode();
        while (true) {
            JsonToken next = parser.nextToken();
            if (next == null) {
                throw new McpFailure(failureCode, "local");
            }
            if (next == JsonToken.END_ARRAY) {
                return array;
            }
            array.add(readNode(parser, next, depth, nodes, failureCode));
        }
    }

    /**
     * Reads a JSON string token and checks decoded surrogates and the 64 KiB UTF-8 byte cap.
     *
     * @param parser active strict parser positioned at {@code VALUE_STRING}
     * @param failureCode failure code to emit on any violation
     * @return validated {@link JsonNode} string value
     */
    private static JsonNode readStringNode(JsonParser parser, String failureCode) {
        String text = parser.getString();
        validateStringValue(text, failureCode);
        return NODE_FACTORY.stringNode(text);
    }

    /**
     * Validates a decoded string value or property name for surrogate integrity and 64 KiB UTF-8 bound.
     *
     * @param text decoded string value
     * @param failureCode failure code to emit on violation
     */
    private static void validateStringValue(String text, String failureCode) {
        if (text == null || ValueChecks.hasUnpairedSurrogate(text)) {
            throw new McpFailure(failureCode, "local");
        }
        if (ValueChecks.utf8ByteLength(text) > MAX_STRING_BYTES) {
            throw new McpFailure(failureCode, "local");
        }
    }

    /**
     * Parses a numeric token strictly from its raw lexeme, enforcing the 64-character token cap,
     * the {@code +-1024} exponent cap, and lossless double round-trip parity for fractional or
     * exponent forms before constructing an exact {@link BigInteger} or {@link BigDecimal} node.
     *
     * @param parser active strict parser positioned at a numeric token
     * @param failureCode failure code to emit on any precision loss or syntax violation
     * @return exact numeric {@link JsonNode}
     */
    private static JsonNode readExactNumberNode(JsonParser parser, String failureCode) {
        String raw = parser.getString();
        if (raw == null || raw.isEmpty() || raw.length() > MAX_NUMBER_CHARS) {
            throw new McpFailure(failureCode, "local");
        }
        boolean hasFractionOrExponent = raw.indexOf('.') >= 0
                || raw.indexOf('e') >= 0
                || raw.indexOf('E') >= 0;
        if (!hasFractionOrExponent) {
            try {
                BigInteger exactInt = new BigInteger(raw);
                return NODE_FACTORY.numberNode(exactInt);
            } catch (NumberFormatException ex) {
                throw new McpFailure(failureCode, "local");
            }
        }
        validateExponentBound(raw, failureCode);
        BigDecimal exact;
        try {
            exact = new BigDecimal(raw);
        } catch (NumberFormatException ex) {
            throw new McpFailure(failureCode, "local");
        }
        double asDouble = exact.doubleValue();
        if (!Double.isFinite(asDouble)) {
            throw new McpFailure(failureCode, "local");
        }
        if (BigDecimal.valueOf(asDouble).compareTo(exact) != 0) {
            throw new McpFailure(failureCode, "local");
        }
        BigDecimal normalized = exact.stripTrailingZeros();
        if (normalized.scale() <= 0) {
            try {
                return NODE_FACTORY.numberNode(normalized.toBigIntegerExact());
            } catch (ArithmeticException ex) {
                throw new McpFailure(failureCode, "local");
            }
        }
        return NODE_FACTORY.numberNode(exact);
    }

    /**
     * Inspects any scientific-notation exponent in {@code raw} prior to {@link BigDecimal}
     * construction and rejects magnitudes exceeding {@link #MAX_EXPONENT_ABS}.
     *
     * @param raw raw JSON numeric token
     * @param failureCode failure code to emit if the exponent is malformed or out of range
     */
    private static void validateExponentBound(String raw, String failureCode) {
        int expIdx = raw.indexOf('e');
        if (expIdx < 0) {
            expIdx = raw.indexOf('E');
        }
        if (expIdx < 0) {
            return;
        }
        String expPart = raw.substring(expIdx + 1);
        if (expPart.isEmpty()) {
            throw new McpFailure(failureCode, "local");
        }
        try {
            long expVal = Long.parseLong(expPart);
            if (Math.abs(expVal) > MAX_EXPONENT_ABS) {
                throw new McpFailure(failureCode, "local");
            }
        } catch (NumberFormatException ex) {
            throw new McpFailure(failureCode, "local");
        }
    }

    /**
     * Converts any numeric {@link JsonNode} to its exact {@link BigDecimal} value.
     *
     * @param node numeric JSON node
     * @return exact decimal representation
     */
    public static BigDecimal toBigDecimal(JsonNode node) {
        if (node.isBigInteger()) {
            return new BigDecimal(node.bigIntegerValue());
        }
        if (node.isIntegralNumber()) {
            return BigDecimal.valueOf(node.longValue());
        }
        return node.decimalValue();
    }

    /**
     * Tests whether a numeric {@link JsonNode} represents a mathematical integer.
     *
     * @param node JSON node to inspect
     * @return {@code true} if {@code node} is numeric and has zero fractional part
     */
    public static boolean isMathematicalInteger(JsonNode node) {
        if (!node.isNumber()) {
            return false;
        }
        if (node.isIntegralNumber()) {
            return true;
        }
        return node.decimalValue().stripTrailingZeros().scale() <= 0;
    }

    /**
     * Compares two JSON nodes for structural equality using mathematical numeric equivalence
     * (so {@code 1}, {@code 1.0}, and {@code 1e0} are equal).
     *
     * @param left first node
     * @param right second node
     * @return {@code true} if both nodes represent equal JSON values mathematically
     */
    public static boolean mathematicallyEqual(JsonNode left, JsonNode right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (left.isNumber() && right.isNumber()) {
            return toBigDecimal(left).compareTo(toBigDecimal(right)) == 0;
        }
        if (left.getNodeType() != right.getNodeType()) {
            return false;
        }
        if (left.isArray()) {
            if (left.size() != right.size()) {
                return false;
            }
            for (int i = 0; i < left.size(); i++) {
                if (!mathematicallyEqual(left.get(i), right.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (left.isObject()) {
            if (left.size() != right.size()) {
                return false;
            }
            for (var entry : left.properties()) {
                JsonNode otherVal = right.get(entry.getKey());
                if (otherVal == null || !mathematicallyEqual(entry.getValue(), otherVal)) {
                    return false;
                }
            }
            return true;
        }
        return left.equals(right);
    }
}
