package io.github.izuloom.korda.mcp.internal;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.ToolDef;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Offline JSON Schema 2020-12 subset validator and bounded 256-entry LRU compiled-schema cache.
 *
 * <p>Enforces the exact 14-keyword MCP-01 schema subset prior to NetworkNT compilation, forbids
 * external schema resolution, formats, regex patterns, and custom header extensions, and caches
 * immutable compiled validators per defining class loader keyed by direction and exact UTF-8
 * schema SHA-256 digest.
 */
public final class SchemaSet {
    /** Maximum number of compiled schemas retained per defining class loader. */
    public static final int MAX_CACHE_ENTRIES = 256;

    private static final Set<String> ALLOWED_KEYWORDS = Set.of(
            "type",
            "properties",
            "required",
            "items",
            "enum",
            "const",
            "minimum",
            "maximum",
            "minLength",
            "maxLength",
            "minItems",
            "maxItems",
            "additionalProperties",
            "description");

    private static final Set<String> ALLOWED_TYPES =
            Set.of("object", "array", "integer", "number", "boolean", "string");

    private static final Set<String> OBJECT_ONLY = Set.of("properties", "required", "additionalProperties");
    private static final Set<String> ARRAY_ONLY = Set.of("items", "minItems", "maxItems");
    private static final Set<String> STRING_ONLY = Set.of("minLength", "maxLength");
    private static final Set<String> NUMBER_ONLY = Set.of("minimum", "maximum");

    private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(
            SpecificationVersion.DRAFT_2020_12,
            builder -> builder
                    .schemaCacheEnabled(false)
                    .schemaRegistryConfig(SchemaRegistryConfig.builder()
                            .locale(Locale.ROOT)
                            .typeLoose(false)
                            .build()));

    private static final Object CACHE_LOCK = new Object();
    private static final LinkedHashMap<String, CompiledSchema> CACHE =
            new LinkedHashMap<>(MAX_CACHE_ENTRIES, 0.75f, true);

    /** Prevents instantiation of this static schema registry. */
    private SchemaSet() {
        throw new UnsupportedOperationException("SchemaSet cannot be instantiated");
    }

    /**
     * Immutable compiled offline JSON Schema validator backed by NetworkNT 3.0.8.
     */
    public static final class CompiledSchema {
        private final Schema schema;

        /**
         * Wraps a validated offline NetworkNT {@link Schema}.
         *
         * @param schema compiled NetworkNT schema instance
         */
        private CompiledSchema(Schema schema) {
            this.schema = schema;
        }

        /**
         * Validates {@code instance} against this compiled schema without leaking validator
         * paths, messages, or exception causes.
         *
         * @param instance strictly parsed JSON node to validate
         * @param failureCode allowlisted {@link McpFailure} code thrown on validation failure
         * @throws McpFailure with {@code failureCode} and trace {@code "local"} if validation fails
         */
        public void validate(JsonNode instance, String failureCode) {
            List<Error> errors;
            try {
                errors = schema.validate(instance);
            } catch (RuntimeException ex) {
                throw new McpFailure(failureCode, "local");
            }
            if (!errors.isEmpty()) {
                throw new McpFailure(failureCode, "local");
            }
        }
    }

    /**
     * Validates both the input schema and any declared output schema of {@code def}.
     *
     * @param def non-null tool definition
     * @throws McpFailure with code {@code BAD_SCHEMA} and trace {@code "local"} on any violation
     */
    public static void validateDefinition(ToolDef def) {
        compileSchema("input", def.inputSchemaJson());
        if (def.outputSchemaJson().isPresent()) {
            compileSchema("output", def.outputSchemaJson().get());
        }
    }

    /**
     * Returns the cached or freshly compiled input schema validator for {@code def}.
     *
     * @param def non-null tool definition
     * @return compiled input schema validator
     * @throws McpFailure with code {@code BAD_SCHEMA} and trace {@code "local"} if invalid
     */
    public static CompiledSchema compileInputSchema(ToolDef def) {
        return compileSchema("input", def.inputSchemaJson());
    }

