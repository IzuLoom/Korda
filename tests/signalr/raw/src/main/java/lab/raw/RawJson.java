package lab.raw;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strict RFC 8259 JSON parser, serializer, and digest helper for the standalone Java 27 raw peer and relay.
 * Rejects duplicate object keys, trailing roots, unescaped control characters, unpaired surrogates,
 * invalid UTF-8 byte sequences, and excessive container nesting.
 */
public final class RawJson {
    /** Maximum container nesting depth permitted by SR-WIRE, including the root container at depth 1. */
    public static final int MAX_DEPTH = 64;
    /** Maximum ASCII length of a single numeric token permitted by SR-WIRE. */
    public static final int MAX_NUMBER_CHARS = 1000;
    /** Lowercase hexadecimal encoder for digests and binary diagnostics. */
    private static final HexFormat LOWER_HEX = HexFormat.of();

    /** Prevents instantiation of this utility class. */
    private RawJson() {}

    /**
     * Decodes strict UTF-8 bytes without a BOM and parses a single complete JSON value.
     *
     * @param utf8 raw UTF-8 encoded JSON bytes
     * @return parsed Map, List, String, Number, Boolean, or null
     * @throws IllegalArgumentException if the bytes are invalid UTF-8 or invalid RFC 8259 JSON
     */
    public static Object parseUtf8(byte[] utf8) {
        if (utf8 == null) {
            throw new IllegalArgumentException("JSON byte input must not be null");
        }
        if (utf8.length >= 3 && (utf8[0] & 0xFF) == 0xEF && (utf8[1] & 0xFF) == 0xBB && (utf8[2] & 0xFF) == 0xBF) {
            throw new IllegalArgumentException("UTF-8 BOM is forbidden in SignalR JSON records");
        }
        return parse(decodeStrictUtf8(utf8));
    }

