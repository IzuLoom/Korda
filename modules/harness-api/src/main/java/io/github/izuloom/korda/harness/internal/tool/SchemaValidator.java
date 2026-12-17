package io.github.izuloom.korda.harness.internal.tool;

import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Validator for the HNS-01 v1 closed JSON object schema dialect and strict JSON instances.
 *
 * <p>Rejects external references ({@code $ref}), unknown {@code $schema} dialects, combinators,
 * pattern properties, non-object root schemas, and invalid instance values.</p>
 */
public final class SchemaValidator {
    private static final Set<String> SUPPORTED_DIALECTS = Set.of(
            "https://json-schema.org/draft/2020-12/schema",
            "https://json-schema.org/draft/2019-09/schema",
            "http://json-schema.org/draft-07/schema#",
            "http://json-schema.org/draft-07/schema",
            "urn:korda:schema:v1");

    private static final Set<String> SUPPORTED_TYPES = Set.of(
            "object", "array", "string", "integer", "number", "boolean", "null");

    private static final Set<String> FORBIDDEN_KEYWORDS = Set.of(
            "$ref", "$dynamicRef", "$recursiveRef", "$defs", "definitions",
            "oneOf", "anyOf", "allOf", "not", "if", "then", "else",
            "patternProperties", "dependencies", "dependentSchemas", "dependentRequired");

    private static final Set<String> ALLOWED_KEYWORDS = Set.of(
            "$schema", "$id", "title", "description", "type", "properties",
            "required", "additionalProperties", "items", "enum",
            "minLength", "maxLength", "minimum", "maximum",
            "minItems", "maxItems", "default", "const");

