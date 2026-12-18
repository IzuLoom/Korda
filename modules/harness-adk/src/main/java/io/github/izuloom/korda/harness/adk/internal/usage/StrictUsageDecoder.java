package io.github.izuloom.korda.harness.adk.internal.usage;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * Bounded strict UTF-8 JSON decoder for raw provider {@code usageMetadata} subtrees (UA-D02).
 *
 * <p>Enforces the USG-01 strict parser limits: maximum 64 KiB (65,536 bytes), maximum nesting
 * depth 32, maximum 2,048 fields, zero duplicate object keys, no trailing tokens, and strict
 * nonnegative integer validation (no floats, no negative values, no signed overflow) on every
 * known token count field. Error messages never echo raw payload content.</p>
 */
public final class StrictUsageDecoder {
    /** Maximum raw usage subtree size in UTF-8 bytes (64 KiB). */
    public static final int MAX_BYTES = 65_536;

    /** Maximum permitted JSON nesting depth. */
    public static final int MAX_DEPTH = 32;

    /** Maximum permitted object fields across the entire subtree. */
    public static final int MAX_FIELDS = 2_048;

    private final String text;
    private int pos;
    private int fieldCount;

    /** Constructs a parser over strictly validated UTF-8 text. */
    private StrictUsageDecoder(String text) {
        this.text = text;
    }

    /**
     * Parsed raw usage metadata subtree preserving validated known fields and any supplemental
     * unknown fields separately.
     *
     * @param promptTokenCount optional nonnegative prompt token count
     * @param cachedContentTokenCount optional nonnegative cached prompt token count
     * @param candidatesTokenCount optional nonnegative candidate output token count
     * @param thoughtsTokenCount optional nonnegative reasoning/thoughts token count
     * @param toolUsePromptTokenCount optional nonnegative provider tool-use prompt token count
     * @param totalTokenCount optional nonnegative provider total token count
     * @param firstHopPromptTokenCount optional nonnegative first-hop prompt token count
     * @param trafficType optional traffic type string
     * @param supplemental immutable map of unknown supplemental fields retained only for authorized raw inspection
     */
    public record DecodedUsage(
            OptionalLong promptTokenCount,
            OptionalLong cachedContentTokenCount,
            OptionalLong candidatesTokenCount,
            OptionalLong thoughtsTokenCount,
            OptionalLong toolUsePromptTokenCount,
            OptionalLong totalTokenCount,
            OptionalLong firstHopPromptTokenCount,
            String trafficType,
            Map<String, Object> supplemental) {}

