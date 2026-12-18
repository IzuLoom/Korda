package io.github.izuloom.korda.mcp.server.internal;

import io.github.izuloom.korda.mcp.McpFailure;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.McpJsonMapperSupplier;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.json.schema.JsonSchemaValidatorSupplier;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
 * Preflight wrapper around the single service-loaded SDK {@link McpJsonMapper} that enforces
 * strict UTF-8 JSON rules (no batches, no duplicate keys, no explicit null arguments, bounded
 * depth/nodes/strings/numbers) and captures exact raw UTF-8 argument spans (MS13) keyed by typed
 * JSON-RPC request ID before SDK map deserialization.
 */
public final class ServerPreflightMapper implements McpJsonMapper {
    private static final int MAX_DEPTH = 32;
    private static final int MAX_NODES = 4_096;
    private static final int MAX_STRING_BYTES = 65_536;
    private static final int MAX_NUMBER_CHARS = 64;
    private static final int MAX_EXPONENT_MAGNITUDE = 1_024;
    private static final long MAX_SAFE_JSON_INT = 9_007_199_254_740_991L;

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
     * Captured raw JSON-RPC ingress envelope details from preflight scanning.
     *
     * @param typedIdKey disambiguated string/numeric ID key ({@code null} for notifications)
     * @param rawIdJson exact raw JSON ID token ({@code null} for notifications)
     * @param method top-level JSON-RPC method name
     * @param protocolVersion optional protocolVersion from {@code params._meta} or {@code params}
     * @param primitiveName optional {@code params.name} or {@code params.uri}
     * @param rawArgumentsSpan exact UTF-8 span of {@code params.arguments} (or {@code "{}"} when absent)
     * @param explicitNullArguments whether {@code params.arguments} was explicitly {@code null}
     * @param hasMeta whether {@code params._meta} was present
     */
    public record PreflightEnvelope(
            String typedIdKey,
            String rawIdJson,
            String method,
            String protocolVersion,
            String primitiveName,
            String rawArgumentsSpan,
            boolean explicitNullArguments,
            boolean hasMeta) {}

    private final McpJsonMapper delegate;
    private final JsonSchemaValidator validator;
    private final String traceId;
    private final Map<String, String> capturedArgumentSpans = new ConcurrentHashMap<>();
    private final Map<String, String> capturedByToolNameFallback = new ConcurrentHashMap<>();

    /** Creates a server preflight mapper wrapping {@code delegate} and {@code validator}. */
    private ServerPreflightMapper(McpJsonMapper delegate, JsonSchemaValidator validator, String traceId) {
        this.delegate = delegate;
        this.validator = validator;
        this.traceId = traceId;
    }

    /**
     * Loads and verifies that exactly one {@link McpJsonMapperSupplier} and one
     * {@link JsonSchemaValidatorSupplier} exist on the classpath.
     *
     * @param traceId trace identifier for failure reporting
     * @return preflight-wrapped server mapper
     * @throws McpFailure with {@code UNAVAILABLE} if providers are missing or duplicated
     */
    public static ServerPreflightMapper create(String traceId) {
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
        McpJsonMapper rawMapper = Objects.requireNonNull(mappers.getFirst().get(), "mapper supplier returned null");
        JsonSchemaValidator rawVal = Objects.requireNonNull(validators.getFirst().get(), "validator supplier returned null");
        return new ServerPreflightMapper(rawMapper, rawVal, traceId);
    }

    /** Returns the verified single SDK {@link JsonSchemaValidator}. */
    public JsonSchemaValidator validator() {
        return validator;
    }

    /**
     * Records a raw UTF-8 argument span captured for an inbound tool call so dispatch hands the
     * exact bytes to {@code ToolRequest.argumentsJson()}.
     *
     * @param typedIdKey optional typed wire ID key
     * @param toolName optional tool name fallback key
     * @param rawArgumentsSpan exact UTF-8 JSON span
     */
    public void recordRawArgumentsSpan(String typedIdKey, String toolName, String rawArgumentsSpan) {
        if (rawArgumentsSpan == null) {
            return;
        }
        if (typedIdKey != null) {
            capturedArgumentSpans.put(typedIdKey, rawArgumentsSpan);
        }
        if (toolName != null) {
            capturedByToolNameFallback.put(toolName, rawArgumentsSpan);
        }
    }