    /**
     * Returns the cached or freshly compiled output schema validator for {@code def}.
     *
     * @param def non-null tool definition with a present output schema
     * @return compiled output schema validator
     * @throws McpFailure with code {@code BAD_SCHEMA} and trace {@code "local"} if invalid
     */
    public static CompiledSchema compileOutputSchema(ToolDef def) {
        if (def.outputSchemaJson().isEmpty()) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
        return compileSchema("output", def.outputSchemaJson().get());
    }

    /**
     * Computes the canonical unversioned tool version digest: lowercase hex SHA-256 of the
     * unsigned 32-bit big-endian length-prefixed UTF-8 input schema followed by the length-prefixed
     * UTF-8 output schema (or four zero bytes when absent).
     *
     * @param inputSchemaJson exact input schema UTF-8 string
     * @param outputSchemaJson optional exact output schema UTF-8 string
     * @return 64-character lowercase hexadecimal SHA-256 version token
     */
    public static String framedSchemaVersion(String inputSchemaJson, Optional<String> outputSchemaJson) {
        byte[] inBytes = inputSchemaJson.getBytes(StandardCharsets.UTF_8);
        byte[] outBytes = outputSchemaJson.map(s -> s.getBytes(StandardCharsets.UTF_8)).orElse(null);
        MessageDigest md = sha256Digest();
        updateUint32Be(md, inBytes.length);
        md.update(inBytes);
        if (outBytes == null) {
            updateUint32Be(md, 0);
        } else {
            updateUint32Be(md, outBytes.length);
            md.update(outBytes);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /**
     * Returns the current number of entries held in the bounded compiled-schema cache.
     *
     * @return current cache occupancy (at most {@link #MAX_CACHE_ENTRIES})
     */
    public static int cacheSize() {
        synchronized (CACHE_LOCK) {
            return CACHE.size();
        }
    }

    /**
     * Compiles or retrieves an offline schema validator for the given direction and exact JSON.
     *
     * @param direction {@code "input"} or {@code "output"}
     * @param schemaJson exact schema UTF-8 text
     * @return immutable compiled schema
     */
    private static CompiledSchema compileSchema(String direction, String schemaJson) {
        byte[] utf8 = schemaJson.getBytes(StandardCharsets.UTF_8);
        if (utf8.length == 0 || utf8.length > ValueChecks.MAX_SCHEMA_BYTES) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
        String cacheKey = direction + ":" + HexFormat.of().formatHex(sha256Digest().digest(utf8));
        synchronized (CACHE_LOCK) {
            CompiledSchema existing = CACHE.get(cacheKey);
            if (existing != null) {
                return existing;
            }
        }

        // Parse, walk vocabulary, and compile strictly outside the cache lock.
        ObjectNode root = JsonLimits.parseObject(schemaJson, "BAD_SCHEMA");
        validateSchemaNode(root, true);

        CompiledSchema compiled;
        try {
            Schema schema = REGISTRY.getSchema(root);
            schema.initializeValidators();
            compiled = new CompiledSchema(schema);
        } catch (RuntimeException ex) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }

        synchronized (CACHE_LOCK) {
            CompiledSchema existing = CACHE.get(cacheKey);
            if (existing != null) {
                return existing;
            }
            CACHE.put(cacheKey, compiled);
            while (CACHE.size() > MAX_CACHE_ENTRIES) {
                Iterator<Map.Entry<String, CompiledSchema>> it = CACHE.entrySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            return compiled;
        }
    }

    /**
     * Recursively validates one schema object against the bounded 14-keyword MCP-01 subset.
     *
     * @param node candidate schema node
     * @param requireObjectRoot whether this node is a tool schema root requiring {@code type: "object"}
     */
    private static void validateSchemaNode(JsonNode node, boolean requireObjectRoot) {
        if (!(node instanceof ObjectNode obj)) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
        for (var entry : obj.properties()) {
            if (!ALLOWED_KEYWORDS.contains(entry.getKey())) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
        }
        JsonNode typeNode = obj.get("type");
        if (typeNode == null || !typeNode.isString()) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
        String type = typeNode.stringValue();
        if (!ALLOWED_TYPES.contains(type)) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
        if (requireObjectRoot && !"object".equals(type)) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }

        JsonNode descNode = obj.get("description");
        if (descNode != null) {
            if (!descNode.isString()
                    || ValueChecks.utf8ByteLength(descNode.stringValue()) > ValueChecks.MAX_DESCRIPTION_BYTES) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
        }

        rejectForeignTypeKeywords(obj, type);

        switch (type) {
            case "object" -> validateObjectSchema(obj);
            case "array" -> validateArraySchema(obj);
            case "string" -> validateStringSchema(obj);
            case "integer", "number" -> validateNumericSchema(obj, "integer".equals(type));
            case "boolean" -> {
                // No type-specific bounds beyond enum/const.
            }
            default -> throw new McpFailure("BAD_SCHEMA", "local");
        }

        validateEnumAndConst(obj, type);
    }

    /**
     * Rejects any schema keyword that does not apply to the declared {@code type}.
     *
     * @param obj schema object
     * @param type declared JSON Schema primitive type
     */
    private static void rejectForeignTypeKeywords(ObjectNode obj, String type) {
        for (var entry : obj.properties()) {
            String key = entry.getKey();
            if (OBJECT_ONLY.contains(key) && !"object".equals(type)) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
            if (ARRAY_ONLY.contains(key) && !"array".equals(type)) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
            if (STRING_ONLY.contains(key) && !"string".equals(type)) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
            if (NUMBER_ONLY.contains(key) && !"integer".equals(type) && !"number".equals(type)) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
        }
    }

    /**
     * Validates {@code properties}, {@code required}, and {@code additionalProperties} on an
     * object schema node.
     *
     * @param obj object schema node
     */
    private static void validateObjectSchema(ObjectNode obj) {
        Set<String> declaredProperties = new HashSet<>();
        JsonNode propsNode = obj.get("properties");
        if (propsNode != null) {
            if (!(propsNode instanceof ObjectNode propsObj)) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
            for (var entry : propsObj.properties()) {
                declaredProperties.add(entry.getKey());
                validateSchemaNode(entry.getValue(), false);
            }
        }

        JsonNode reqNode = obj.get("required");
        if (reqNode != null) {
            if (!(reqNode instanceof ArrayNode reqArr)) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
            Set<String> seenReq = new HashSet<>();
            for (int i = 0; i < reqArr.size(); i++) {
                JsonNode item = reqArr.get(i);
                if (!item.isString()) {
                    throw new McpFailure("BAD_SCHEMA", "local");
                }
                String reqName = item.stringValue();
                if (!seenReq.add(reqName) || !declaredProperties.contains(reqName)) {
                    throw new McpFailure("BAD_SCHEMA", "local");
                }
            }
        }

        JsonNode addPropsNode = obj.get("additionalProperties");
        if (addPropsNode != null && !addPropsNode.isBoolean()) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
    }

    /**
     * Validates {@code items} (mandatory), {@code minItems}, and {@code maxItems} on an array schema.
     *
     * @param obj array schema node
     */
    private static void validateArraySchema(ObjectNode obj) {
        JsonNode itemsNode = obj.get("items");
        if (itemsNode == null) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
        validateSchemaNode(itemsNode, false);

        Integer minItems = readNonNegativeIntBound(obj.get("minItems"));
        Integer maxItems = readNonNegativeIntBound(obj.get("maxItems"));
        if (minItems != null && maxItems != null && minItems > maxItems) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
    }

    /**
     * Validates {@code minLength} and {@code maxLength} on a string schema.
     *
     * @param obj string schema node
     */
    private static void validateStringSchema(ObjectNode obj) {
        Integer minLength = readNonNegativeIntBound(obj.get("minLength"));
        Integer maxLength = readNonNegativeIntBound(obj.get("maxLength"));
        if (minLength != null && maxLength != null && minLength > maxLength) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
    }

    /**
     * Validates {@code minimum} and {@code maximum} on an integer or number schema, rejecting
     * non-numeric or contradictory bounds.
     *
     * @param obj numeric schema node
     * @param isInteger whether the declared schema type is {@code "integer"}
     */
    private static void validateNumericSchema(ObjectNode obj, boolean isInteger) {
        JsonNode minNode = obj.get("minimum");
        JsonNode maxNode = obj.get("maximum");
        BigDecimal min = null;
        BigDecimal max = null;
        if (minNode != null) {
            if (!minNode.isNumber()) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
            min = JsonLimits.toBigDecimal(minNode);
        }
        if (maxNode != null) {
            if (!maxNode.isNumber()) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
            max = JsonLimits.toBigDecimal(maxNode);
        }
        if (min != null && max != null) {
            if (min.compareTo(max) > 0) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
            if (isInteger) {
                BigInteger ceilMin = min.setScale(0, RoundingMode.CEILING).toBigInteger();
                BigInteger floorMax = max.setScale(0, RoundingMode.FLOOR).toBigInteger();
                if (ceilMin.compareTo(floorMax) > 0) {
                    throw new McpFailure("BAD_SCHEMA", "local");
                }
            }
        }
    }

    /**
     * Validates {@code enum} (non-empty, type-consistent, mathematically unique) and {@code const}
     * (type-consistent and non-contradictory with {@code enum}).
     *
     * @param obj schema node
     * @param type declared JSON Schema primitive type
     */
    private static void validateEnumAndConst(ObjectNode obj, String type) {
        List<JsonNode> enumValues = null;
        JsonNode enumNode = obj.get("enum");
        if (enumNode != null) {
            if (!(enumNode instanceof ArrayNode arr) || arr.isEmpty()) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
            enumValues = new ArrayList<>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                JsonNode candidate = arr.get(i);
                if (!matchesDeclaredType(candidate, type)) {
                    throw new McpFailure("BAD_SCHEMA", "local");
                }
                for (JsonNode prior : enumValues) {
                    if (JsonLimits.mathematicallyEqual(prior, candidate)) {
                        throw new McpFailure("BAD_SCHEMA", "local");
                    }
                }
                enumValues.add(candidate);
            }
        }

        JsonNode constNode = obj.get("const");
        if (constNode != null) {
            if (!matchesDeclaredType(constNode, type)) {
                throw new McpFailure("BAD_SCHEMA", "local");
            }
            if (enumValues != null) {
                boolean matched = false;
                for (JsonNode allowed : enumValues) {
                    if (JsonLimits.mathematicallyEqual(allowed, constNode)) {
                        matched = true;
                        break;
                    }
                }
                if (!matched) {
                    throw new McpFailure("BAD_SCHEMA", "local");
                }
            }
        }
    }