    /**
     * Strictly parses a raw UTF-8 JSON object representing provider {@code usageMetadata}.
     *
     * @param rawUtf8 raw UTF-8 JSON bytes
     * @param traceId safe correlation trace ID for failure reporting
     * @return validated {@link DecodedUsage}
     */
    public static DecodedUsage decode(byte[] rawUtf8, String traceId) {
        AdkChecks.requireNonNull(rawUtf8, "rawUtf8");
        if (rawUtf8.length == 0 || rawUtf8.length > MAX_BYTES) {
            throw AdkChecks.failure("USAGE_INVALID", "Raw usage subtree exceeds 64 KiB limit or is empty", false, traceId);
        }
        String json;
        try {
            json = AdkChecks.decodeStrictUtf8(rawUtf8, true);
        } catch (CharacterCodingException e) {
            throw AdkChecks.failure("USAGE_INVALID", "Raw usage subtree is not valid UTF-8", false, traceId);
        }
        StrictUsageDecoder decoder = new StrictUsageDecoder(json);
        Object parsed;
        try {
            decoder.skipWs();
            parsed = decoder.parseValue(1);
            decoder.skipWs();
            if (decoder.pos != decoder.text.length()) {
                throw new IllegalArgumentException("Trailing data after JSON root");
            }
        } catch (IllegalArgumentException e) {
            throw AdkChecks.failure("USAGE_INVALID", "Malformed or bounded-limit violation in raw usage JSON", false, traceId);
        }
        if (!(parsed instanceof Map<?, ?> rawMap)) {
            throw AdkChecks.failure("USAGE_INVALID", "Raw usage subtree root must be a JSON object", false, traceId);
        }

        OptionalLong prompt = OptionalLong.empty();
        OptionalLong cached = OptionalLong.empty();
        OptionalLong candidates = OptionalLong.empty();
        OptionalLong thoughts = OptionalLong.empty();
        OptionalLong toolUse = OptionalLong.empty();
        OptionalLong total = OptionalLong.empty();
        OptionalLong firstHop = OptionalLong.empty();
        String trafficType = null;
        Map<String, Object> supplemental = new LinkedHashMap<>();

        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            String key = (String) entry.getKey();
            Object val = entry.getValue();
            switch (key) {
                case "promptTokenCount" -> prompt = requireNonNegInt(val, key, traceId);
                case "cachedContentTokenCount" -> cached = requireNonNegInt(val, key, traceId);
                case "candidatesTokenCount" -> candidates = requireNonNegInt(val, key, traceId);
                case "thoughtsTokenCount" -> thoughts = requireNonNegInt(val, key, traceId);
                case "toolUsePromptTokenCount" -> toolUse = requireNonNegInt(val, key, traceId);
                case "totalTokenCount" -> total = requireNonNegInt(val, key, traceId);
                case "firstHopPromptTokenCount" -> firstHop = requireNonNegInt(val, key, traceId);
                case "trafficType" -> {
                    if (val != null && !(val instanceof String)) {
                        throw AdkChecks.failure("USAGE_INVALID", "trafficType must be a string", false, traceId);
                    }
                    trafficType = (String) val;
                }
                case "promptTokensDetails", "cacheTokensDetails", "candidatesTokensDetails",
                        "toolUsePromptTokensDetails" -> supplemental.put(key, val);
                default -> supplemental.put(key, val);
            }
        }
        return new DecodedUsage(
                prompt,
                cached,
                candidates,
                thoughts,
                toolUse,
                total,
                firstHop,
                trafficType,
                Collections.unmodifiableMap(supplemental));
    }

    /** Validates a known token count field as a strict nonnegative 32-bit/64-bit integer (never float). */
    private static OptionalLong requireNonNegInt(Object val, String field, String traceId) {
        if (val == null) {
            return OptionalLong.empty();
        }
        if (!(val instanceof ExactInt ei)) {
            throw AdkChecks.failure("USAGE_INVALID", "Non-integer token count in field " + field, false, traceId);
        }
        if (ei.value < 0L || ei.value > Integer.MAX_VALUE) {
            throw AdkChecks.failure("USAGE_INVALID", "Out-of-range token count in field " + field, false, traceId);
        }
        return OptionalLong.of(ei.value);
    }

    /** Parses one JSON value respecting {@link #MAX_DEPTH}. */
    private Object parseValue(int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("Max JSON depth exceeded");
        }
        skipWs();
        if (pos >= text.length()) {
            throw new IllegalArgumentException("Unexpected end of JSON");
        }
        char c = text.charAt(pos);
        return switch (c) {
            case '{' -> parseObject(depth);
            case '[' -> parseArray(depth);
            case '"' -> parseString();
            case 't' -> parseLiteral("true", Boolean.TRUE);
            case 'f' -> parseLiteral("false", Boolean.FALSE);
            case 'n' -> parseLiteral("null", null);
            default -> parseNumber();
        };
    }

    /** Parses a JSON object rejecting duplicate keys and enforcing {@link #MAX_FIELDS}. */
    private Map<String, Object> parseObject(int depth) {
        pos++; // '{'
        skipWs();
        Map<String, Object> map = new LinkedHashMap<>();
        if (pos < text.length() && text.charAt(pos) == '}') {
            pos++;
            return Collections.unmodifiableMap(map);
        }
        while (true) {
            skipWs();
            if (pos >= text.length() || text.charAt(pos) != '"') {
                throw new IllegalArgumentException("Expected string key");
            }
            String key = parseString();
            if (++fieldCount > MAX_FIELDS) {
                throw new IllegalArgumentException("Max JSON fields exceeded");
            }
            if (map.containsKey(key)) {
                throw new IllegalArgumentException("Duplicate JSON object key");
            }
            skipWs();
            if (pos >= text.length() || text.charAt(pos) != ':') {
                throw new IllegalArgumentException("Expected ':'");
            }
            pos++;
            Object val = parseValue(depth + 1);
            map.put(key, val);
            skipWs();
            if (pos >= text.length()) {
                throw new IllegalArgumentException("Unterminated object");
            }
            char next = text.charAt(pos);
            if (next == '}') {
                pos++;
                return Collections.unmodifiableMap(map);
            }
            if (next != ',') {
                throw new IllegalArgumentException("Expected ',' or '}'");
            }
            pos++;
        }
    }

    /** Parses a JSON array enforcing {@link #MAX_DEPTH}. */
    private List<Object> parseArray(int depth) {
        pos++; // '['
        skipWs();
        List<Object> list = new ArrayList<>();
        if (pos < text.length() && text.charAt(pos) == ']') {
            pos++;
            return Collections.unmodifiableList(list);
        }
        while (true) {
            list.add(parseValue(depth + 1));
            skipWs();
            if (pos >= text.length()) {
                throw new IllegalArgumentException("Unterminated array");
            }
            char next = text.charAt(pos);
            if (next == ']') {
                pos++;
                return Collections.unmodifiableList(list);
            }
            if (next != ',') {
                throw new IllegalArgumentException("Expected ',' or ']'");
            }
            pos++;
        }
    }

    /** Parses a strict JSON string literal. */
    private String parseString() {
        pos++; // '"'
        StringBuilder sb = new StringBuilder();
        while (pos < text.length()) {
            char c = text.charAt(pos++);
            if (c == '"') {
                return sb.toString();
            }
            if (c < 0x20) {
                throw new IllegalArgumentException("Unescaped control char in string");
            }
            if (c == '\\') {
                if (pos >= text.length()) {
                    throw new IllegalArgumentException("Unterminated escape");
                }
                char esc = text.charAt(pos++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 > text.length()) {
                            throw new IllegalArgumentException("Short unicode escape");
                        }
                        int cp = Integer.parseInt(text.substring(pos, pos + 4), 16);
                        pos += 4;
                        sb.append((char) cp);
                    }
                    default -> throw new IllegalArgumentException("Invalid escape");
                }
            } else {
                sb.append(c);
            }
        }
        throw new IllegalArgumentException("Unterminated string");
    }

    /** Parses a literal JSON keyword ({@code true}, {@code false}, or {@code null}). */
    private Object parseLiteral(String expected, Object value) {
        if (!text.startsWith(expected, pos)) {
            throw new IllegalArgumentException("Unexpected literal");
        }
        pos += expected.length();
        return value;
    }

    /** Parses a strict JSON number distinguishing exact integral tokens from fractional/exponent numbers. */
    private Object parseNumber() {
        int start = pos;
        if (pos < text.length() && text.charAt(pos) == '-') {
            pos++;
        }
        if (pos >= text.length() || !Character.isDigit(text.charAt(pos))) {
            throw new IllegalArgumentException("Invalid number");
        }
        if (text.charAt(pos) == '0') {
            pos++;
            if (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                throw new IllegalArgumentException("Leading zero");
            }
        } else {
            while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                pos++;
            }
        }
        boolean fractional = false;
        if (pos < text.length() && text.charAt(pos) == '.') {
            fractional = true;
            pos++;
            if (pos >= text.length() || !Character.isDigit(text.charAt(pos))) {
                throw new IllegalArgumentException("Invalid fraction");
            }
            while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                pos++;
            }
        }
        if (pos < text.length() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
            fractional = true;
            pos++;
            if (pos < text.length() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
                pos++;
            }
            if (pos >= text.length() || !Character.isDigit(text.charAt(pos))) {
                throw new IllegalArgumentException("Invalid exponent");
            }
            while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                pos++;
            }
        }
        String lexeme = text.substring(start, pos);
        if (lexeme.length() > 64) {
            throw new IllegalArgumentException("Number token too long");
        }
        if (!fractional) {
            try {
                return new ExactInt(Long.parseLong(lexeme));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Integer overflow", e);
            }
        }
        double d = Double.parseDouble(lexeme);
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("Non-finite number");
        }
        return d;
    }

    /** Advances past JSON whitespace characters. */
    private void skipWs() {
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                pos++;
            } else {
                break;
            }
        }
    }

    /** Wrapper distinguishing exact integral JSON tokens from floating-point tokens. */
    private record ExactInt(long value) {}
}