    /**
     * Consumes and returns the exact raw UTF-8 argument span for the given typed wire ID (or tool
     * name fallback if the SDK context omits request ID).
     *
     * @param requestId raw SDK request ID object (Integer, Long, String, or null)
     * @param toolName tool name for fallback lookup
     * @return optional exact raw JSON span
     */
    public Optional<String> consumeRawArgumentsSpan(Object requestId, String toolName) {
        String key = typedIdKeyFromObject(requestId);
        if (key != null) {
            String span = capturedArgumentSpans.remove(key);
            if (span != null) {
                return Optional.of(span);
            }
        }
        if (toolName != null) {
            String fallback = capturedByToolNameFallback.remove(toolName);
            if (fallback != null) {
                return Optional.of(fallback);
            }
        }
        return Optional.empty();
    }

    /** Clears any retained raw span for {@code typedIdKey} on error or cancellation. */
    public void clearRawArgumentsSpan(String typedIdKey) {
        if (typedIdKey != null) {
            capturedArgumentSpans.remove(typedIdKey);
        }
    }

    /**
     * Performs complete strict UTF-8 and JSON-RPC envelope preflight on raw inbound request bytes,
     * rejecting batches, non-2.0 versions, invalid IDs, duplicate keys, explicit null arguments,
     * and size/depth/node violations before any SDK handler runs.
     *
     * @param bytes raw UTF-8 request bytes
     * @param traceId trace identifier for failure reporting
     * @return parsed preflight envelope with exact raw argument spans
     * @throws PreflightException carrying the exact JSON-RPC error code ({@code -32700}, {@code -32600},
     *     or {@code -32602}) and optional raw ID token
     */
    public static PreflightEnvelope preflightRequest(byte[] bytes, String traceId) throws PreflightException {
        try {
            ServerChecks.decodeStrictUtf8(bytes, ServerChecks.MAX_FRAME_BYTES, traceId);
        } catch (McpFailure f) {
            throw new PreflightException(-32700, "Parse error", null);
        }
        // First validate strict JSON syntax, duplicate keys, depth, nodes, strings, and numbers.
        try (JsonParser p = STRICT_FACTORY.createParser(ObjectReadContext.empty(), bytes)) {
            JsonToken first = p.nextToken();
            if (first == null) {
                throw new PreflightException(-32700, "Parse error", null);
            }
            if (first == JsonToken.START_ARRAY) {
                throw new PreflightException(-32600, "Invalid Request", null);
            }
            if (first != JsonToken.START_OBJECT) {
                throw new PreflightException(-32600, "Invalid Request", null);
            }
            int[] nodes = {0};
            walkToken(p, first, 1, nodes);
            if (p.nextToken() != null) {
                throw new PreflightException(-32700, "Parse error", null);
            }
        } catch (PreflightException pe) {
            throw pe;
        } catch (Exception e) {
            throw new PreflightException(-32700, "Parse error", null);
        }

        // Scan raw UTF-8 byte spans and verify JSON-RPC 2.0 envelope invariants.
        EnvelopeScanner scanner = new EnvelopeScanner(bytes);
        return scanner.scan();
    }

