package host.signalr.boot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal strict UTF-8 JSON parser and serializer for the standalone Spring Boot acceptance host.
 * Rejects duplicate object keys and trailing input without relying on external databind libraries.
 */
public final class HostJson {
    /** Prevents instantiation of this utility class. */
    private HostJson() {}

    /**
     * Parses a strict JSON object from UTF-8 text.
     *
     * @param json UTF-8 JSON object text
     * @return ordered map of parsed keys and values
     */
    public static Map<String, Object> parseObject(String json) {
        if (json == null) {
            throw new IllegalArgumentException("JSON input must not be null");
        }
        Parser parser = new Parser(json);
        Object value = parser.parseValue();
        parser.skipWhitespace();
        if (!parser.isAtEnd()) {
            throw new IllegalArgumentException("Unexpected trailing JSON content");
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Expected top-level JSON object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) map;
        return result;
    }

    /**
     * Serializes a map, list, string, number, boolean, or null into compact UTF-8 JSON.
     *
     * @param value value to serialize
     * @return compact JSON representation
     */
    public static String stringify(Object value) {
        StringBuilder out = new StringBuilder();
        writeValue(value, out);
        return out.toString();
    }

    /**
     * Appends the compact JSON representation of a value into the target builder.
     *
     * @param value value to write
     * @param out destination string builder
     */
    private static void writeValue(Object value, StringBuilder out) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String s) {
            writeString(s, out);
        } else if (value instanceof Boolean b) {
            out.append(b ? "true" : "false");
        } else if (value instanceof Number n) {
            out.append(n);
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeString(String.valueOf(entry.getKey()), out);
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
     * @param text raw string
     * @param out destination string builder
     */
    private static void writeString(String text, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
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

    /** Recursive-descent RFC 8259 parser rejecting duplicate keys and malformed numbers. */
    private static final class Parser {
        /** Raw JSON input text. */
        private final String src;
        /** Current character index. */
        private int pos;

        /**
         * Creates a parser positioned at the start of the input.
         *
         * @param src JSON source text
         */
        private Parser(String src) {
            this.src = src;
        }

        /**
         * Returns whether all characters have been consumed.
         *
         * @return true when at end of input
         */
        private boolean isAtEnd() {
            return pos >= src.length();
        }

        /** Advances past JSON whitespace characters. */
        private void skipWhitespace() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        /**
         * Parses the next JSON value.
         *
         * @return parsed Java object
         */
        private Object parseValue() {
            skipWhitespace();
            if (isAtEnd()) {
                throw new IllegalArgumentException("Unexpected end of JSON input");
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> parseNumber();
            };
        }

        /**
         * Parses a JSON object while rejecting duplicate keys.
         *
         * @return ordered key-value map
         */
        private Map<String, Object> parseObject() {
            pos++;
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (!isAtEnd() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (isAtEnd() || src.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected string key in JSON object");
                }
                String key = parseString();
                if (map.containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate JSON key: " + key);
                }
                skipWhitespace();
                expectChar(':');
                Object value = parseValue();
                map.put(key, value);
                skipWhitespace();
                if (isAtEnd()) {
                    throw new IllegalArgumentException("Unterminated JSON object");
                }
                char next = src.charAt(pos++);
                if (next == '}') {
                    return map;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("Expected ',' or '}' in JSON object");
                }
            }
        }

        /**
         * Parses a JSON array.
         *
         * @return list of parsed elements
         */
        private List<Object> parseArray() {
            pos++;
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (!isAtEnd() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                if (isAtEnd()) {
                    throw new IllegalArgumentException("Unterminated JSON array");
                }
                char next = src.charAt(pos++);
                if (next == ']') {
                    return list;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("Expected ',' or ']' in JSON array");
                }
            }
        }

        /**
         * Parses a quoted JSON string with standard escape sequences.
         *
         * @return unescaped string value
         */
        private String parseString() {
            expectChar('"');
            StringBuilder sb = new StringBuilder();
            while (!isAtEnd()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw new IllegalArgumentException("Unescaped control character in JSON string");
                }
                if (c == '\\') {
                    if (isAtEnd()) {
                        throw new IllegalArgumentException("Unterminated escape in JSON string");
                    }
                    char esc = src.charAt(pos++);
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
                            if (pos + 4 > src.length()) {
                                throw new IllegalArgumentException("Truncated unicode escape in JSON string");
                            }
                            int cp = Integer.parseInt(src.substring(pos, pos + 4), 16);
                            sb.append((char) cp);
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid escape character in JSON string");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        /**
         * Parses an exact keyword literal.
         *
         * @param literal expected literal text
         * @param value Java value to return
         * @return supplied value
         */
        private Object parseLiteral(String literal, Object value) {
            if (!src.startsWith(literal, pos)) {
                throw new IllegalArgumentException("Unexpected JSON literal");
            }
            pos += literal.length();
            return value;
        }

        /**
         * Parses a JSON integer or floating-point number.
         *
         * @return {@link Long} for integral numbers or {@link Double} for fractional/exponent numbers
         */
        private Number parseNumber() {
            int start = pos;
            if (!isAtEnd() && src.charAt(pos) == '-') {
                pos++;
            }
            if (isAtEnd() || !Character.isDigit(src.charAt(pos))) {
                throw new IllegalArgumentException("Invalid JSON number");
            }
            if (src.charAt(pos) == '0') {
                pos++;
            } else {
                while (!isAtEnd() && Character.isDigit(src.charAt(pos))) {
                    pos++;
                }
            }
            boolean isFloat = false;
            if (!isAtEnd() && src.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                if (isAtEnd() || !Character.isDigit(src.charAt(pos))) {
                    throw new IllegalArgumentException("Invalid fractional JSON number");
                }
                while (!isAtEnd() && Character.isDigit(src.charAt(pos))) {
                    pos++;
                }
            }
            if (!isAtEnd() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (!isAtEnd() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) {
                    pos++;
                }
                if (isAtEnd() || !Character.isDigit(src.charAt(pos))) {
                    throw new IllegalArgumentException("Invalid exponent in JSON number");
                }
                while (!isAtEnd() && Character.isDigit(src.charAt(pos))) {
                    pos++;
                }
            }
            String token = src.substring(start, pos);
            if (isFloat) {
                return Double.parseDouble(token);
            }
            return Long.parseLong(token);
        }

        /**
         * Consumes the expected single character or throws.
         *
         * @param expected required character
         */
        private void expectChar(char expected) {
            if (isAtEnd() || src.charAt(pos) != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' in JSON");
            }
            pos++;
        }
    }
}
