package lab.bootstrap;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strict RFC 8259 JSON parser and deterministic serializer for laboratory manifests and control lines.
 * Rejects duplicate object keys, trailing input, unescaped control characters, comments and non-finite numbers.
 */
public final class JsonStrict {
    /** Prevents instantiation of this utility class. */
    private JsonStrict() {}

    /**
     * Parses a complete JSON value from the given UTF-8 text and rejects duplicate keys or trailing tokens.
     *
     * @param text raw JSON text
     * @return parsed Map, List, String, Number, Boolean or null
     */
    public static Object parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("JSON input must not be null");
        }
        Parser parser = new Parser(text);
        Object value = parser.readValue();
        parser.skipWhitespace();
        if (!parser.isEnd()) {
            throw new IllegalArgumentException("Unexpected trailing JSON content at index " + parser.pos);
        }
        return value;
    }

    /**
     * Parses a complete JSON text and requires the root value to be a JSON object.
     *
     * @param text raw JSON object text
     * @return unmodifiable insertion-ordered map of object entries
     */
    public static Map<String, Object> parseObject(String text) {
        Object value = parse(text);
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Expected a JSON object at root");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> typed = (Map<String, Object>) map;
        return typed;
    }

    /**
     * Serializes a Java Map/List/String/Number/Boolean/null tree into compact UTF-8 RFC 8259 JSON.
     *
     * @param value value to serialize
     * @return compact JSON string
     */
    public static String stringify(Object value) {
        StringBuilder out = new StringBuilder();
        writeValue(value, out);
        return out.toString();
    }

    /**
     * Appends the JSON representation of one value to the output buffer.
     *
     * @param value value to write
     * @param out target string builder
     */
    private static void writeValue(Object value, StringBuilder out) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String s) {
            writeString(s, out);
        } else if (value instanceof Boolean b) {
            out.append(b ? "true" : "false");
        } else if (value instanceof Integer || value instanceof Long) {
            out.append(value);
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
     * Escapes and quotes a JSON string according to RFC 8259.
     *
     * @param s string to quote
     * @param out target buffer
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

    /** Recursive-descent RFC 8259 parser with strict duplicate-key and syntax checks. */
    private static final class Parser {
        /** Complete JSON document owned by this parser. */
        private final String input;
        /** Index of the first unread UTF-16 code unit. */
        private int pos;

        /**
         * Creates a parser positioned at the start of the input string.
         *
         * @param input raw JSON text
         */
        private Parser(String input) {
            this.input = input;
        }

        /**
         * Returns true when all characters have been consumed.
         *
         * @return true if cursor reached the end of input
         */
        private boolean isEnd() {
            return pos >= input.length();
        }

        /** Advances the cursor over RFC 8259 whitespace characters. */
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
         * Reads the next JSON value from the current cursor position.
         *
         * @return parsed Java value
         */
        private Object readValue() {
            skipWhitespace();
            if (isEnd()) {
                throw new IllegalArgumentException("Unexpected end of JSON input");
            }
            char c = input.charAt(pos);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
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
         * Reads a JSON object and throws immediately if any key appears more than once.
         *
         * @return unmodifiable map preserving key order
         */
        private Map<String, Object> readObject() {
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
                    throw new IllegalArgumentException("Duplicate JSON key: '" + key + "'");
                }
                skipWhitespace();
                expect(':');
                Object val = readValue();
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
         * Reads a JSON array from the current cursor position.
         *
         * @return unmodifiable list of parsed elements
         */
        private List<Object> readArray() {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (!isEnd() && input.charAt(pos) == ']') {
                pos++;
                return Collections.unmodifiableList(list);
            }
            while (true) {
                list.add(readValue());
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
         * Reads a quoted RFC 8259 string with strict escape and control-character checks.
         *
         * @return decoded string value
         */
        private String readString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (!isEnd()) {
                char c = input.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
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
                                sb.append((char) java.util.HexFormat.fromHexDigits(hex));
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
         * Reads a JSON integer or floating-point number strictly conforming to RFC 8259.
         *
         * @return Long for integral numbers or Double for fractional/exponent numbers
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
            String token = input.substring(start, pos);
            try {
                if (!isFloat) {
                    return Long.parseLong(token);
                }
                double d = Double.parseDouble(token);
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException("Non-finite JSON number: " + token);
                }
                return d;
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Out-of-range JSON number: " + token, ex);
            }
        }

        /**
         * Consumes a fixed keyword literal (true, false, or null).
         *
         * @param literal expected literal text
         * @param value Java object to return
         * @return mapped Java value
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
         * @param expected required character
         */
        private void expect(char expected) {
            if (isEnd() || input.charAt(pos) != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at index " + pos);
            }
            pos++;
        }
    }
}