    /**
     * Checks whether {@code value} satisfies the declared JSON Schema primitive {@code type}.
     *
     * @param value candidate JSON value
     * @param type declared schema type string
     * @return {@code true} if {@code value} conforms to {@code type}
     */
    private static boolean matchesDeclaredType(JsonNode value, String type) {
        return switch (type) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isString();
            case "boolean" -> value.isBoolean();
            case "integer" -> JsonLimits.isMathematicalInteger(value);
            case "number" -> value.isNumber();
            default -> false;
        };
    }

    /**
     * Parses an optional nonnegative integer size constraint ({@code minLength}, {@code maxLength},
     * {@code minItems}, or {@code maxItems}).
     *
     * @param node optional constraint node
     * @return integer bound, or {@code null} if {@code node} is absent
     */
    private static Integer readNonNegativeIntBound(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (!JsonLimits.isMathematicalInteger(node)) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
        BigInteger val = JsonLimits.toBigDecimal(node).toBigIntegerExact();
        if (val.signum() < 0 || val.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
            throw new McpFailure("BAD_SCHEMA", "local");
        }
        return val.intValueExact();
    }

    /**
     * Creates a fresh SHA-256 {@link MessageDigest} instance.
     *
     * @return SHA-256 digest instance
     */
    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Feeds an unsigned 32-bit big-endian integer into {@code md}.
     *
     * @param md target message digest
     * @param length nonnegative byte count
     */
    private static void updateUint32Be(MessageDigest md, int length) {
        md.update((byte) ((length >>> 24) & 0xFF));
        md.update((byte) ((length >>> 16) & 0xFF));
        md.update((byte) ((length >>> 8) & 0xFF));
        md.update((byte) (length & 0xFF));
    }
}