    /** Preflights JSON string and records raw argument span before delegating to SDK mapper. */
    @Override
    public <T> T readValue(String content, Class<T> type) throws IOException {
        Objects.requireNonNull(content, "content");
        if (ServerChecks.hasUnpairedSurrogate(content)) {
            throw new IOException("Unpaired surrogate in JSON input");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        preflightForMapper(bytes);
        return delegate.readValue(content, type);
    }

    /** Preflights raw JSON bytes and records raw argument span before delegating to SDK mapper. */
    @Override
    public <T> T readValue(byte[] content, Class<T> type) throws IOException {
        Objects.requireNonNull(content, "content");
        preflightForMapper(content);
        return delegate.readValue(content, type);
    }

    /** Preflights JSON string with TypeRef before delegating to SDK mapper. */
    @Override
    public <T> T readValue(String content, TypeRef<T> type) throws IOException {
        Objects.requireNonNull(content, "content");
        if (ServerChecks.hasUnpairedSurrogate(content)) {
            throw new IOException("Unpaired surrogate in JSON input");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        preflightForMapper(bytes);
        return delegate.readValue(content, type);
    }

    /** Preflights raw JSON bytes with TypeRef before delegating to SDK mapper. */
    @Override
    public <T> T readValue(byte[] content, TypeRef<T> type) throws IOException {
        Objects.requireNonNull(content, "content");
        preflightForMapper(content);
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

    /** Serializes {@code value} and verifies the 1 MiB frame bound. */
    @Override
    public String writeValueAsString(Object value) throws IOException {
        String text = delegate.writeValueAsString(value);
        if (ServerChecks.utf8ByteLength(text) > ServerChecks.MAX_FRAME_BYTES) {
            throw new IOException("Serialized JSON exceeds 1 MiB frame cap");
        }
        return text;
    }

    /** Serializes {@code value} to UTF-8 bytes and verifies the 1 MiB frame bound. */
    @Override
    public byte[] writeValueAsBytes(Object value) throws IOException {
        byte[] bytes = delegate.writeValueAsBytes(value);
        if (bytes.length > ServerChecks.MAX_FRAME_BYTES) {
            throw new IOException("Serialized JSON exceeds 1 MiB frame cap");
        }
        return bytes;
    }

    /** Computes a typed disambiguation key distinguishing string and integer JSON-RPC IDs. */
    public static String typedIdKeyFromObject(Object id) {
        if (id == null) {
            return null;
        }
        if (id instanceof String s) {
            return "s:" + s;
        }
        if (id instanceof Number n) {
            return "n:" + n.longValue();
        }
        return "o:" + id;
    }

    /** Validates strict JSON structure and captures any {@code tools/call} raw argument span. */
    private void preflightForMapper(byte[] bytes) throws IOException {
        try {
            ServerChecks.decodeStrictUtf8(bytes, ServerChecks.MAX_FRAME_BYTES, traceId);
            try (JsonParser p = STRICT_FACTORY.createParser(ObjectReadContext.empty(), bytes)) {
                JsonToken first = p.nextToken();
                if (first == null) {
                    throw new IOException("Empty JSON payload");
                }
                int[] nodes = {0};
                walkToken(p, first, 1, nodes);
                if (p.nextToken() != null) {
                    throw new IOException("Trailing JSON token");
                }
            }
            if (bytes.length > 0 && bytes[0] == '{') {
                EnvelopeScanner scanner = new EnvelopeScanner(bytes);
                PreflightEnvelope env = scanner.scanLenient();
                if (env != null && "tools/call".equals(env.method())) {
                    if (env.explicitNullArguments()) {
                        throw new IOException("Explicit null arguments rejected at ingress");
                    }
                    recordRawArgumentsSpan(env.typedIdKey(), env.primitiveName(), env.rawArgumentsSpan());
                }
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Strict JSON preflight failed", e);
        }
    }

    /** Recursively validates JSON tokens, duplicate keys, depth, node count, string, and numeric bounds. */
    private static void walkToken(JsonParser p, JsonToken token, int depth, int[] nodes) throws IOException {
        if (depth > MAX_DEPTH) {
            throw new IOException("Depth exceeds 32");
        }
        nodes[0]++;
        if (nodes[0] > MAX_NODES) {
            throw new IOException("Node count exceeds 4096");
        }
        switch (token) {
            case START_OBJECT -> {
                Set<String> keys = new HashSet<>();
                while (true) {
                    JsonToken next = p.nextToken();
                    if (next == null) {
                        throw new IOException("Unterminated object");
                    }
                    if (next == JsonToken.END_OBJECT) {
                        return;
                    }
                    if (next != JsonToken.PROPERTY_NAME) {
                        throw new IOException("Expected property name");
                    }
                    String name = p.currentName();
                    if (ServerChecks.hasUnpairedSurrogate(name)
                            || ServerChecks.utf8ByteLength(name) > MAX_STRING_BYTES) {
                        throw new IOException("Property name invalid");
                    }
                    if (!keys.add(name)) {
                        throw new IOException("Duplicate key");
                    }
                    JsonToken val = p.nextToken();
                    if (val == null) {
                        throw new IOException("Missing property value");
                    }
                    walkToken(p, val, depth + 1, nodes);
                }
            }
            case START_ARRAY -> {
                while (true) {
                    JsonToken next = p.nextToken();
                    if (next == null) {
                        throw new IOException("Unterminated array");
                    }
                    if (next == JsonToken.END_ARRAY) {
                        return;
                    }
                    walkToken(p, next, depth + 1, nodes);
                }
            }
            case VALUE_STRING -> {
                String text = p.getString();
                if (ServerChecks.hasUnpairedSurrogate(text)
                        || ServerChecks.utf8ByteLength(text) > MAX_STRING_BYTES) {
                    throw new IOException("String exceeds 64 KiB or has unpaired surrogate");
                }
            }
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> {
                String raw = p.getString();
                if (raw == null || raw.isEmpty() || raw.length() > MAX_NUMBER_CHARS) {
                    throw new IOException("Number exceeds 64 chars");
                }
                int eIdx = Math.max(raw.indexOf('e'), raw.indexOf('E'));
                if (eIdx >= 0) {
                    int exp = Integer.parseInt(raw.substring(eIdx + 1));
                    if (Math.abs(exp) > MAX_EXPONENT_MAGNITUDE) {
                        throw new IOException("Exponent exceeds 1024");
                    }
                }
                new BigDecimal(raw);
            }
            case VALUE_TRUE, VALUE_FALSE, VALUE_NULL -> {
                // Valid scalar.
            }
            default -> throw new IOException("Unexpected token " + token);
        }
    }

    /** Checked exception signalling a JSON-RPC preflight refusal with sanitized code and optional ID. */
    public static final class PreflightException extends Exception {
        private static final long serialVersionUID = 1L;
        private final int jsonRpcCode;
        private final String safeMessage;
        private final String rawIdJson;

        /** Creates a preflight exception with JSON-RPC error code, safe message, and optional raw ID token. */
        public PreflightException(int jsonRpcCode, String safeMessage, String rawIdJson) {
            super(safeMessage);
            this.jsonRpcCode = jsonRpcCode;
            this.safeMessage = safeMessage;
            this.rawIdJson = rawIdJson;
        }

        /** Returns the JSON-RPC error code (-32700, -32600, or -32602). */
        public int jsonRpcCode() {
            return jsonRpcCode;
        }

        /** Returns the constant sanitized JSON-RPC message. */
        public String safeMessage() {
            return safeMessage;
        }

        /** Returns the raw JSON ID token if a legal ID was parsed, or null. */
        public String rawIdJson() {
            return rawIdJson;
        }
    }

    /** Byte-offset JSON-RPC request scanner validating envelope rules and capturing exact raw argument spans. */
    private static final class EnvelopeScanner {
        private final byte[] bytes;
        private int pos;

        /** Creates a scanner over raw UTF-8 JSON bytes. */
        private EnvelopeScanner(byte[] bytes) {
            this.bytes = bytes;
        }

        /** Scans and strictly validates a JSON-RPC 2.0 request envelope. */
        private PreflightEnvelope scan() throws PreflightException {
            skipWs();
            if (pos >= bytes.length || bytes[pos] != '{') {
                throw new PreflightException(-32600, "Invalid Request", null);
            }
            pos++;
            String jsonrpc = null;
            String method = null;
            String typedIdKey = null;
            String rawIdJson = null;
            boolean idPresent = false;
            boolean idInvalid = false;
            String protocolVersion = null;
            String primitiveName = null;
            String rawArgumentsSpan = "{}";
            boolean explicitNullArguments = false;
            boolean hasMeta = false;
            boolean paramsInvalid = false;

            while (pos < bytes.length) {
                skipWs();
                if (pos < bytes.length && bytes[pos] == '}') {
                    pos++;
                    break;
                }
                String key = readString();
                skipWs();
                if (pos >= bytes.length || bytes[pos] != ':') {
                    throw new PreflightException(-32700, "Parse error", null);
                }
                pos++;
                skipWs();
                switch (key) {
                    case "jsonrpc" -> {
                        if (pos < bytes.length && bytes[pos] == '"') {
                            jsonrpc = readString();
                        } else {
                            skipValue();
                            jsonrpc = "";
                        }
                    }
                    case "method" -> {
                        if (pos < bytes.length && bytes[pos] == '"') {
                            method = readString();
                        } else {
                            skipValue();
                            method = "";
                        }
                    }
                    case "id" -> {
                        idPresent = true;
                        int idStart = pos;
                        if (pos < bytes.length && bytes[pos] == '"') {
                            String idStr = readString();
                            rawIdJson = new String(bytes, idStart, pos - idStart, StandardCharsets.UTF_8);
                            if (idStr.isEmpty() || ServerChecks.utf8ByteLength(idStr) > 128) {
                                idInvalid = true;
                            } else {
                                typedIdKey = "s:" + idStr;
                            }
                        } else if (pos < bytes.length && (bytes[pos] == '-' || (bytes[pos] >= '0' && bytes[pos] <= '9'))) {
                            skipValue();
                            rawIdJson = new String(bytes, idStart, pos - idStart, StandardCharsets.UTF_8).trim();
                            try {
                                BigInteger bi = new BigInteger(rawIdJson);
                                if (bi.abs().compareTo(BigInteger.valueOf(MAX_SAFE_JSON_INT)) > 0) {
                                    idInvalid = true;
                                } else {
                                    typedIdKey = "n:" + bi.longValueExact();
                                }
                            } catch (Exception ex) {
                                idInvalid = true;
                            }
                        } else {
                            skipValue();
                            idInvalid = true;
                        }
                    }
                    case "params" -> {
                        if (pos < bytes.length && bytes[pos] == '{') {
                            ParamsResult pr = scanParams();
                            protocolVersion = pr.protocolVersion;
                            primitiveName = pr.primitiveName;
                            rawArgumentsSpan = pr.rawArgumentsSpan;
                            explicitNullArguments = pr.explicitNullArguments;
                            hasMeta = pr.hasMeta;
                        } else {
                            skipValue();
                            paramsInvalid = true;
                        }
                    }
                    default -> skipValue();
                }
                skipWs();
                if (pos < bytes.length && bytes[pos] == ',') {
                    pos++;
                }
            }

            if (!"2.0".equals(jsonrpc) || method == null || method.isEmpty() || idInvalid) {
                throw new PreflightException(-32600, "Invalid Request", idInvalid ? null : rawIdJson);
            }
            if (paramsInvalid) {
                throw new PreflightException(-32602, "Invalid params", rawIdJson);
            }
            if ("tools/call".equals(method) && explicitNullArguments) {
                throw new PreflightException(-32602, "Invalid params", rawIdJson);
            }
            return new PreflightEnvelope(
                    idPresent ? typedIdKey : null,
                    idPresent ? rawIdJson : null,
                    method,
                    protocolVersion,
                    primitiveName,
                    rawArgumentsSpan,
                    explicitNullArguments,
                    hasMeta);
        }

        /** Lenient scan used inside {@link McpJsonMapper#readValue} to capture raw argument spans without throwing on responses. */
        private PreflightEnvelope scanLenient() {
            try {
                return scan();
            } catch (PreflightException ignored) {
                return null;
            }
        }

        /** Result of scanning the {@code params} object. */
        private record ParamsResult(
                String protocolVersion,
                String primitiveName,
                String rawArgumentsSpan,
                boolean explicitNullArguments,
                boolean hasMeta) {}

        /** Scans a JSON-RPC {@code params} object capturing {@code arguments} byte span verbatim. */
        private ParamsResult scanParams() {
            pos++; // '{'
            String protocolVersion = null;
            String primitiveName = null;
            String rawArgs = "{}";
            boolean explicitNull = false;
            boolean hasMeta = false;
            while (pos < bytes.length) {
                skipWs();
                if (pos < bytes.length && bytes[pos] == '}') {
                    pos++;
                    break;
                }
                String key = readString();
                skipWs();
                if (pos >= bytes.length || bytes[pos] != ':') {
                    break;
                }
                pos++;
                skipWs();
                if ("_meta".equals(key) && pos < bytes.length && bytes[pos] == '{') {
                    hasMeta = true;
                    String metaVer = scanMetaProtocolVersion();
                    if (metaVer != null) {
                        protocolVersion = metaVer;
                    }
                } else if ("protocolVersion".equals(key) && pos < bytes.length && bytes[pos] == '"') {
                    protocolVersion = readString();
                } else if (("name".equals(key) || "uri".equals(key)) && pos < bytes.length && bytes[pos] == '"') {
                    primitiveName = readString();
                } else if ("arguments".equals(key)) {
                    if (pos < bytes.length && bytes[pos] == '{') {
                        int start = pos;
                        skipObject();
                        rawArgs = new String(bytes, start, pos - start, StandardCharsets.UTF_8);
                    } else if (matchesLiteral("null")) {
                        skipValue();
                        explicitNull = true;
                    } else {
                        skipValue();
                    }
                } else {
                    skipValue();
                }
                skipWs();
                if (pos < bytes.length && bytes[pos] == ',') {
                    pos++;
                }
            }
            return new ParamsResult(protocolVersion, primitiveName, rawArgs, explicitNull, hasMeta);
        }

        /** Scans {@code params._meta} for {@code io.modelcontextprotocol/protocolVersion}. */
        private String scanMetaProtocolVersion() {
            pos++; // '{'
            String ver = null;
            while (pos < bytes.length) {
                skipWs();
                if (pos < bytes.length && bytes[pos] == '}') {
                    pos++;
                    break;
                }
                String key = readString();
                skipWs();
                if (pos >= bytes.length || bytes[pos] != ':') {
                    break;
                }
                pos++;
                skipWs();
                if ("io.modelcontextprotocol/protocolVersion".equals(key) && pos < bytes.length && bytes[pos] == '"') {
                    ver = readString();
                } else {
                    skipValue();
                }
                skipWs();
                if (pos < bytes.length && bytes[pos] == ',') {
                    pos++;
                }
            }
            return ver;
        }

        /** Checks whether {@code literal} starts at {@code pos}. */
        private boolean matchesLiteral(String literal) {
            if (pos + literal.length() > bytes.length) {
                return false;
            }
            for (int i = 0; i < literal.length(); i++) {
                if (bytes[pos + i] != (byte) literal.charAt(i)) {
                    return false;
                }
            }
            return true;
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

        /** Skips a JSON string literal. */
        private void skipString() {
            pos++;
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

        /** Reads and unescapes a JSON string literal. */
        private String readString() {
            int start = pos;
            skipString();
            try (JsonParser p = STRICT_FACTORY.createParser(ObjectReadContext.empty(), bytes, start, pos - start)) {
                if (p.nextToken() == JsonToken.VALUE_STRING) {
                    return p.getString();
                }
            } catch (Exception ignored) {
                // Fall back to raw slice.
            }
            return new String(bytes, start + 1, Math.max(0, pos - start - 2), StandardCharsets.UTF_8);
        }

        /** Advances past JSON whitespace. */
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