    /**
     * Decodes a byte array strictly as UTF-8, failing on malformed or unmappable byte sequences.
     *
     * @param utf8 bytes to decode
     * @return decoded Java string
     * @throws IllegalArgumentException if the byte sequence is not valid UTF-8
     */
    public static String decodeStrictUtf8(byte[] utf8) {
        try {
            CharBuffer decoded = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(utf8));
            return decoded.toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Invalid UTF-8 byte sequence", ex);
        }
    }

    /**
     * Parses a single complete JSON value from text and rejects duplicate keys, unpaired surrogates, or trailing tokens.
     *
     * @param text raw JSON text
     * @return parsed Map, List, String, Number, Boolean, or null
     * @throws IllegalArgumentException if the input is syntactically invalid or exceeds depth bounds
     */
    public static Object parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("JSON text must not be null");
        }
        Parser parser = new Parser(text);
        Object value = parser.readValue(0);
        parser.skipWhitespace();
        if (!parser.isEnd()) {
            throw new IllegalArgumentException("Unexpected trailing JSON content at index " + parser.pos);
        }
        return value;
    }

    /**
     * Parses a JSON document and requires the root value to be a JSON object.
     *
     * @param text raw JSON object text
     * @return unmodifiable insertion-ordered map of object members
     * @throws IllegalArgumentException if the input is invalid JSON or not an object
     */
    public static Map<String, Object> parseObject(String text) {
        Object parsed = parse(text);
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Expected a JSON object at root");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> typed = (Map<String, Object>) map;
        return typed;
    }

    /**
     * Parses strict UTF-8 bytes and requires the root value to be a JSON object.
     *
     * @param utf8 UTF-8 encoded JSON object bytes
     * @return unmodifiable insertion-ordered map of object members
     * @throws IllegalArgumentException if the input is invalid UTF-8, invalid JSON, or not an object
     */
    public static Map<String, Object> parseObjectUtf8(byte[] utf8) {
        Object parsed = parseUtf8(utf8);
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Expected a JSON object at root");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> typed = (Map<String, Object>) map;
        return typed;
    }

    /**
     * Serializes a Java value tree into compact RFC 8259 JSON without whitespace or record separator.
     *
     * @param value Map, List, String, Number, Boolean, or null to encode
     * @return compact JSON representation
     * @throws IllegalArgumentException if an unsupported type or non-finite number is encountered
     */
    public static String stringify(Object value) {
        StringBuilder out = new StringBuilder();
        writeValue(value, out);
        return out.toString();
    }

    /**
     * Computes the lowercase hexadecimal SHA-256 digest of the supplied byte array.
     *
     * @param data input bytes to hash
     * @return 64-character lowercase hexadecimal SHA-256 digest
     */
    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return LOWER_HEX.formatHex(md.digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 digest unavailable", ex);
        }
    }

    /**
     * Computes the lowercase hexadecimal SHA-256 digest of a UTF-8 encoded string.
     *
     * @param text string to encode as UTF-8 and hash
     * @return 64-character lowercase hexadecimal SHA-256 digest
     */
    public static String sha256Utf8(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Encodes a byte slice to lowercase hexadecimal for diagnostics and wire assertions.
     *
     * @param data bytes to format
     * @return lowercase hexadecimal string
     */
    public static String toHex(byte[] data) {
        return LOWER_HEX.formatHex(data);
    }

    /**
     * Decodes an even-length hexadecimal string into a byte array.
     *
     * @param hex hexadecimal string without spaces
     * @return decoded byte array
     */
    public static byte[] fromHex(String hex) {
        return LOWER_HEX.parseHex(hex.replace(" ", ""));
    }

    /**
     * Recursively canonicalizes a parsed JSON tree by sorting all object keys in ordinal Unicode code-unit order.
     *
     * @param value parsed JSON value
     * @return canonicalized copy suitable for order-independent comparison
     */
    public static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            List<String> keys = new ArrayList<>();
            for (Object k : map.keySet()) {
                keys.add(String.valueOf(k));
            }
            Collections.sort(keys);
            Map<String, Object> sorted = new LinkedHashMap<>();
            for (String key : keys) {
                sorted.put(key, canonicalize(map.get(key)));
            }
            return Collections.unmodifiableMap(sorted);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(canonicalize(item));
            }
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    /**
     * Extracts an optional string value from a parsed JSON object.
     *
     * @param obj JSON object map
     * @param key member name
     * @return string value or null when absent or JSON null
     * @throws IllegalArgumentException if the value is present and not a string
     */
    public static String optionalString(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (val == null) {
            return null;
        }
        if (val instanceof String s) {
            return s;
        }
        throw new IllegalArgumentException("Expected string for JSON field '" + key + "'");
    }

    /**
     * Extracts an optional integer value from a parsed JSON object.
     *
     * @param obj JSON object map
     * @param key member name
     * @return integer value or null when absent or JSON null
     * @throws IllegalArgumentException if the value is present and not an exact 32-bit integer
     */
    public static Integer optionalInt(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (val == null) {
            return null;
        }
        if (val instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
            return l.intValue();
        }
        if (val instanceof Integer i) {
            return i;
        }
        throw new IllegalArgumentException("Expected 32-bit integer for JSON field '" + key + "'");
    }

    /**
     * Extracts an optional 64-bit integer value from a parsed JSON object.
     *
     * @param obj JSON object map
     * @param key member name
     * @return long value or null when absent or JSON null
     * @throws IllegalArgumentException if the value is present and not an exact 64-bit integer
     */
    public static Long optionalLong(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (val == null) {
            return null;
        }
        if (val instanceof Long l) {
            return l;
        }
        if (val instanceof Integer i) {
            return i.longValue();
        }
        throw new IllegalArgumentException("Expected 64-bit integer for JSON field '" + key + "'");
    }

    /**
     * Extracts an optional boolean value from a parsed JSON object.
     *
     * @param obj JSON object map
     * @param key member name
     * @return boolean value or null when absent or JSON null
     * @throws IllegalArgumentException if the value is present and not a boolean
     */
    public static Boolean optionalBoolean(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (val == null) {
            return null;
        }
        if (val instanceof Boolean b) {
            return b;
        }
        throw new IllegalArgumentException("Expected boolean for JSON field '" + key + "'");
    }

    /**
     * Appends the compact JSON encoding of a value to the target builder.
     *
     * @param value value to serialize
     * @param out target string builder
     */
    private static void writeValue(Object value, StringBuilder out) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String s) {
            writeString(s, out);
        } else if (value instanceof Boolean b) {
            out.append(b ? "true" : "false");
        } else if (value instanceof Integer || value instanceof Long || value instanceof BigInteger) {
            out.append(value);
        } else if (value instanceof BigDecimal bd) {
            out.append(bd.toString());
        } else if (value instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("Non-finite JSON number: " + n);
            }
            out.append(n);
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("JSON object keys must be strings");
                }
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeString(key, out);
                out.append(':');
                writeValue(entry.getValue(), out);
            }
            out.append('}');
        } else if (value instanceof List<?> list) {
            out.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                writeValue(list.get(i), out);
            }
            out.append(']');
        } else {
            throw new IllegalArgumentException("Unsupported JSON value type: " + value.getClass().getName());
        }
    }

    /**
     * Escapes and quotes a JSON string according to RFC 8259, escaping control characters including 0x1E.
     *
     * @param s string value to quote
     * @param out target string builder
     */
    private static void writeString(String s, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /** Recursive-descent strict RFC 8259 JSON parser with depth, duplicate-key, and surrogate validation. */
    private static final class Parser {
        /** Complete input string owned by this parser. */
        private final String input;
        /** Current UTF-16 code unit offset in {@link #input}. */
        private int pos;

        /**
         * Creates a parser positioned at index 0 of the provided JSON text.
         *
         * @param input JSON text to parse
         */
        private Parser(String input) {
            this.input = input;
        }

        /**
         * Reports whether the cursor has reached the end of the input string.
         *
         * @return true when no characters remain
         */
        private boolean isEnd() {
            return pos >= input.length();
        }

        /** Skips RFC 8259 whitespace characters from the current cursor position. */
        private void skipWhitespace() {
            while (!isEnd()) {
                char c = input.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        /**
         * Reads the next JSON value at the specified container nesting depth.
         *
         * @param depth current nesting depth before entering a container
         * @return parsed Java object representation
         */
        private Object readValue(int depth) {
            skipWhitespace();
            if (isEnd()) {
                throw new IllegalArgumentException("Unexpected end of JSON input");
            }
            char c = input.charAt(pos);
            return switch (c) {
                case '{' -> readObject(depth + 1);
                case '[' -> readArray(depth + 1);
                case '"' -> readString();
                case 't' -> readLiteral("true", Boolean.TRUE);
                case 'f' -> readLiteral("false", Boolean.FALSE);
                case 'n' -> readLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield readNumber();
                    }
                    throw new IllegalArgumentException("Unexpected character '" + c + "' at index " + pos);
                }
            };
        }

        /**
         * Reads a JSON object and rejects duplicate decoded keys or excessive nesting.
         *
         * @param depth nesting depth of this object
         * @return unmodifiable insertion-ordered map of members
         */
        private Map<String, Object> readObject(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nesting depth exceeds limit " + MAX_DEPTH);
            }
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (!isEnd() && input.charAt(pos) == '}') {
                pos++;
                return Collections.unmodifiableMap(map);
            }
            while (true) {
                skipWhitespace();
                if (isEnd() || input.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected string key at index " + pos);
                }
                String key = readString();
                if (map.containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate JSON object key: '" + key + "'");
                }
                skipWhitespace();
                expect(':');
                Object val = readValue(depth);
                map.put(key, val);
                skipWhitespace();
                if (isEnd()) {
                    throw new IllegalArgumentException("Unterminated JSON object");
                }
                char sep = input.charAt(pos++);
                if (sep == '}') {
                    return Collections.unmodifiableMap(map);
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("Expected ',' or '}' in object at index " + (pos - 1));
                }
            }
        }

        /**
         * Reads a JSON array and rejects excessive nesting or trailing commas.
         *
         * @param depth nesting depth of this array
         * @return unmodifiable list of elements
         */
        private List<Object> readArray(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nesting depth exceeds limit " + MAX_DEPTH);
            }
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (!isEnd() && input.charAt(pos) == ']') {
                pos++;
                return Collections.unmodifiableList(list);
            }
            while (true) {
                list.add(readValue(depth));
                skipWhitespace();
                if (isEnd()) {
                    throw new IllegalArgumentException("Unterminated JSON array");
                }
                char sep = input.charAt(pos++);
                if (sep == ']') {
                    return Collections.unmodifiableList(list);
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("Expected ',' or ']' in array at index " + (pos - 1));
                }
            }
        }

        /**
         * Reads a quoted JSON string and verifies that all decoded UTF-16 surrogates are validly paired.
         *
         * @return unescaped string value
         */
        private String readString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (!isEnd()) {
                char c = input.charAt(pos++);
                if (c == '"') {
                    String result = sb.toString();
                    validateSurrogates(result);
                    return result;
                }
                if (c < 0x20) {
                    throw new IllegalArgumentException("Unescaped control character in JSON string at index " + (pos - 1));
                }
                if (c == '\\') {
                    if (isEnd()) {
                        throw new IllegalArgumentException("Unterminated escape in JSON string");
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
                                throw new IllegalArgumentException("Truncated \\u escape at index " + pos);
                            }
                            String hex = input.substring(pos, pos + 4);
                            pos += 4;
                            try {
                                sb.append((char) HexFormat.fromHexDigits(hex));
                            } catch (IllegalArgumentException ex) {
                                throw new IllegalArgumentException("Invalid \\u escape: " + hex, ex);
                            }
                        }
                        default -> throw new IllegalArgumentException("Invalid JSON escape '\\" + esc + "'");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        /**
         * Ensures that every UTF-16 surrogate code unit in a decoded string belongs to a valid pair.
         *
         * @param value decoded string to inspect
         * @throws IllegalArgumentException if an unpaired high or low surrogate is present
         */
        private static void validateSurrogates(String value) {
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (Character.isHighSurrogate(c)) {
                    if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                        throw new IllegalArgumentException("Unpaired high surrogate in JSON string at index " + i);
                    }
                    i++;
                } else if (Character.isLowSurrogate(c)) {
                    throw new IllegalArgumentException("Unpaired low surrogate in JSON string at index " + i);
                }
            }
        }

        /**
         * Reads a bounded RFC 8259 numeric token as Long, BigInteger, or BigDecimal.
         *
         * @return parsed numeric representation
         */
        private Number readNumber() {
            int start = pos;
            if (input.charAt(pos) == '-') {
                pos++;
            }
            if (isEnd()) {
                throw new IllegalArgumentException("Incomplete JSON number at index " + start);
            }
            if (input.charAt(pos) == '0') {
                pos++;
            } else if (input.charAt(pos) >= '1' && input.charAt(pos) <= '9') {
                while (!isEnd() && input.charAt(pos) >= '0' && input.charAt(pos) <= '9') {
                    pos++;
                }
            } else {
                throw new IllegalArgumentException("Invalid JSON number at index " + start);
            }
            boolean isFloat = false;
            if (!isEnd() && input.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                int fracStart = pos;
                while (!isEnd() && input.charAt(pos) >= '0' && input.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new IllegalArgumentException("Missing digits after decimal point at index " + fracStart);
                }
            }
            if (!isEnd() && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (!isEnd() && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (!isEnd() && input.charAt(pos) >= '0' && input.charAt(pos) <= '9') {
                    pos++;
                }
                if (pos == expStart) {
                    throw new IllegalArgumentException("Missing exponent digits at index " + expStart);
                }
            }
            if (pos - start > MAX_NUMBER_CHARS) {
                throw new IllegalArgumentException("JSON numeric token exceeds limit " + MAX_NUMBER_CHARS);
            }
            String token = input.substring(start, pos);
            if (!isFloat) {
                try {
                    return Long.parseLong(token);
                } catch (NumberFormatException overflow) {
                    return new BigInteger(token);
                }
            }
            BigDecimal bd = new BigDecimal(token);
            if (Math.abs(bd.scale()) > 10_000) {
                throw new IllegalArgumentException("JSON decimal scale exceeds limit: " + bd.scale());
            }
            return bd;
        }

        /**
         * Consumes a fixed keyword literal (true, false, or null).
         *
         * @param literal exact expected literal text
         * @param value Java value to yield on match
         * @return matched Java literal value
         */
        private Object readLiteral(String literal, Object value) {
            if (!input.startsWith(literal, pos)) {
                throw new IllegalArgumentException("Expected '" + literal + "' at index " + pos);
            }
            pos += literal.length();
            return value;
        }

        /**
         * Consumes a required single delimiter character.
         *
         * @param expected required delimiter character
         */
        private void expect(char expected) {
            if (isEnd() || input.charAt(pos) != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at index " + pos);
            }
            pos++;
        }
    }
}
