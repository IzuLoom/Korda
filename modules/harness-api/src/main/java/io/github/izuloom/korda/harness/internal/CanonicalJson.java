package io.github.izuloom.korda.harness.internal;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Strict JDK-only JSON parser and RFC 8785 / HNS-01 canonical JSON encoder.
 *
 * <p>Rejects duplicate object keys, unpaired UTF-16 surrogates, non-finite numbers,
 * trailing tokens, oversized payloads, and excessive nesting depth.</p>
 */
public final class CanonicalJson {
    /** Maximum default JSON payload length in UTF-8 bytes (64 KiB) for tool arguments. */
    public static final int DEFAULT_MAX_BYTES = 65_536;

    /** Maximum default JSON nesting depth (32) for tool arguments and raw usage subtrees. */
    public static final int DEFAULT_MAX_DEPTH = 32;

    /** Prevents instantiation of this static utility class. */
    private CanonicalJson() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Parses strict UTF-8 JSON with default 64 KiB and depth-32 limits.
     *
     * @param json the raw JSON text
     * @return parsed value ({@link Map}, {@link List}, {@link String}, {@link BigDecimal}, {@link Boolean}, or {@code null})
     * @throws NullPointerException if {@code json} is null
     * @throws IllegalArgumentException if the JSON is malformed, oversized, too deep, or has duplicate keys
     */
    public static Object parseStrict(String json) {
        return parseStrict(json, DEFAULT_MAX_BYTES, DEFAULT_MAX_DEPTH);
    }

    /**
     * Parses strict UTF-8 JSON enforcing {@code maxBytes} and {@code maxDepth}.
     *
     * @param json the raw JSON text
     * @param maxBytes maximum allowed UTF-8 byte length
     * @param maxDepth maximum allowed container nesting depth
     * @return parsed value ({@link Map}, {@link List}, {@link String}, {@link BigDecimal}, {@link Boolean}, or {@code null})
     * @throws NullPointerException if {@code json} is null
     * @throws IllegalArgumentException if the JSON violates any strict constraint
     */
    public static Object parseStrict(String json, int maxBytes, int maxDepth) {
        Validation.requireUtf8(json, "json");
        Validation.requirePositive(maxBytes, "maxBytes");
        Validation.requirePositive(maxDepth, "maxDepth");
        if (json.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException("JSON payload exceeds maximum byte limit " + maxBytes);
        }
        Parser parser = new Parser(json, maxDepth);
        Object value = parser.parseValue(0);
        parser.skipWhitespace();
        if (!parser.eof()) {
            throw new IllegalArgumentException("Trailing content after JSON value at index " + parser.pos);
        }
        return value;
    }

    /**
     * Encodes a parsed or constructed JSON tree into deterministic compact canonical JSON
     * with object keys sorted in UTF-16 code-unit order (RFC 8785 / JCS).
     *
     * @param value the JSON value to encode ({@link Map}, {@link List}, {@link String}, {@link Number}, {@link Boolean}, or {@code null})
     * @return compact canonical UTF-8 JSON text
     * @throws IllegalArgumentException if an unsupported type or non-finite number is encountered
     */
    public static String encode(Object value) {
        StringBuilder sb = new StringBuilder();
        writeValue(value, sb);
        return sb.toString();
    }