    /** Prevents instantiation of this static utility class. */
    private SchemaValidator() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Validates that {@code schemaJson} is a well-formed HNS-01 v1 closed JSON object schema.
     *
     * @param schemaJson literal UTF-8 JSON schema declaration
     * @return the parsed root schema map
     * @throws NullPointerException if {@code schemaJson} is null
     * @throws IllegalArgumentException if the schema is malformed or uses unsupported features/dialects
     */
    public static Map<String, Object> validateSchema(String schemaJson) {
        Validation.requireNonNull(schemaJson, "schemaJson");
        Object parsed = CanonicalJson.parseStrict(schemaJson, CanonicalJson.DEFAULT_MAX_BYTES, CanonicalJson.DEFAULT_MAX_DEPTH);
        if (!(parsed instanceof Map<?, ?> rawRoot)) {
            throw new IllegalArgumentException("Tool schema root must be a JSON object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> root = (Map<String, Object>) rawRoot;
        if (root.containsKey("$schema")) {
            Object dialect = root.get("$schema");
            if (!(dialect instanceof String s) || !SUPPORTED_DIALECTS.contains(s)) {
                throw new IllegalArgumentException("Unsupported JSON schema dialect");
            }
        }
        Object rootType = root.get("type");
        if (!"object".equals(rootType)) {
            throw new IllegalArgumentException("Tool schema root must declare type \"object\"");
        }
        validateSubschema(root, 0);
        return root;
    }

    /**
     * Validates a parsed strict JSON {@code instance} against a validated {@code schema}.
     *
     * @param schema validated schema map
     * @param instance parsed JSON value
     * @throws IllegalArgumentException if {@code instance} violates the schema
     */
    public static void validateInstance(Map<String, Object> schema, Object instance) {
        Validation.requireNonNull(schema, "schema");
        validateNode(schema, instance, "$");
    }

    /**
     * Recursively validates a schema node against the restricted v1 closed-object profile.
     *
     * @param schema schema node map
     * @param depth current recursion depth
     */
    @SuppressWarnings("unchecked")
    private static void validateSubschema(Map<String, Object> schema, int depth) {
        if (depth > CanonicalJson.DEFAULT_MAX_DEPTH) {
            throw new IllegalArgumentException("Schema nesting exceeds maximum depth");
        }
        for (String key : schema.keySet()) {
            if (FORBIDDEN_KEYWORDS.contains(key) || !ALLOWED_KEYWORDS.contains(key)) {
                throw new IllegalArgumentException("Unsupported schema keyword: " + key);
            }
        }
        if (schema.containsKey("type")) {
            Object t = schema.get("type");
            if (!(t instanceof String ts) || !SUPPORTED_TYPES.contains(ts)) {
                throw new IllegalArgumentException("Unsupported schema type: " + t);
            }
        }
        if (schema.containsKey("additionalProperties")) {
            if (!(schema.get("additionalProperties") instanceof Boolean)) {
                throw new IllegalArgumentException("additionalProperties must be a boolean");
            }
        }
        if (schema.containsKey("properties")) {
            Object propsObj = schema.get("properties");
            if (!(propsObj instanceof Map<?, ?> props)) {
                throw new IllegalArgumentException("properties must be a JSON object");
            }
            for (Map.Entry<?, ?> e : props.entrySet()) {
                if (!(e.getValue() instanceof Map<?, ?> sub)) {
                    throw new IllegalArgumentException("Property schema must be a JSON object");
                }
                validateSubschema((Map<String, Object>) sub, depth + 1);
            }
        }
        if (schema.containsKey("required")) {
            Object reqObj = schema.get("required");
            if (!(reqObj instanceof List<?> reqList)) {
                throw new IllegalArgumentException("required must be a JSON array");
            }
            for (Object item : reqList) {
                if (!(item instanceof String)) {
                    throw new IllegalArgumentException("required entries must be strings");
                }
            }
        }
        if (schema.containsKey("items")) {
            Object itemsObj = schema.get("items");
            if (!(itemsObj instanceof Map<?, ?> itemSchema)) {
                throw new IllegalArgumentException("items must be a JSON object schema");
            }
            validateSubschema((Map<String, Object>) itemSchema, depth + 1);
        }
        if (schema.containsKey("enum")) {
            Object enumObj = schema.get("enum");
            if (!(enumObj instanceof List<?> enumList) || enumList.isEmpty()) {
                throw new IllegalArgumentException("enum must be a non-empty JSON array");
            }
        }
        validateOptionalNonNegativeInt(schema, "minLength");
        validateOptionalNonNegativeInt(schema, "maxLength");
        validateOptionalNonNegativeInt(schema, "minItems");
        validateOptionalNonNegativeInt(schema, "maxItems");
        validateOptionalNumber(schema, "minimum");
        validateOptionalNumber(schema, "maximum");
    }

    /**
     * Validates a JSON instance node against a schema node.
     *
     * @param schema schema node
     * @param value instance value
     * @param path JSON path for safe error diagnostics
     */
    @SuppressWarnings("unchecked")
    private static void validateNode(Map<String, Object> schema, Object value, String path) {
        if (schema.containsKey("enum")) {
            List<?> allowed = (List<?>) schema.get("enum");
            boolean matched = false;
            for (Object candidate : allowed) {
                if (jsonEquals(candidate, value)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                throw new IllegalArgumentException("Value at " + path + " does not match enum constraint");
            }
        }
        if (schema.containsKey("const")) {
            if (!jsonEquals(schema.get("const"), value)) {
                throw new IllegalArgumentException("Value at " + path + " does not match const constraint");
            }
        }
        if (schema.containsKey("type")) {
            String type = (String) schema.get("type");
            if (!matchesType(type, value)) {
                throw new IllegalArgumentException("Value at " + path + " does not match required type " + type);
            }
        }
        if (value instanceof Map<?, ?> rawObj) {
            Map<String, Object> obj = (Map<String, Object>) rawObj;
            if (schema.containsKey("required")) {
                for (Object reqKey : (List<?>) schema.get("required")) {
                    if (!obj.containsKey(reqKey)) {
                        throw new IllegalArgumentException("Missing required property at " + path + "." + reqKey);
                    }
                }
            }
            Map<String, Object> props = schema.containsKey("properties")
                    ? (Map<String, Object>) schema.get("properties")
                    : Map.of();
            boolean allowAdditional = !schema.containsKey("additionalProperties")
                    || Boolean.TRUE.equals(schema.get("additionalProperties"));
            for (Map.Entry<String, Object> entry : obj.entrySet()) {
                String k = entry.getKey();
                if (props.containsKey(k)) {
                    validateNode((Map<String, Object>) props.get(k), entry.getValue(), path + "." + k);
                } else if (!allowAdditional) {
                    throw new IllegalArgumentException("Additional property forbidden at " + path + "." + k);
                }
            }
        } else if (value instanceof List<?> list) {
            if (schema.containsKey("minItems")) {
                int min = ((BigDecimal) schema.get("minItems")).intValueExact();
                if (list.size() < min) {
                    throw new IllegalArgumentException("Array at " + path + " shorter than minItems");
                }
            }
            if (schema.containsKey("maxItems")) {
                int max = ((BigDecimal) schema.get("maxItems")).intValueExact();
                if (list.size() > max) {
                    throw new IllegalArgumentException("Array at " + path + " longer than maxItems");
                }
            }
            if (schema.containsKey("items")) {
                Map<String, Object> itemSchema = (Map<String, Object>) schema.get("items");
                for (int i = 0; i < list.size(); i++) {
                    validateNode(itemSchema, list.get(i), path + "[" + i + "]");
                }
            }
        } else if (value instanceof String s) {
            int scalars = Validation.scalarCount(s);
            if (schema.containsKey("minLength")) {
                int min = ((BigDecimal) schema.get("minLength")).intValueExact();
                if (scalars < min) {
                    throw new IllegalArgumentException("String at " + path + " shorter than minLength");
                }
            }
            if (schema.containsKey("maxLength")) {
                int max = ((BigDecimal) schema.get("maxLength")).intValueExact();
                if (scalars > max) {
                    throw new IllegalArgumentException("String at " + path + " longer than maxLength");
                }
            }
        } else if (value instanceof BigDecimal num) {
            if (schema.containsKey("minimum")) {
                BigDecimal min = (BigDecimal) schema.get("minimum");
                if (num.compareTo(min) < 0) {
                    throw new IllegalArgumentException("Number at " + path + " below minimum");
                }
            }
            if (schema.containsKey("maximum")) {
                BigDecimal max = (BigDecimal) schema.get("maximum");
                if (num.compareTo(max) > 0) {
                    throw new IllegalArgumentException("Number at " + path + " above maximum");
                }
            }
        }
    }

    /**
     * Checks whether a parsed JSON value matches a JSON Schema primitive type name.
     *
     * @param type JSON Schema type name
     * @param value parsed JSON value
     * @return {@code true} if the value matches {@code type}
     */
    private static boolean matchesType(String type, Object value) {
        return switch (type) {
            case "null" -> value == null;
            case "boolean" -> value instanceof Boolean;
            case "string" -> value instanceof String;
            case "array" -> value instanceof List<?>;
            case "object" -> value instanceof Map<?, ?>;
            case "number" -> value instanceof BigDecimal;
            case "integer" -> value instanceof BigDecimal bd && isIntegral(bd);
            default -> false;
        };
    }

    /**
     * Checks whether a {@link BigDecimal} represents an exact integer value.
     *
     * @param bd number to check
     * @return {@code true} if integral
     */
    private static boolean isIntegral(BigDecimal bd) {
        return bd.stripTrailingZeros().scale() <= 0;
    }

    /**
     * Compares two parsed JSON values with numeric equality semantics.
     *
     * @param a first value
     * @param b second value
     * @return {@code true} if equal
     */
    private static boolean jsonEquals(Object a, Object b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a instanceof BigDecimal da && b instanceof BigDecimal db) {
            return da.compareTo(db) == 0;
        }
        return a.equals(b);
    }

    /**
     * Validates an optional nonnegative integer schema keyword.
     *
     * @param schema schema map
     * @param key keyword name
     */
    private static void validateOptionalNonNegativeInt(Map<String, Object> schema, String key) {
        if (!schema.containsKey(key)) {
            return;
        }
        Object v = schema.get(key);
        if (!(v instanceof BigDecimal bd) || !isIntegral(bd) || bd.signum() < 0) {
            throw new IllegalArgumentException(key + " must be a nonnegative integer");
        }
    }

    /**
     * Validates an optional finite number schema keyword.
     *
     * @param schema schema map
     * @param key keyword name
     */
    private static void validateOptionalNumber(Map<String, Object> schema, String key) {
        if (!schema.containsKey(key)) {
            return;
        }
        if (!(schema.get(key) instanceof BigDecimal)) {
            throw new IllegalArgumentException(key + " must be a JSON number");
        }
    }
}
