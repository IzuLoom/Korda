package io.github.izuloom.korda.mcp.client.internal;

import io.github.izuloom.korda.mcp.McpFailure;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.McpJsonMapperSupplier;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.json.schema.JsonSchemaValidatorSupplier;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

/**
 * Wraps the single service-loaded SDK {@link McpJsonMapper} to enforce strict UTF-8 JSON preflight
 * (duplicate keys, unpaired surrogates, depth/node/string/number bounds, exact number checks) and
 * capture exact raw UTF-8 spans of remote tool schemas and structured tool outputs before SDK map
 * conversion can reorder keys or coerce numbers.
 */
public final class PreflightMapper implements McpJsonMapper {
    private static final int MAX_DEPTH = 32;
    private static final int MAX_NODES = 4_096;
    private static final int MAX_STRING_BYTES = 65_536;
    private static final int MAX_NUMBER_CHARS = 64;
    private static final int MAX_EXPONENT_MAGNITUDE = 1_024;

    private static final JsonFactory STRICT_FACTORY = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_DEPTH)
                    .maxStringLength(MAX_STRING_BYTES)
                    .maxNameLength(MAX_STRING_BYTES)
                    .maxNumberLength(MAX_NUMBER_CHARS)
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    /**
     * Exact raw schema spans captured for a remote tool definition before SDK map deserialization.
     *
     * @param inputSchemaRaw exact UTF-8 JSON span of {@code inputSchema}
     * @param outputSchemaRaw optional exact UTF-8 JSON span of {@code outputSchema}
     */
    public record RawToolSpans(String inputSchemaRaw, Optional<String> outputSchemaRaw) {}

    private final McpJsonMapper delegate;
    private final String traceId;
    private final Map<String, RawToolSpans> capturedToolSpans = new ConcurrentHashMap<>();
    private final Map<String, String> capturedStructuredOutputs = new ConcurrentHashMap<>();
    private volatile String lastStructuredOutputRaw;

    /** Creates a preflight mapper wrapping {@code delegate}. */
    private PreflightMapper(McpJsonMapper delegate, String traceId) {
        this.delegate = delegate;
        this.traceId = traceId;
    }

    /**
     * Verifies via {@link ServiceLoader} that exactly one {@link McpJsonMapperSupplier} and
     * exactly one {@link JsonSchemaValidatorSupplier} are registered, and returns a new
     * {@link PreflightMapper}.
     *
     * @param traceId trace identifier for failure reporting
     * @return preflight-wrapped mapper
     * @throws McpFailure with {@code UNAVAILABLE} if providers are missing or duplicated
     */
    public static PreflightMapper create(String traceId) {
        List<McpJsonMapperSupplier> mappers = new ArrayList<>();
        ServiceLoader.load(McpJsonMapperSupplier.class).forEach(mappers::add);
        if (mappers.size() != 1) {
            throw new McpFailure("UNAVAILABLE", traceId);
        }
        List<JsonSchemaValidatorSupplier> validators = new ArrayList<>();
        ServiceLoader.load(JsonSchemaValidatorSupplier.class).forEach(validators::add);
        if (validators.size() != 1) {
            throw new McpFailure("UNAVAILABLE", traceId);
        }
        McpJsonMapper raw = Objects.requireNonNull(mappers.getFirst().get(), "mapper supplier returned null");
        Objects.requireNonNull(validators.getFirst().get(), "validator supplier returned null");
        return new PreflightMapper(raw, traceId);
    }

    /**
     * Returns the exact raw schema spans captured for {@code toolName} during the most recent
     * listing preflight, if present.
     *
     * @param toolName exact remote tool name
     * @return optional raw schema spans
     */
    public Optional<RawToolSpans> rawToolSpans(String toolName) {
        return Optional.ofNullable(capturedToolSpans.get(toolName));
    }

    /**
     * Returns and clears any raw {@code structuredContent} span captured for the most recent tool
     * call response, falling back to the unkeyed capture if the wire ID was unavailable.
     *
     * @param wireIdKey optional typed wire ID key
     * @return optional exact raw JSON object span
     */
    public Optional<String> consumeStructuredOutputRaw(String wireIdKey) {
        if (wireIdKey != null) {
            String keyed = capturedStructuredOutputs.remove(wireIdKey);
            if (keyed != null) {
                return Optional.of(keyed);
            }
        }
        String fallback = lastStructuredOutputRaw;
        lastStructuredOutputRaw = null;
        return Optional.ofNullable(fallback);
    }

    /** Clears captured schema spans at the start of a fresh listing page. */
    public void clearToolSpans() {
        capturedToolSpans.clear();
    }

    /** Preflights UTF-8 string JSON, captures raw spans, and delegates to the SDK mapper. */
    @Override
    public <T> T readValue(String content, Class<T> type) throws IOException {
        Objects.requireNonNull(content, "content");
        byte[] bytes = preflightString(content);
        captureSpans(bytes);
        return delegate.readValue(content, type);
    }

    /** Preflights raw UTF-8 bytes, captures raw spans, and delegates to the SDK mapper. */
    @Override
    public <T> T readValue(byte[] content, Class<T> type) throws IOException {
        Objects.requireNonNull(content, "content");
        preflightBytes(content);
        captureSpans(content);
        return delegate.readValue(content, type);
    }

    /** Preflights UTF-8 string JSON with a generic {@link TypeRef}, captures spans, and delegates. */
    @Override
    public <T> T readValue(String content, TypeRef<T> type) throws IOException {
        Objects.requireNonNull(content, "content");
        byte[] bytes = preflightString(content);
        captureSpans(bytes);
        return delegate.readValue(content, type);
    }

    /** Preflights raw UTF-8 bytes with a generic {@link TypeRef}, captures spans, and delegates. */
    @Override
    public <T> T readValue(byte[] content, TypeRef<T> type) throws IOException {
        Objects.requireNonNull(content, "content");
        preflightBytes(content);
        captureSpans(content);
        return delegate.readValue(content, type);
    }

    /** Delegates object conversion to the underlying SDK mapper. */
    @Override
    public <T> T convertValue(Object fromValue, Class<T> type) {
        return delegate.convertValue(fromValue, type);
    }

    /** Delegates generic object conversion to the underlying SDK mapper. */
    @Override
    public <T> T convertValue(Object fromValue, TypeRef<T> type) {
        return delegate.convertValue(fromValue, type);
    }

    /** Serializes {@code value} to a JSON string and verifies it stays within the 1 MiB frame cap. */
    @Override
    public String writeValueAsString(Object value) throws IOException {
        String text = delegate.writeValueAsString(value);
        if (ClientChecks.utf8ByteLength(text) > ClientChecks.MAX_FRAME_BYTES) {
            throw new IOException("Outbound JSON frame exceeds 1 MiB limit");
        }
        return text;
    }

    /** Serializes {@code value} to UTF-8 bytes and verifies it stays within the 1 MiB frame cap. */
    @Override
    public byte[] writeValueAsBytes(Object value) throws IOException {
        byte[] bytes = delegate.writeValueAsBytes(value);
        if (bytes.length > ClientChecks.MAX_FRAME_BYTES) {
            throw new IOException("Outbound JSON frame exceeds 1 MiB limit");
        }
        return bytes;
    }

    /**
     * Parses a strict JSON object string into a Java {@code Map<String, Object>} while enforcing
     * exact numeric round-trip fidelity (rejecting values like {@code 1e-999}, {@code 1e309}, or
     * {@code 0.12345678901234567891} that would lose precision when passed through an SDK map).
     *
     * @param jsonObject exact validated arguments JSON object
     * @param traceId trace identifier for failure reporting
     * @return map suitable for SDK tool invocation
     */
    public static Map<String, Object> parseArgumentsForSdk(String jsonObject, String traceId) {
        byte[] bytes = jsonObject.getBytes(StandardCharsets.UTF_8);
        try {
            preflightBytesStatic(bytes, traceId, true);
        } catch (IOException e) {
            throw new McpFailure("BAD_INPUT", traceId);
        }
        try (JsonParser p = STRICT_FACTORY.createParser(ObjectReadContext.empty(), bytes)) {
            JsonToken first = p.nextToken();
            if (first != JsonToken.START_OBJECT) {
                throw new McpFailure("BAD_INPUT", traceId);
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) readExactValue(p, first, traceId, "BAD_INPUT");
            if (p.nextToken() != null) {
                throw new McpFailure("BAD_INPUT", traceId);
            }
            return result;
        } catch (McpFailure f) {
            throw f;
        } catch (Exception e) {
            throw new McpFailure("BAD_INPUT", traceId);
        }
    }

    /** Validates a string for unpaired surrogates, converts to UTF-8, and runs strict byte preflight. */
    private byte[] preflightString(String content) throws IOException {
        if (ClientChecks.hasUnpairedSurrogate(content)) {
            throw new IOException("Unpaired surrogate in JSON input");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        preflightBytes(bytes);
        return bytes;
    }

    /** Runs strict UTF-8 and Jackson token preflight over raw JSON bytes. */
    private void preflightBytes(byte[] bytes) throws IOException {
        preflightBytesStatic(bytes, traceId, false);
    }

    /** Enforces strict UTF-8, duplicate key detection, depth, node, string, and numeric bounds. */
    private static void preflightBytesStatic(byte[] bytes, String traceId, boolean enforceSdkNumberRoundTrip)
            throws IOException {
        StrictBody.decodeStrictUtf8(bytes, ClientChecks.MAX_FRAME_BYTES, traceId);
        try (JsonParser p = STRICT_FACTORY.createParser(ObjectReadContext.empty(), bytes)) {
            JsonToken first = p.nextToken();
            if (first == null) {
                throw new IOException("Empty JSON document");
            }
            int[] nodes = {0};
            walkToken(p, first, 1, nodes, enforceSdkNumberRoundTrip);
            if (p.nextToken() != null) {
                throw new IOException("Trailing data after JSON root");
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Strict JSON preflight rejected payload", e);
        }
    }

    /** Recursively validates JSON structure, duplicate keys, string sizes, and numeric exactness. */
    private static void walkToken(
            JsonParser p, JsonToken token, int depth, int[] nodes, boolean enforceSdkNumberRoundTrip)
            throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("JSON nesting depth exceeds " + MAX_DEPTH);
        }
        nodes[0]++;
        if (nodes[0] > MAX_NODES) {
            throw new IOException("JSON node count exceeds " + MAX_NODES);
        }
        switch (token) {
            case START_OBJECT -> {
                Set<String> keys = new HashSet<>();
                while (true) {
                    JsonToken next = p.nextToken();
                    if (next == null) {
                        throw new IOException("Unterminated JSON object");
                    }
                    if (next == JsonToken.END_OBJECT) {
                        return;
                    }
                    if (next != JsonToken.PROPERTY_NAME) {
                        throw new IOException("Expected property name");
                    }
                    String name = p.currentName();
                    if (ClientChecks.hasUnpairedSurrogate(name)
                            || ClientChecks.utf8ByteLength(name) > MAX_STRING_BYTES) {
                        throw new IOException("Property name invalid or over limit");
                    }
                    if (!keys.add(name)) {
                        throw new IOException("Duplicate JSON property name");
                    }
                    JsonToken val = p.nextToken();
                    if (val == null) {
                        throw new IOException("Missing value for JSON property");
                    }
                    walkToken(p, val, depth + 1, nodes, enforceSdkNumberRoundTrip);
                }
            }
            case START_ARRAY -> {
                while (true) {
                    JsonToken next = p.nextToken();
                    if (next == null) {
                        throw new IOException("Unterminated JSON array");
                    }
                    if (next == JsonToken.END_ARRAY) {
                        return;
                    }
                    walkToken(p, next, depth + 1, nodes, enforceSdkNumberRoundTrip);
                }
            }
            case VALUE_STRING -> {
                String text = p.getString();
                if (ClientChecks.hasUnpairedSurrogate(text)
                        || ClientChecks.utf8ByteLength(text) > MAX_STRING_BYTES) {
                    throw new IOException("JSON string invalid or exceeds 64 KiB");
                }
            }
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> {
                String raw = p.getString();
                validateNumberToken(raw, enforceSdkNumberRoundTrip);
            }
            case VALUE_TRUE, VALUE_FALSE, VALUE_NULL -> {
                // Valid scalar token.
            }
            default -> throw new IOException("Unexpected JSON token: " + token);
        }
    }

    /** Validates finite number length, exponent magnitude, and optional exact SDK double round-trip. */
    private static void validateNumberToken(String raw, boolean enforceSdkNumberRoundTrip) throws IOException {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_NUMBER_CHARS) {
            throw new IOException("Numeric token exceeds 64 characters");
        }
        int eIdx = Math.max(raw.indexOf('e'), raw.indexOf('E'));
        if (eIdx >= 0) {
            String expStr = raw.substring(eIdx + 1);
            try {
                int exp = Integer.parseInt(expStr);
                if (Math.abs(exp) > MAX_EXPONENT_MAGNITUDE) {
                    throw new IOException("Numeric exponent magnitude exceeds 1024");
                }
            } catch (NumberFormatException ex) {
                throw new IOException("Invalid numeric exponent", ex);
            }
        }
        BigDecimal exact;
        try {
            exact = new BigDecimal(raw);
        } catch (NumberFormatException ex) {
            throw new IOException("Malformed numeric token", ex);
        }
        if (enforceSdkNumberRoundTrip) {
            boolean isIntegralLiteral = raw.indexOf('.') < 0 && eIdx < 0;
            if (isIntegralLiteral) {
                BigInteger bi = exact.toBigIntegerExact();
                if (bi.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0
                        || bi.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                    throw new IOException("Integer out of exact long range for SDK boundary");
                }
            } else {
                double d = exact.doubleValue();
                if (!Double.isFinite(d)) {
                    throw new IOException("Non-finite double at SDK boundary");
                }
                if (BigDecimal.valueOf(d).compareTo(exact) != 0) {
                    throw new IOException("Fractional value loses precision at SDK boundary");
                }
            }
        }
    }

    /** Reads an exact JSON tree with validated Java numeric types for SDK map arguments. */
    private static Object readExactValue(JsonParser p, JsonToken token, String traceId, String errCode)
            throws IOException {
        return switch (token) {
            case START_OBJECT -> {
                Map<String, Object> map = new HashMap<>();
                while (true) {
                    JsonToken next = p.nextToken();
                    if (next == JsonToken.END_OBJECT) {
                        yield map;
                    }
                    String key = p.currentName();
                    JsonToken val = p.nextToken();
                    map.put(key, readExactValue(p, val, traceId, errCode));
                }
            }
            case START_ARRAY -> {
                List<Object> list = new ArrayList<>();
                while (true) {
                    JsonToken next = p.nextToken();
                    if (next == JsonToken.END_ARRAY) {
                        yield list;
                    }
                    list.add(readExactValue(p, next, traceId, errCode));
                }
            }
            case VALUE_STRING -> p.getString();
            case VALUE_NUMBER_INT -> {
                String raw = p.getString();
                BigInteger bi = new BigInteger(raw);
                if (bi.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) >= 0
                        && bi.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) <= 0) {
                    yield bi.intValue();
                }
                yield bi.longValueExact();
            }
            case VALUE_NUMBER_FLOAT -> {
                BigDecimal bd = new BigDecimal(p.getString());
                double d = bd.doubleValue();
                if (!Double.isFinite(d) || BigDecimal.valueOf(d).compareTo(bd) != 0) {
                    throw new McpFailure(errCode, traceId);
                }
                yield d;
            }
            case VALUE_TRUE -> Boolean.TRUE;
            case VALUE_FALSE -> Boolean.FALSE;
            case VALUE_NULL -> null;
            default -> throw new McpFailure(errCode, traceId);
        };
    }

    /**
     * Scans raw UTF-8 JSON bytes to capture exact object spans for {@code tools[*].inputSchema},
     * {@code tools[*].outputSchema}, and {@code structuredContent} prior to SDK deserialization.
     */
    private void captureSpans(byte[] bytes) {
        try {
            RawSpanScanner scanner = new RawSpanScanner(bytes);
            scanner.scan(capturedToolSpans, capturedStructuredOutputs, raw -> lastStructuredOutputRaw = raw);
        } catch (Exception ignored) {
            // Preflight already validated syntax; span scanning is best-effort for matching shapes.
        }
    }

    /** Byte-offset JSON scanner capturing exact raw UTF-8 spans from opening brace to matching close. */
    private static final class RawSpanScanner {
        private final byte[] bytes;
        private int pos;

        /** Creates a scanner over raw UTF-8 JSON {@code bytes}. */
        private RawSpanScanner(byte[] bytes) {
            this.bytes = bytes;
        }

        /** Scans a JSON-RPC response or result object for tool schemas and structuredContent spans. */
        private void scan(
                Map<String, RawToolSpans> toolSpans,
                Map<String, String> keyedStructured,
                java.util.function.Consumer<String> lastStructured) {
            skipWs();
            if (pos >= bytes.length || bytes[pos] != '{') {
                return;
            }
            pos++;
            String rpcId = null;
            String structuredFound = null;
            while (pos < bytes.length) {
                skipWs();
                if (pos < bytes.length && bytes[pos] == '}') {
                    pos++;
                    break;
                }
                String key = readString();
                skipWs();
                if (pos >= bytes.length || bytes[pos] != ':') {
                    return;
                }
                pos++;
                skipWs();
                if ("id".equals(key)) {
                    rpcId = readIdToken();
                } else if ("result".equals(key) && pos < bytes.length && bytes[pos] == '{') {
                    structuredFound = scanResultObject(toolSpans);
                } else if ("tools".equals(key) && pos < bytes.length && bytes[pos] == '[') {
                    scanToolsArray(toolSpans);
                } else if ("structuredContent".equals(key) && pos < bytes.length && bytes[pos] == '{') {
                    structuredFound = captureObjectSpan();
                } else {
                    skipValue();
                }
                skipWs();
                if (pos < bytes.length && bytes[pos] == ',') {
                    pos++;
                }
            }
            if (structuredFound != null) {
                lastStructured.accept(structuredFound);
                if (rpcId != null) {
                    keyedStructured.put(rpcId, structuredFound);
                }
            }
        }

        /** Scans a JSON-RPC {@code result} object for {@code tools} or {@code structuredContent}. */
        private String scanResultObject(Map<String, RawToolSpans> toolSpans) {
            pos++; // '{'
            String structured = null;
            while (pos < bytes.length) {
                skipWs();
                if (pos < bytes.length && bytes[pos] == '}') {
                    pos++;
                    break;
                }
                String key = readString();
                skipWs();
                if (pos >= bytes.length || bytes[pos] != ':') {
                    return structured;
                }
                pos++;
                skipWs();
                if ("tools".equals(key) && pos < bytes.length && bytes[pos] == '[') {
                    scanToolsArray(toolSpans);
                } else if ("structuredContent".equals(key) && pos < bytes.length && bytes[pos] == '{') {
                    structured = captureObjectSpan();
                } else {
                    skipValue();
                }
                skipWs();
                if (pos < bytes.length && bytes[pos] == ',') {
                    pos++;
                }
            }
            return structured;
        }

        /** Scans a {@code tools} array and captures each tool's raw input and output schema spans. */
        private void scanToolsArray(Map<String, RawToolSpans> toolSpans) {
            pos++; // '['
            while (pos < bytes.length) {
                skipWs();
                if (pos < bytes.length && bytes[pos] == ']') {
                    pos++;
                    break;
                }
                if (pos < bytes.length && bytes[pos] == '{') {
                    scanSingleTool(toolSpans);
                } else {
                    skipValue();
                }
                skipWs();
                if (pos < bytes.length && bytes[pos] == ',') {
                    pos++;
                }
            }
        }

        /** Scans one tool entry object for {@code name}, {@code inputSchema}, and {@code outputSchema}. */
        private void scanSingleTool(Map<String, RawToolSpans> toolSpans) {
            pos++; // '{'
            String name = null;
            String inputRaw = null;
            String outputRaw = null;
            while (pos < bytes.length) {
                skipWs();
                if (pos < bytes.length && bytes[pos] == '}') {
                    pos++;
                    break;
                }
                String key = readString();
                skipWs();
                if (pos >= bytes.length || bytes[pos] != ':') {
                    return;
                }
                pos++;
                skipWs();
                if ("name".equals(key) && pos < bytes.length && bytes[pos] == '"') {
                    name = readString();
                } else if ("inputSchema".equals(key) && pos < bytes.length && bytes[pos] == '{') {
                    inputRaw = captureObjectSpan();
                } else if ("outputSchema".equals(key) && pos < bytes.length && bytes[pos] == '{') {
                    outputRaw = captureObjectSpan();
                } else {
                    skipValue();
                }
                skipWs();
                if (pos < bytes.length && bytes[pos] == ',') {
                    pos++;
                }
            }
            if (name != null && inputRaw != null) {
                toolSpans.put(name, new RawToolSpans(inputRaw, Optional.ofNullable(outputRaw)));
            }
        }

        /** Captures the exact UTF-8 slice from opening '{' through matching closing '}' inclusive. */
        private String captureObjectSpan() {
            int start = pos;
            skipObject();
            return new String(bytes, start, pos - start, StandardCharsets.UTF_8);
        }

        /** Reads a typed JSON-RPC ID token as a disambiguated string key. */
        private String readIdToken() {
            int start = pos;
            if (pos < bytes.length && bytes[pos] == '"') {
                return "s:" + readString();
            }
            skipValue();
            return "n:" + new String(bytes, start, pos - start, StandardCharsets.UTF_8).trim();
        }

        /** Skips an arbitrary JSON value starting at {@code pos}. */
        private void skipValue() {
            skipWs();
            if (pos >= bytes.length) {
                return;
            }
            byte b = bytes[pos];
            if (b == '{') {
                skipObject();
            } else if (b == '[') {
                skipArray();
            } else if (b == '"') {
                skipString();
            } else {
                while (pos < bytes.length) {
                    byte c = bytes[pos];
                    if (c == ',' || c == '}' || c == ']' || c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                        break;
                    }
                    pos++;
                }
            }
        }

        /** Skips a balanced JSON object. */
        private void skipObject() {
            int depth = 0;
            while (pos < bytes.length) {
                byte b = bytes[pos];
                if (b == '"') {
                    skipString();
                } else if (b == '{') {
                    depth++;
                    pos++;
                } else if (b == '}') {
                    depth--;
                    pos++;
                    if (depth == 0) {
                        return;
                    }
                } else {
                    pos++;
                }
            }
        }

        /** Skips a balanced JSON array. */
        private void skipArray() {
            int depth = 0;
            while (pos < bytes.length) {
                byte b = bytes[pos];
                if (b == '"') {
                    skipString();
                } else if (b == '[') {
                    depth++;
                    pos++;
                } else if (b == ']') {
                    depth--;
                    pos++;
                    if (depth == 0) {
                        return;
                    }
                } else {
                    pos++;
                }
            }
        }

        /** Skips a JSON string literal respecting backslash escapes. */
        private void skipString() {
            pos++; // opening quote
            while (pos < bytes.length) {
                byte b = bytes[pos++];
                if (b == '\\') {
                    if (pos < bytes.length) {
                        pos++;
                    }
                } else if (b == '"') {
                    return;
                }
            }
        }

        /** Reads and unescapes a JSON string literal via Jackson's parser for exact Unicode decoding. */
        private String readString() {
            int start = pos;
            skipString();
            try (JsonParser p = STRICT_FACTORY.createParser(ObjectReadContext.empty(), bytes, start, pos - start)) {
                if (p.nextToken() == JsonToken.VALUE_STRING) {
                    return p.getString();
                }
            } catch (Exception ignored) {
                // Fall through to raw unquoted slice.
            }
            return new String(bytes, start + 1, Math.max(0, pos - start - 2), StandardCharsets.UTF_8);
        }

        /** Advances past JSON whitespace characters. */
        private void skipWs() {
            while (pos < bytes.length) {
                byte b = bytes[pos];
                if (b == ' ' || b == '\t' || b == '\n' || b == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }
}