    /**
     * Encodes a compact UTF-8 JSON array of strings (RFC 8785 JCS).
     *
     * @param elements the ordered string elements
     * @return compact JSON array text
     * @throws NullPointerException if {@code elements} or any element is null
     */
    public static String encodeStringArray(String... elements) {
        Objects.requireNonNull(elements, "elements must not be null");
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < elements.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            String el = Validation.requireUtf8(elements[i], "element[" + i + "]");
            writeString(el, sb);
        }
        sb.append(']');
        return sb.toString();
    }

    /**
     * Encodes a compact UTF-8 JSON array of strings from a list (RFC 8785 JCS).
     *
     * @param elements the ordered string elements
     * @return compact JSON array text
     * @throws NullPointerException if {@code elements} or any element is null
     */
    public static String encodeStringArray(List<String> elements) {
        Objects.requireNonNull(elements, "elements must not be null");
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < elements.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String el = Validation.requireUtf8(elements.get(i), "element[" + i + "]");
            writeString(el, sb);
        }
        sb.append(']');
        return sb.toString();
    }

    /**
     * Computes the canonical SHA-256 digest of strict JSON text by parsing and re-encoding it canonically.
     *
     * @param json the input JSON text
     * @param maxBytes maximum allowed UTF-8 byte length
     * @param maxDepth maximum allowed nesting depth
     * @return 64-character lowercase hexadecimal SHA-256 of canonical JSON bytes
     * @throws NullPointerException if {@code json} is null
     * @throws IllegalArgumentException if {@code json} is invalid
     */
    public static String canonicalDigest(String json, int maxBytes, int maxDepth) {
        Object parsed = parseStrict(json, maxBytes, maxDepth);
        return Validation.sha256Hex(encode(parsed));
    }

    /**
     * Encodes a single JSON string literal following RFC 8785 escaping rules.
     *
     * @param text the validated string to quote and escape
     * @return the quoted JSON string literal
     */
    public static String quoteString(String text) {
        Validation.requireUtf8(text, "text");
        StringBuilder sb = new StringBuilder(text.length() + 2);
        writeString(text, sb);
        return sb.toString();
    }

    /**
     * Encodes a finite {@code double} as 16 lowercase hexadecimal IEEE-754 canonical bits per HNS-01.
     *
     * @param value the finite double value
     * @return 16-character lowercase hex string
     * @throws IllegalArgumentException if {@code value} is non-finite
     */
    public static String canonicalDoubleBitsHex(double value) {
        Validation.requireFinite(value, "double value");
        double normalized = (value == 0.0d) ? 0.0d : value;
        long bits = Double.doubleToLongBits(normalized);
        return String.format("%016x", bits);
    }

    /**
     * Writes any supported JSON value into {@code sb}.
     *
     * @param value the value to serialize
     * @param sb the destination buffer
     */
    private static void writeValue(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            Validation.requireUtf8(s, "string");
            writeString(s, sb);
        } else if (value instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (value instanceof Integer || value instanceof Long) {
            sb.append(value.toString());
        } else if (value instanceof BigDecimal bd) {
            sb.append(formatNumber(bd));
        } else if (value instanceof Double d) {
            Validation.requireFinite(d, "double");
            sb.append(formatNumber(BigDecimal.valueOf(d == 0.0d ? 0.0d : d)));
        } else if (value instanceof List<?> list) {
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                writeValue(list.get(i), sb);
            }
            sb.append(']');
        } else if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("JSON object key must be a string");
                }
                Validation.requireUtf8(key, "key");
                if (sorted.containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate JSON key: " + key);
                }
                sorted.put(key, entry.getValue());
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeString(entry.getKey(), sb);
                sb.append(':');
                writeValue(entry.getValue(), sb);
            }
            sb.append('}');
        } else {
            throw new IllegalArgumentException("Unsupported JSON value type: " + value.getClass().getName());
        }
    }

    /**
     * Formats a {@link BigDecimal} canonically without trailing fractional zeroes or negative zero.
     *
     * @param number the number to format
     * @return canonical JSON numeric representation
     */
    private static String formatNumber(BigDecimal number) {
        if (number.compareTo(BigDecimal.ZERO) == 0) {
            return "0";
        }
        BigDecimal stripped = number.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            return stripped.toPlainString();
        }
        return stripped.toString();
    }

    /**
     * Escapes a JSON string per RFC 8785 (control characters, quotes, and backslashes).
     *
     * @param s the string to write
     * @param sb the destination buffer
     */
    private static void writeString(String s, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    /** Recursive-descent strict JSON parser with duplicate-key and depth enforcement. */
    private static final class Parser {
        private final String input;
        private final int maxDepth;
        private int pos;

        /**
         * Creates a parser over {@code input} enforcing {@code maxDepth}.
         *
         * @param input the raw JSON text
         * @param maxDepth maximum allowed nesting depth
         */
        private Parser(String input, int maxDepth) {
            this.input = input;
            this.maxDepth = maxDepth;
        }

        /**
         * Checks whether the cursor has reached the end of the input.
         *
         * @return {@code true} if no characters remain
         */
        private boolean eof() {
            return pos >= input.length();
        }

        /**
         * Advances past RFC 8259 JSON whitespace characters.
         */
        private void skipWhitespace() {
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        /**
         * Parses any JSON value at nesting {@code depth}.
         *
         * @param depth current nesting depth
         * @return the parsed value
         */
        private Object parseValue(int depth) {
            skipWhitespace();
            if (eof()) {
                throw new IllegalArgumentException("Unexpected end of JSON input");
            }
            char c = input.charAt(pos);
            return switch (c) {
                case '{' -> parseObject(depth + 1);
                case '[' -> parseArray(depth + 1);
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber();
                    }
                    throw new IllegalArgumentException("Unexpected character '" + c + "' at index " + pos);
                }
            };
        }

        /**
         * Parses a JSON object, rejecting duplicate keys and exceeding {@code maxDepth}.
         *
         * @param depth the object nesting depth
         * @return an unmodifiable map preserving encounter order
         */
        private Map<String, Object> parseObject(int depth) {
            if (depth > maxDepth) {
                throw new IllegalArgumentException("JSON depth exceeds maximum " + maxDepth);
            }
            pos++; // consume '{'
            skipWhitespace();
            Map<String, Object> map = new LinkedHashMap<>();
            if (!eof() && input.charAt(pos) == '}') {
                pos++;
                return Collections.unmodifiableMap(map);
            }
            while (true) {
                skipWhitespace();
                if (eof() || input.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected string key in JSON object at index " + pos);
                }
                String key = parseString();
                if (map.containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate JSON object key: " + key);
                }
                skipWhitespace();
                if (eof() || input.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':' after JSON object key at index " + pos);
                }
                pos++;
                Object val = parseValue(depth);
                map.put(key, val);
                skipWhitespace();
                if (eof()) {
                    throw new IllegalArgumentException("Unterminated JSON object");
                }
                char sep = input.charAt(pos);
                if (sep == '}') {
                    pos++;
                    return Collections.unmodifiableMap(map);
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("Expected ',' or '}' in JSON object at index " + pos);
                }
                pos++;
            }
        }

        /**
         * Parses a JSON array, rejecting exceeding {@code maxDepth}.
         *
         * @param depth the array nesting depth
         * @return an unmodifiable list
         */
        private List<Object> parseArray(int depth) {
            if (depth > maxDepth) {
                throw new IllegalArgumentException("JSON depth exceeds maximum " + maxDepth);
            }
            pos++; // consume '['
            skipWhitespace();
            List<Object> list = new ArrayList<>();
            if (!eof() && input.charAt(pos) == ']') {
                pos++;
                return Collections.unmodifiableList(list);
            }
            while (true) {
                list.add(parseValue(depth));
                skipWhitespace();
                if (eof()) {
                    throw new IllegalArgumentException("Unterminated JSON array");
                }
                char sep = input.charAt(pos);
                if (sep == ']') {
                    pos++;
                    return Collections.unmodifiableList(list);
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("Expected ',' or ']' in JSON array at index " + pos);
                }
                pos++;
            }
        }

        /**
         * Parses a strict JSON string literal and rejects unpaired surrogates.
         *
         * @return the decoded string
         */
        private String parseString() {
            pos++; // consume '"'
            StringBuilder sb = new StringBuilder();
            while (pos < input.length()) {
                char c = input.charAt(pos++);
                if (c == '"') {
                    return Validation.requireUtf8(sb.toString(), "decoded JSON string");
                }
                if (c < 0x20) {
                    throw new IllegalArgumentException("Unescaped control character in JSON string");
                }
                if (c == '\\') {
                    if (eof()) {
                        throw new IllegalArgumentException("Unterminated escape sequence in JSON string");
                    }
                    char esc = input.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > input.length()) {
                                throw new IllegalArgumentException("Incomplete unicode escape in JSON string");
                            }
                            String hex = input.substring(pos, pos + 4);
                            pos += 4;
                            int codeUnit;
                            try {
                                codeUnit = Integer.parseInt(hex, 16);
                            } catch (NumberFormatException e) {
                                throw new IllegalArgumentException("Invalid unicode escape \\u" + hex, e);
                            }
                            sb.append((char) codeUnit);
                        }
                        default -> throw new IllegalArgumentException("Invalid escape character '\\" + esc + "'");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        /**
         * Parses a JSON literal ({@code true}, {@code false}, or {@code null}).
         *
         * @param expected the literal text
         * @param result the Java value to return
         * @return {@code result}
         */
        private Object parseLiteral(String expected, Object result) {
            if (!input.startsWith(expected, pos)) {
                throw new IllegalArgumentException("Expected literal '" + expected + "' at index " + pos);
            }
            pos += expected.length();
            return result;
        }

        /**
         * Parses an RFC 8259 JSON number as a {@link BigDecimal}.
         *
         * @return the parsed number
         */
        private BigDecimal parseNumber() {
            int start = pos;
            if (input.charAt(pos) == '-') {
                pos++;
            }
            if (eof()) {
                throw new IllegalArgumentException("Incomplete JSON number");
            }
            if (input.charAt(pos) == '0') {
                pos++;
                if (!eof() && input.charAt(pos) >= '0' && input.charAt(pos) <= '9') {
                    throw new IllegalArgumentException("Leading zero in JSON number");
                }
            } else if (input.charAt(pos) >= '1' && input.charAt(pos) <= '9') {
                while (!eof() && input.charAt(pos) >= '0' && input.charAt(pos) <= '9') {
                    pos++;
                }
            } else {
                throw new IllegalArgumentException("Invalid JSON number at index " + start);
            }
            if (!eof() && input.charAt(pos) == '.') {
                pos++;
                int fracStart = pos;
                while (!eof() && input.charAt(pos) >= '0' && input.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new IllegalArgumentException("Missing fractional digits in JSON number");
                }
            }
            if (!eof() && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
                pos++;
                if (!eof() && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (!eof() && input.charAt(pos) >= '0' && input.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == expStart) {
                    throw new IllegalArgumentException("Missing exponent digits in JSON number");
                }
            }
            String token = input.substring(start, pos);
            try {
                return new BigDecimal(token);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Malformed JSON number: " + token, e);
            }
        }
    }
}
