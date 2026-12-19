package io.github.izuloom.korda.signalr.internal.wire.json;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireErrorCode;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonEncoding;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonWriteFeature;

/**
 * Stateless, thread-safe SignalR JSON Hub protocol {@link BodyCodec} backed by Jackson Core 3 streaming tokens.
 */
public final class JsonBodyCodec implements BodyCodec {

    /** Maximum permitted JSON container nesting depth including the root envelope object at depth 1. */
    public static final int MAX_DEPTH = 64;

    /** Maximum permitted ASCII character length of any JSON numeric token including sign, point, and exponent. */
    public static final int MAX_NUMBER_CHARS = 1_000;

    /** Maximum permitted absolute decimal scale of any JSON floating-point number. */
    public static final int MAX_DECIMAL_SCALE = 10_000;

    /** Maximum bit length of a 1,000-decimal-digit integer ({@code ceil(1000 * log2(10)) = 3322}). */
    private static final int MAX_DECIMAL_DIGITS_BIT_LENGTH = 3_322;

    /** Maximum permitted string/property name length matching the SR-API 1 MiB inbound ceiling. */
    private static final int MAX_STRING_CHARS = 1_048_576;

    /** Shared stateless singleton instance of {@link JsonBodyCodec}. */
    public static final JsonBodyCodec INSTANCE = new JsonBodyCodec();

    private static final Set<String> KNOWN_ENVELOPE_FIELDS = Set.of(
            "type",
            "headers",
            "invocationId",
            "target",
            "arguments",
            "streamIds",
            "item",
            "result",
            "error",
            "allowReconnect",
            "sequenceId");

    private static final JsonFactory STRICT_JSON_FACTORY = JsonFactory.builder()
            .disable(TokenStreamFactory.Feature.CHARSET_DETECTION)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_DEPTH + 4)
                    .maxNumberLength(MAX_NUMBER_CHARS + 16)
                    .maxStringLength(MAX_STRING_CHARS)
                    .maxNameLength(MAX_STRING_CHARS)
                    .build())
            .build();

    /**
     * Constructs a stateless {@link JsonBodyCodec}.
     */
    public JsonBodyCodec() {}

    /**
     * Returns the shared stateless {@link JsonBodyCodec} singleton.
     *
     * @return shared JSON body codec instance
     */
    public static JsonBodyCodec instance() {
        return INSTANCE;
    }

    /**
     * Returns {@link HubProtocol#JSON}.
     *
     * @return JSON Hub protocol identifier
     */
    @Override
    public HubProtocol protocol() {
        return HubProtocol.JSON;
    }

    /**
     * Decodes a single complete, unframed UTF-8 JSON Hub message body without mutating or retaining {@code unframedBody}.
     *
     * @param unframedBody readable buffer containing exactly one unframed JSON body
     * @return decoded Hub message, skipped unknown integer message type, or typed wire failure
     * @throws NullPointerException if {@code unframedBody} is null
     */
    @Override
    public BodyReadResult read(ByteBuffer unframedBody) {
        Objects.requireNonNull(unframedBody, "unframedBody");
        int remaining = unframedBody.remaining();
        if (remaining == 0) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "JSON Hub body must not be empty");
        }
        byte[] bytes = new byte[remaining];
        unframedBody.get(unframedBody.position(), bytes, 0, remaining);

        if (!JsonTextValidator.isValidBomFreeUtf8(bytes)) {
            return failRead(WireErrorCode.INVALID_UTF8, "JSON Hub body contained invalid UTF-8 or a prohibited BOM");
        }
        if (!JsonTextValidator.hasValidTextContent(bytes)) {
            return failRead(
                    WireErrorCode.MALFORMED_FRAME,
                    "JSON Hub body is blank or contains a prohibited control byte");
        }

        try (JsonParser parser = STRICT_JSON_FACTORY.createParser(
                ObjectReadContext.empty(), bytes, 0, bytes.length)) {
            JsonToken root = parser.nextToken();
            if (root != JsonToken.START_OBJECT) {
                return failRead(WireErrorCode.MALFORMED_FRAME, "JSON Hub message root must be an object");
            }

            Set<String> seenRootKeys = new HashSet<>();
            Map<String, HubValue> knownFields = new HashMap<>();

            while (true) {
                JsonToken token = parser.nextToken();
                if (token == JsonToken.END_OBJECT) {
                    break;
                }
                if (token != JsonToken.PROPERTY_NAME) {
                    return failRead(WireErrorCode.MALFORMED_FRAME, "Expected property name in JSON Hub envelope");
                }
                String name = parser.currentName();
                if (name == null || !JsonTextValidator.hasOnlyUnicodeScalars(name)) {
                    return failRead(WireErrorCode.MALFORMED_FRAME, "JSON property name contains invalid surrogates");
                }
                if (!seenRootKeys.add(name)) {
                    return failRead(WireErrorCode.MALFORMED_FRAME, "Duplicate JSON property in Hub envelope");
                }
                JsonToken valueToken = parser.nextToken();
                if (valueToken == null) {
                    return failRead(WireErrorCode.MALFORMED_FRAME, "Truncated JSON Hub envelope property value");
                }

                if (KNOWN_ENVELOPE_FIELDS.contains(name)) {
                    ValueReadOutcome valueOutcome = readHubValue(parser, valueToken, 1);
                    if (valueOutcome.error() != null) {
                        return failRead(valueOutcome.error(), valueOutcome.detail());
                    }
                    knownFields.put(name, valueOutcome.value());
                } else {
                    WireErrorCode skipError = validateIgnoredValue(parser, valueToken, 1);
                    if (skipError != null) {
                        return failRead(skipError, safeDetailFor(skipError));
                    }
                }
            }

            if (parser.nextToken() != null) {
                return failRead(WireErrorCode.MALFORMED_FRAME, "JSON Hub body must contain only a single root object");
            }

            return buildWireMessage(knownFields);
        } catch (StreamConstraintsException e) {
            WireErrorCode code = classifyConstraintException(e);
            return failRead(code, safeDetailFor(code));
        } catch (JacksonException e) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Malformed JSON in Hub message body");
        }
    }

    /**
     * Serializes an immutable {@link WireMessage} into unframed UTF-8 JSON bytes within {@code maxBodyBytes},
     * validating depth, numeric bounds, value representability, and byte budget before publishing any bytes.
     *
     * @param message immutable Hub message to serialize
     * @param maxBodyBytes maximum allowed unframed body size in bytes
     * @return encoded unframed UTF-8 JSON bytes or a typed failure with zero bytes published
     * @throws NullPointerException if {@code message} is null
     * @throws IllegalArgumentException if {@code maxBodyBytes} is negative
     */
    @Override
    public BodyWriteResult write(WireMessage message, int maxBodyBytes) {
        Objects.requireNonNull(message, "message");
        if (maxBodyBytes < 0) {
            throw new IllegalArgumentException("maxBodyBytes must not be negative");
        }

        BodyWriteResult.Failure validationFailure = validateMessageForWrite(message);
        if (validationFailure != null) {
            return validationFailure;
        }
        if (maxBodyBytes == 0) {
            return failWrite(WireErrorCode.FRAME_TOO_LARGE, "Encoded JSON body exceeds byte budget");
        }

        BoundedBuffer out = new BoundedBuffer(maxBodyBytes);
        try (JsonGenerator gen = STRICT_JSON_FACTORY.createGenerator(
                ObjectWriteContext.empty(), out, JsonEncoding.UTF8)) {
            gen.writeStartObject();
            gen.writeNumberProperty("type", message.type());
            switch (message) {
                case WireMessage.Invocation inv -> {
                    writeHeadersIfPresent(gen, inv.headers());
                    if (inv.invocationId().isPresent()) {
                        gen.writeStringProperty("invocationId", inv.invocationId().get());
                    }
                    gen.writeStringProperty("target", inv.target());
                    writeArguments(gen, inv.arguments());
                    writeStreamIdsIfPresent(gen, inv.streamIds());
                }
                case WireMessage.StreamItem item -> {
                    writeHeadersIfPresent(gen, item.headers());
                    gen.writeStringProperty("invocationId", item.invocationId());
                    gen.writeName("item");
                    writeHubValue(gen, item.item().toHubValue());
                }
                case WireMessage.Completion comp -> {
                    writeHeadersIfPresent(gen, comp.headers());
                    gen.writeStringProperty("invocationId", comp.invocationId());
                    switch (comp.outcome()) {
                        case WireMessage.Completion.Outcome.Error err ->
                            gen.writeStringProperty("error", err.error());
                        case WireMessage.Completion.Outcome.VoidResult _ -> {
                            // Void completion omits both 'error' and 'result'.
                        }
                        case WireMessage.Completion.Outcome.Result res -> {
                            gen.writeName("result");
                            writeHubValue(gen, res.value().toHubValue());
                        }
                    }
                }
                case WireMessage.StreamInvocation sinv -> {
                    writeHeadersIfPresent(gen, sinv.headers());
                    gen.writeStringProperty("invocationId", sinv.invocationId());
                    gen.writeStringProperty("target", sinv.target());
                    writeArguments(gen, sinv.arguments());
                    writeStreamIdsIfPresent(gen, sinv.streamIds());
                }
                case WireMessage.CancelInvocation cancel -> {
                    writeHeadersIfPresent(gen, cancel.headers());
                    gen.writeStringProperty("invocationId", cancel.invocationId());
                }
                case WireMessage.Ping _ -> {
                    // Ping carries only {"type":6}.
                }
                case WireMessage.Close close -> {
                    if (close.error().isPresent()) {
                        gen.writeStringProperty("error", close.error().get());
                    }
                    if (close.allowReconnect()) {
                        gen.writeBooleanProperty("allowReconnect", true);
                    }
                }
                case WireMessage.Ack ack -> gen.writeNumberProperty("sequenceId", ack.sequenceId());
                case WireMessage.Sequence seq -> gen.writeNumberProperty("sequenceId", seq.sequenceId());
            }
            gen.writeEndObject();
            gen.flush();
        } catch (JacksonException e) {
            return failWrite(WireErrorCode.SERIALIZATION_FAILED, "Failed to serialize JSON Hub message");
        }

        if (out.isOverflowed()) {
            return failWrite(WireErrorCode.FRAME_TOO_LARGE, "Encoded JSON body exceeds byte budget");
        }
        return new BodyWriteResult.Encoded(out.toByteArray());
    }

    /**
     * Resolves a validated root JSON envelope map into a concrete {@link WireMessage} or {@link BodyReadResult.Skipped}.
     *
     * @param fields validated known fields captured from the root object
     * @return decoded message, skipped future message type, or typed failure
     */
    private static BodyReadResult buildWireMessage(Map<String, HubValue> fields) {
        HubValue typeVal = fields.get("type");
        if (!(typeVal instanceof HubValue.Int typeInt)) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing or non-integer required field 'type'");
        }
        int type;
        try {
            type = typeInt.value().intValueExact();
        } catch (ArithmeticException e) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Field 'type' overflows signed 32-bit integer");
        }

        return switch (type) {
            case 1 -> buildInvocation(fields);
            case 2 -> buildStreamItem(fields);
            case 3 -> buildCompletion(fields);
            case 4 -> buildStreamInvocation(fields);
            case 5 -> buildCancelInvocation(fields);
            case 6 -> new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE);
            case 7 -> buildClose(fields);
            case 8 -> buildSequenceControl(fields, true);
            case 9 -> buildSequenceControl(fields, false);
            default -> new BodyReadResult.Skipped(type);
        };
    }

    /**
     * Constructs and validates a type-1 {@link WireMessage.Invocation} from decoded envelope fields.
     *
     * @param fields decoded envelope fields
     * @return decoded invocation or typed failure
     */
    private static BodyReadResult buildInvocation(Map<String, HubValue> fields) {
        Map<String, String> headers = extractHeaders(fields);
        if (headers == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Invalid 'headers' field");
        }

        Optional<String> invocationId = Optional.empty();
        if (fields.containsKey("invocationId")) {
            HubValue idVal = fields.get("invocationId");
            if (!(idVal instanceof HubValue.Text idText)) {
                return failRead(WireErrorCode.MALFORMED_FRAME, "Field 'invocationId' must be a string");
            }
            if (!idText.value().isEmpty()) {
                invocationId = Optional.of(idText.value());
            }
        }

        String target = extractRequiredNonEmptyString(fields, "target");
        if (target == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing or invalid required field 'target'");
        }

        List<WireValue> arguments = extractArguments(fields);
        if (arguments == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing or invalid required field 'arguments'");
        }

        List<String> streamIds = extractStreamIds(fields);
        if (streamIds == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Invalid 'streamIds' field");
        }

        return new BodyReadResult.Decoded(
                new WireMessage.Invocation(headers, invocationId, target, arguments, streamIds));
    }

    /**
     * Constructs and validates a type-2 {@link WireMessage.StreamItem} from decoded envelope fields.
     *
     * @param fields decoded envelope fields
     * @return decoded stream item or typed failure
     */
    private static BodyReadResult buildStreamItem(Map<String, HubValue> fields) {
        Map<String, String> headers = extractHeaders(fields);
        if (headers == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Invalid 'headers' field");
        }
        String invocationId = extractRequiredNonEmptyString(fields, "invocationId");
        if (invocationId == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing or invalid required field 'invocationId'");
        }
        if (!fields.containsKey("item")) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing required field 'item'");
        }
        return new BodyReadResult.Decoded(
                new WireMessage.StreamItem(headers, invocationId, WireValue.of(fields.get("item"))));
    }

    /**
     * Constructs and validates a type-3 {@link WireMessage.Completion} distinguishing error, void, and result.
     *
     * @param fields decoded envelope fields
     * @return decoded completion or typed failure
     */
    private static BodyReadResult buildCompletion(Map<String, HubValue> fields) {
        Map<String, String> headers = extractHeaders(fields);
        if (headers == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Invalid 'headers' field");
        }
        String invocationId = extractRequiredNonEmptyString(fields, "invocationId");
        if (invocationId == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing or invalid required field 'invocationId'");
        }

        boolean hasError = fields.containsKey("error");
        boolean hasResult = fields.containsKey("result");
        if (hasError && hasResult) {
            return failRead(
                    WireErrorCode.MALFORMED_FRAME,
                    "Completion message must not specify both 'error' and 'result'");
        }

        WireMessage.Completion.Outcome outcome;
        if (hasError) {
            HubValue errVal = fields.get("error");
            if (!(errVal instanceof HubValue.Text errText)) {
                return failRead(WireErrorCode.MALFORMED_FRAME, "Completion 'error' must be a string");
            }
            outcome = new WireMessage.Completion.Outcome.Error(errText.value());
        } else if (hasResult) {
            outcome = new WireMessage.Completion.Outcome.Result(WireValue.of(fields.get("result")));
        } else {
            outcome = WireMessage.Completion.Outcome.VoidResult.INSTANCE;
        }
        return new BodyReadResult.Decoded(new WireMessage.Completion(headers, invocationId, outcome));
    }

    /**
     * Constructs and validates a type-4 {@link WireMessage.StreamInvocation} from decoded envelope fields.
     *
     * @param fields decoded envelope fields
     * @return decoded stream invocation or typed failure
     */
    private static BodyReadResult buildStreamInvocation(Map<String, HubValue> fields) {
        Map<String, String> headers = extractHeaders(fields);
        if (headers == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Invalid 'headers' field");
        }
        String invocationId = extractRequiredNonEmptyString(fields, "invocationId");
        if (invocationId == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing or invalid required field 'invocationId'");
        }
        String target = extractRequiredNonEmptyString(fields, "target");
        if (target == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing or invalid required field 'target'");
        }
        List<WireValue> arguments = extractArguments(fields);
        if (arguments == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing or invalid required field 'arguments'");
        }
        List<String> streamIds = extractStreamIds(fields);
        if (streamIds == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Invalid 'streamIds' field");
        }
        return new BodyReadResult.Decoded(
                new WireMessage.StreamInvocation(headers, invocationId, target, arguments, streamIds));
    }

    /**
     * Constructs and validates a type-5 {@link WireMessage.CancelInvocation} from decoded envelope fields.
     *
     * @param fields decoded envelope fields
     * @return decoded cancel invocation or typed failure
     */
    private static BodyReadResult buildCancelInvocation(Map<String, HubValue> fields) {
        Map<String, String> headers = extractHeaders(fields);
        if (headers == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Invalid 'headers' field");
        }
        String invocationId = extractRequiredNonEmptyString(fields, "invocationId");
        if (invocationId == null) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing or invalid required field 'invocationId'");
        }
        return new BodyReadResult.Decoded(new WireMessage.CancelInvocation(headers, invocationId));
    }

    /**
     * Constructs and validates a type-7 {@link WireMessage.Close} from decoded envelope fields.
     *
     * @param fields decoded envelope fields
     * @return decoded close message or typed failure
     */
    private static BodyReadResult buildClose(Map<String, HubValue> fields) {
        Optional<String> error = Optional.empty();
        if (fields.containsKey("error")) {
            HubValue errVal = fields.get("error");
            if (!(errVal instanceof HubValue.Text errText)) {
                return failRead(WireErrorCode.MALFORMED_FRAME, "Close 'error' must be a string");
            }
            error = Optional.of(errText.value());
        }

        boolean allowReconnect = false;
        if (fields.containsKey("allowReconnect")) {
            HubValue arVal = fields.get("allowReconnect");
            if (!(arVal instanceof HubValue.Bool arBool)) {
                return failRead(WireErrorCode.MALFORMED_FRAME, "Close 'allowReconnect' must be a boolean");
            }
            allowReconnect = arBool.value();
        }
        return new BodyReadResult.Decoded(new WireMessage.Close(error, allowReconnect));
    }

    /**
     * Constructs and validates a type-8 {@link WireMessage.Ack} or type-9 {@link WireMessage.Sequence} message.
     *
     * @param fields decoded envelope fields
     * @param isAck {@code true} for Ack (type 8), {@code false} for Sequence (type 9)
     * @return decoded control message or typed failure
     */
    private static BodyReadResult buildSequenceControl(Map<String, HubValue> fields, boolean isAck) {
        HubValue seqVal = fields.get("sequenceId");
        if (!(seqVal instanceof HubValue.Int seqInt)) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Missing or non-integer required field 'sequenceId'");
        }
        long sequenceId;
        try {
            sequenceId = seqInt.value().longValueExact();
        } catch (ArithmeticException e) {
            return failRead(WireErrorCode.MALFORMED_FRAME, "Field 'sequenceId' overflows signed 64-bit integer");
        }
        return new BodyReadResult.Decoded(isAck ? new WireMessage.Ack(sequenceId) : new WireMessage.Sequence(sequenceId));
    }

    /**
     * Extracts and validates the optional {@code headers} map (string keys to string values).
     *
     * @param fields decoded envelope fields
     * @return immutable ordered header map (possibly empty), or {@code null} if invalid
     */
    private static Map<String, String> extractHeaders(Map<String, HubValue> fields) {
        if (!fields.containsKey("headers")) {
            return Map.of();
        }
        HubValue raw = fields.get("headers");
        if (!(raw instanceof HubValue.ObjectValue obj)) {
            return null;
        }
        if (obj.fields().isEmpty()) {
            return Map.of();
        }
        LinkedHashMap<String, String> headers = new LinkedHashMap<>(obj.fields().size());
        for (Map.Entry<String, HubValue> entry : obj.fields().entrySet()) {
            if (!(entry.getValue() instanceof HubValue.Text text)) {
                return null;
            }
            headers.put(entry.getKey(), text.value());
        }
        return Collections.unmodifiableMap(headers);
    }

    /**
     * Extracts a mandatory non-empty string field from {@code fields}.
     *
     * @param fields decoded envelope fields
     * @param key property name
     * @return non-empty string value, or {@code null} if absent, wrong kind, or empty
     */
    private static String extractRequiredNonEmptyString(Map<String, HubValue> fields, String key) {
        HubValue raw = fields.get(key);
        if (!(raw instanceof HubValue.Text text) || text.value().isEmpty()) {
            return null;
        }
        return text.value();
    }

    /**
     * Extracts the mandatory {@code arguments} JSON array into a list of bindable {@link WireValue}s.
     *
     * @param fields decoded envelope fields
     * @return immutable list of wire values, or {@code null} if absent or not a JSON array
     */
    private static List<WireValue> extractArguments(Map<String, HubValue> fields) {
        HubValue raw = fields.get("arguments");
        if (!(raw instanceof HubValue.Sequence seq)) {
            return null;
        }
        List<HubValue> values = seq.values();
        if (values.isEmpty()) {
            return List.of();
        }
        List<WireValue> out = new ArrayList<>(values.size());
        for (HubValue v : values) {
            out.add(WireValue.of(v));
        }
        return List.copyOf(out);
    }

    /**
     * Extracts the optional {@code streamIds} JSON array of non-empty strings.
     *
     * @param fields decoded envelope fields
     * @return immutable list of non-empty stream IDs (possibly empty), or {@code null} if invalid
     */
    private static List<String> extractStreamIds(Map<String, HubValue> fields) {
        if (!fields.containsKey("streamIds")) {
            return List.of();
        }
        HubValue raw = fields.get("streamIds");
        if (!(raw instanceof HubValue.Sequence seq)) {
            return null;
        }
        List<HubValue> values = seq.values();
        if (values.isEmpty()) {
            return List.of();
        }
        List<String> ids = new ArrayList<>(values.size());
        for (HubValue v : values) {
            if (!(v instanceof HubValue.Text text) || text.value().isEmpty()) {
                return null;
            }
            ids.add(text.value());
        }
        return List.copyOf(ids);
    }

    /**
     * Reads a bounded {@link HubValue} tree starting at {@code token} while enforcing container depth, duplicate
     * unescaped object keys, Unicode scalar strings, numeric token length, and decimal scale limits.
     *
     * @param parser active Jackson parser positioned at {@code token}
     * @param token current JSON token
     * @param enclosingDepth nesting depth of the enclosing container (root envelope = 1)
     * @return parsed value or typed wire failure
     */
    private static ValueReadOutcome readHubValue(JsonParser parser, JsonToken token, int enclosingDepth) {
        return switch (token) {
            case START_OBJECT -> {
                int nextDepth = enclosingDepth + 1;
                if (nextDepth > MAX_DEPTH) {
                    yield ValueReadOutcome.error(WireErrorCode.DEPTH_EXCEEDED, safeDetailFor(WireErrorCode.DEPTH_EXCEEDED));
                }
                LinkedHashMap<String, HubValue> map = new LinkedHashMap<>();
                while (true) {
                    JsonToken fieldToken = parser.nextToken();
                    if (fieldToken == JsonToken.END_OBJECT) {
                        yield ValueReadOutcome.ok(new HubValue.ObjectValue(map));
                    }
                    if (fieldToken != JsonToken.PROPERTY_NAME) {
                        yield ValueReadOutcome.error(WireErrorCode.MALFORMED_FRAME, "Expected object property name");
                    }
                    String key = parser.currentName();
                    if (key == null || !JsonTextValidator.hasOnlyUnicodeScalars(key)) {
                        yield ValueReadOutcome.error(
                                WireErrorCode.MALFORMED_FRAME, "JSON object key contains invalid surrogates");
                    }
                    if (map.containsKey(key)) {
                        yield ValueReadOutcome.error(
                                WireErrorCode.MALFORMED_FRAME, "Duplicate JSON object key");
                    }
                    JsonToken valToken = parser.nextToken();
                    if (valToken == null) {
                        yield ValueReadOutcome.error(WireErrorCode.MALFORMED_FRAME, "Truncated JSON object value");
                    }
                    ValueReadOutcome child = readHubValue(parser, valToken, nextDepth);
                    if (child.error() != null) {
                        yield child;
                    }
                    map.put(key, child.value());
                }
            }
            case START_ARRAY -> {
                int nextDepth = enclosingDepth + 1;
                if (nextDepth > MAX_DEPTH) {
                    yield ValueReadOutcome.error(WireErrorCode.DEPTH_EXCEEDED, safeDetailFor(WireErrorCode.DEPTH_EXCEEDED));
                }
                List<HubValue> list = new ArrayList<>();
                while (true) {
                    JsonToken elemToken = parser.nextToken();
                    if (elemToken == JsonToken.END_ARRAY) {
                        yield ValueReadOutcome.ok(new HubValue.Sequence(list));
                    }
                    if (elemToken == null) {
                        yield ValueReadOutcome.error(WireErrorCode.MALFORMED_FRAME, "Truncated JSON array");
                    }
                    ValueReadOutcome child = readHubValue(parser, elemToken, nextDepth);
                    if (child.error() != null) {
                        yield child;
                    }
                    list.add(child.value());
                }
            }
            case VALUE_STRING -> {
                String text = parser.getString();
                if (!JsonTextValidator.hasOnlyUnicodeScalars(text)) {
                    yield ValueReadOutcome.error(
                            WireErrorCode.MALFORMED_FRAME, "JSON string value contains invalid surrogates");
                }
                yield ValueReadOutcome.ok(new HubValue.Text(text));
            }
            case VALUE_NUMBER_INT -> {
                String numText = parser.getString();
                if (numText.length() > MAX_NUMBER_CHARS) {
                    yield ValueReadOutcome.error(
                            WireErrorCode.VALUE_LIMIT_EXCEEDED, safeDetailFor(WireErrorCode.VALUE_LIMIT_EXCEEDED));
                }
                yield ValueReadOutcome.ok(new HubValue.Int(new BigInteger(numText)));
            }
            case VALUE_NUMBER_FLOAT -> {
                String numText = parser.getString();
                WireErrorCode decErr = validateDecimalToken(numText);
                if (decErr != null) {
                    yield ValueReadOutcome.error(decErr, safeDetailFor(decErr));
                }
                BigDecimal bd = new BigDecimal(numText);
                if (Math.abs((long) bd.scale()) > MAX_DECIMAL_SCALE) {
                    yield ValueReadOutcome.error(
                            WireErrorCode.VALUE_LIMIT_EXCEEDED, safeDetailFor(WireErrorCode.VALUE_LIMIT_EXCEEDED));
                }
                yield ValueReadOutcome.ok(new HubValue.Decimal(bd));
            }
            case VALUE_TRUE -> ValueReadOutcome.ok(new HubValue.Bool(true));
            case VALUE_FALSE -> ValueReadOutcome.ok(new HubValue.Bool(false));
            case VALUE_NULL -> ValueReadOutcome.ok(HubValue.Null.INSTANCE);
            default -> ValueReadOutcome.error(WireErrorCode.MALFORMED_FRAME, "Unexpected JSON token");
        };
    }

    /**
     * Traverses and validates an ignored JSON value without materializing a {@link HubValue} tree, enforcing the
     * exact same depth, duplicate key, Unicode scalar, numeric token length, and decimal scale budgets.
     *
     * @param parser active Jackson parser positioned at {@code token}
     * @param token current JSON token
     * @param enclosingDepth nesting depth of the enclosing container (root envelope = 1)
     * @return {@code null} when valid, or the first violated {@link WireErrorCode}
     */
    private static WireErrorCode validateIgnoredValue(JsonParser parser, JsonToken token, int enclosingDepth) {
        return switch (token) {
            case START_OBJECT -> {
                int nextDepth = enclosingDepth + 1;
                if (nextDepth > MAX_DEPTH) {
                    yield WireErrorCode.DEPTH_EXCEEDED;
                }
                Set<String> seenKeys = new HashSet<>();
                while (true) {
                    JsonToken fieldToken = parser.nextToken();
                    if (fieldToken == JsonToken.END_OBJECT) {
                        yield null;
                    }
                    if (fieldToken != JsonToken.PROPERTY_NAME) {
                        yield WireErrorCode.MALFORMED_FRAME;
                    }
                    String fieldName = parser.currentName();
                    if (fieldName == null || !JsonTextValidator.hasOnlyUnicodeScalars(fieldName)) {
                        yield WireErrorCode.MALFORMED_FRAME;
                    }
                    if (!seenKeys.add(fieldName)) {
                        yield WireErrorCode.MALFORMED_FRAME;
                    }
                    JsonToken valToken = parser.nextToken();
                    if (valToken == null) {
                        yield WireErrorCode.MALFORMED_FRAME;
                    }
                    WireErrorCode err = validateIgnoredValue(parser, valToken, nextDepth);
                    if (err != null) {
                        yield err;
                    }
                }
            }
            case START_ARRAY -> {
                int nextDepth = enclosingDepth + 1;
                if (nextDepth > MAX_DEPTH) {
                    yield WireErrorCode.DEPTH_EXCEEDED;
                }
                while (true) {
                    JsonToken elemToken = parser.nextToken();
                    if (elemToken == JsonToken.END_ARRAY) {
                        yield null;
                    }
                    if (elemToken == null) {
                        yield WireErrorCode.MALFORMED_FRAME;
                    }
                    WireErrorCode err = validateIgnoredValue(parser, elemToken, nextDepth);
                    if (err != null) {
                        yield err;
                    }
                }
            }
            case VALUE_STRING -> JsonTextValidator.hasOnlyUnicodeScalars(parser.getString())
                    ? null
                    : WireErrorCode.MALFORMED_FRAME;
            case VALUE_NUMBER_INT -> parser.getString().length() <= MAX_NUMBER_CHARS
                    ? null
                    : WireErrorCode.VALUE_LIMIT_EXCEEDED;
            case VALUE_NUMBER_FLOAT -> validateDecimalToken(parser.getString());
            case VALUE_TRUE, VALUE_FALSE, VALUE_NULL -> null;
            default -> WireErrorCode.MALFORMED_FRAME;
        };
    }

    /**
     * Validates a JSON floating-point token against the 1,000-character token ceiling and 10,000 absolute decimal
     * scale ceiling before any {@link BigDecimal} allocation or exponent expansion.
     *
     * @param numText raw JSON numeric token text
     * @return {@code null} when valid, or the violated {@link WireErrorCode}
     */
    private static WireErrorCode validateDecimalToken(String numText) {
        int len = numText.length();
        if (len > MAX_NUMBER_CHARS) {
            return WireErrorCode.VALUE_LIMIT_EXCEEDED;
        }
        int dotIdx = -1;
        int expIdx = -1;
        for (int i = 0; i < len; i++) {
            char c = numText.charAt(i);
            if (c == '.') {
                dotIdx = i;
            } else if (c == 'e' || c == 'E') {
                expIdx = i;
                break;
            }
        }
        int fracEnd = (expIdx >= 0) ? expIdx : len;
        int fracLen = (dotIdx >= 0) ? (fracEnd - dotIdx - 1) : 0;

        long exp = 0L;
        if (expIdx >= 0) {
            int pos = expIdx + 1;
            boolean negative = false;
            if (pos < len && (numText.charAt(pos) == '+' || numText.charAt(pos) == '-')) {
                negative = numText.charAt(pos) == '-';
                pos++;
            }
            if (pos >= len) {
                return WireErrorCode.MALFORMED_FRAME;
            }
            long mag = 0L;
            long cap = MAX_DECIMAL_SCALE + MAX_NUMBER_CHARS + 1L;
            for (int i = pos; i < len; i++) {
                int digit = numText.charAt(i) - '0';
                if (digit < 0 || digit > 9) {
                    return WireErrorCode.MALFORMED_FRAME;
                }
                mag = mag * 10L + digit;
                if (mag > cap) {
                    return WireErrorCode.VALUE_LIMIT_EXCEEDED;
                }
            }
            exp = negative ? -mag : mag;
        }

        long scale = (long) fracLen - exp;
        if (Math.abs(scale) > MAX_DECIMAL_SCALE) {
            return WireErrorCode.VALUE_LIMIT_EXCEEDED;
        }
        return null;
    }

    /**
     * Validates every payload value in {@code message} against unbindability, depth, numeric length/scale, and
     * Unicode scalar rules before emitting any JSON bytes.
     *
     * @param message immutable Hub message to validate
     * @return {@code null} when valid, or the first {@link BodyWriteResult.Failure}
     */
    private static BodyWriteResult.Failure validateMessageForWrite(WireMessage message) {
        return switch (message) {
            case WireMessage.Invocation inv -> validateWireValueListForWrite(inv.arguments(), 2);
            case WireMessage.StreamInvocation sinv -> validateWireValueListForWrite(sinv.arguments(), 2);
            case WireMessage.StreamItem item -> validateWireValueForWrite(item.item(), 1);
            case WireMessage.Completion comp -> {
                if (comp.outcome() instanceof WireMessage.Completion.Outcome.Result res) {
                    yield validateWireValueForWrite(res.value(), 1);
                }
                yield null;
            }
            case WireMessage.CancelInvocation _,
                    WireMessage.Ping _,
                    WireMessage.Close _,
                    WireMessage.Ack _,
                    WireMessage.Sequence _ -> null;
        };
    }

    /**
     * Validates a list of positional {@link WireValue} arguments at the supplied enclosing container depth.
     *
     * @param values list of wire values
     * @param enclosingDepth depth of the enclosing {@code arguments} array (depth 2)
     * @return {@code null} when valid, or the first write failure
     */
    private static BodyWriteResult.Failure validateWireValueListForWrite(List<WireValue> values, int enclosingDepth) {
        for (WireValue value : values) {
            BodyWriteResult.Failure failure = validateWireValueForWrite(value, enclosingDepth);
            if (failure != null) {
                return failure;
            }
        }
        return null;
    }

    /**
     * Validates a single {@link WireValue} prior to JSON serialization.
     *
     * @param value wire value to validate
     * @param enclosingDepth depth of the enclosing container
     * @return {@code null} when valid, or the first write failure
     */
    private static BodyWriteResult.Failure validateWireValueForWrite(WireValue value, int enclosingDepth) {
        if (value instanceof WireValue.Unbindable) {
            return failWrite(WireErrorCode.SERIALIZATION_FAILED, "Cannot serialize unbindable wire value");
        }
        return validateHubValueForWrite(value.toHubValue(), enclosingDepth);
    }

    /**
     * Recursively validates a {@link HubValue} against the depth ceiling, numeric length/scale bounds, and scalar rules.
     *
     * @param value Hub value to validate
     * @param enclosingDepth nesting depth of the enclosing container
     * @return {@code null} when valid, or the first write failure
     */
    private static BodyWriteResult.Failure validateHubValueForWrite(HubValue value, int enclosingDepth) {
        return switch (value) {
            case HubValue.Null _, HubValue.Bool _, HubValue.Binary _ -> null;
            case HubValue.Text text -> JsonTextValidator.hasOnlyUnicodeScalars(text.value())
                    ? null
                    : failWrite(WireErrorCode.SERIALIZATION_FAILED, "Text value contains invalid surrogates");
            case HubValue.Int intVal -> {
                BigInteger bi = intVal.value();
                if (bi.bitLength() > MAX_DECIMAL_DIGITS_BIT_LENGTH || bi.toString().length() > MAX_NUMBER_CHARS) {
                    yield failWrite(WireErrorCode.VALUE_LIMIT_EXCEEDED, safeDetailFor(WireErrorCode.VALUE_LIMIT_EXCEEDED));
                }
                yield null;
            }
            case HubValue.Decimal decVal -> {
                String formatted = formatDecimalOrNull(decVal.value());
                if (formatted == null) {
                    yield failWrite(WireErrorCode.VALUE_LIMIT_EXCEEDED, safeDetailFor(WireErrorCode.VALUE_LIMIT_EXCEEDED));
                }
                yield null;
            }
            case HubValue.Sequence seq -> {
                int nextDepth = enclosingDepth + 1;
                if (nextDepth > MAX_DEPTH) {
                    yield failWrite(WireErrorCode.DEPTH_EXCEEDED, safeDetailFor(WireErrorCode.DEPTH_EXCEEDED));
                }
                for (HubValue elem : seq.values()) {
                    BodyWriteResult.Failure failure = validateHubValueForWrite(elem, nextDepth);
                    if (failure != null) {
                        yield failure;
                    }
                }
                yield null;
            }
            case HubValue.ObjectValue obj -> {
                int nextDepth = enclosingDepth + 1;
                if (nextDepth > MAX_DEPTH) {
                    yield failWrite(WireErrorCode.DEPTH_EXCEEDED, safeDetailFor(WireErrorCode.DEPTH_EXCEEDED));
                }
                for (Map.Entry<String, HubValue> entry : obj.fields().entrySet()) {
                    if (!JsonTextValidator.hasOnlyUnicodeScalars(entry.getKey())) {
                        yield failWrite(WireErrorCode.SERIALIZATION_FAILED, "Object key contains invalid surrogates");
                    }
                    BodyWriteResult.Failure failure = validateHubValueForWrite(entry.getValue(), nextDepth);
                    if (failure != null) {
                        yield failure;
                    }
                }
                yield null;
            }
        };
    }

    /**
     * Formats a {@link BigDecimal} in compact JSON numeric notation ensuring a decimal point or exponent is always
     * present so numerically integral decimals preserve their {@link HubValue.Decimal} kind across JSON round-trips.
     *
     * @param bd decimal value to format
     * @return valid JSON numeric string of at most {@value #MAX_NUMBER_CHARS} characters, or {@code null} if out of bounds
     */
    private static String formatDecimalOrNull(BigDecimal bd) {
        if (Math.abs((long) bd.scale()) > MAX_DECIMAL_SCALE) {
            return null;
        }
        if (bd.signum() != 0 && bd.unscaledValue().bitLength() > MAX_DECIMAL_DIGITS_BIT_LENGTH) {
            return null;
        }
        String text = bd.toString();
        if (!hasDotOrExponent(text)) {
            text = text + ".0";
        }
        if (text.length() > MAX_NUMBER_CHARS) {
            return null;
        }
        return text;
    }

    /**
     * Returns whether a formatted numeric string already contains a decimal point or exponent marker.
     *
     * @param text formatted numeric string
     * @return {@code true} if {@code '.'}, {@code 'e'}, or {@code 'E'} is present
     */
    private static boolean hasDotOrExponent(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '.' || c == 'e' || c == 'E') {
                return true;
            }
        }
        return false;
    }

    /**
     * Writes the {@code headers} object property when {@code headers} is non-empty, preserving iteration order.
     *
     * @param gen active Jackson generator
     * @param headers immutable ordered headers map
     */
    private static void writeHeadersIfPresent(JsonGenerator gen, Map<String, String> headers) {
        if (headers.isEmpty()) {
            return;
        }
        gen.writeObjectPropertyStart("headers");
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            gen.writeStringProperty(entry.getKey(), entry.getValue());
        }
        gen.writeEndObject();
    }

    /**
     * Writes the mandatory {@code arguments} array property in positional order.
     *
     * @param gen active Jackson generator
     * @param arguments validated positional wire values
     */
    private static void writeArguments(JsonGenerator gen, List<WireValue> arguments) {
        gen.writeArrayPropertyStart("arguments");
        for (WireValue arg : arguments) {
            writeHubValue(gen, arg.toHubValue());
        }
        gen.writeEndArray();
    }

    /**
     * Writes the optional {@code streamIds} array property only when non-empty.
     *
     * @param gen active Jackson generator
     * @param streamIds upload stream identifiers
     */
    private static void writeStreamIdsIfPresent(JsonGenerator gen, List<String> streamIds) {
        if (streamIds.isEmpty()) {
            return;
        }
        gen.writeArrayPropertyStart("streamIds");
        for (String streamId : streamIds) {
            gen.writeString(streamId);
        }
        gen.writeEndArray();
    }

    /**
     * Writes a validated {@link HubValue} tree to {@code gen}.
     *
     * @param gen active Jackson generator
     * @param value pre-validated Hub value
     */
    private static void writeHubValue(JsonGenerator gen, HubValue value) {
        switch (value) {
            case HubValue.Null _ -> gen.writeNull();
            case HubValue.Bool b -> gen.writeBoolean(b.value());
            case HubValue.Text t -> gen.writeString(t.value());
            case HubValue.Int i -> gen.writeNumber(i.value().toString());
            case HubValue.Decimal d -> gen.writeNumber(Objects.requireNonNull(formatDecimalOrNull(d.value())));
            case HubValue.Binary bin -> gen.writeString(Base64.getEncoder().encodeToString(bin.value()));
            case HubValue.Sequence seq -> {
                gen.writeStartArray();
                for (HubValue elem : seq.values()) {
                    writeHubValue(gen, elem);
                }
                gen.writeEndArray();
            }
            case HubValue.ObjectValue obj -> {
                gen.writeStartObject();
                for (Map.Entry<String, HubValue> entry : obj.fields().entrySet()) {
                    gen.writeName(entry.getKey());
                    writeHubValue(gen, entry.getValue());
                }
                gen.writeEndObject();
            }
        }
    }

    /**
     * Maps a Jackson {@link StreamConstraintsException} to {@link WireErrorCode#DEPTH_EXCEEDED} or
     * {@link WireErrorCode#VALUE_LIMIT_EXCEEDED}.
     *
     * @param exception Jackson stream constraints exception
     * @return matching wire error code
     */
    private static WireErrorCode classifyConstraintException(StreamConstraintsException exception) {
        String msg = exception.getMessage();
        if (msg != null && msg.toLowerCase(Locale.ROOT).contains("depth")) {
            return WireErrorCode.DEPTH_EXCEEDED;
        }
        return WireErrorCode.VALUE_LIMIT_EXCEEDED;
    }

    /**
     * Returns a constant, non-leaking diagnostic detail string for the given {@link WireErrorCode}.
     *
     * @param code wire error classification
     * @return safe static diagnostic description
     */
    private static String safeDetailFor(WireErrorCode code) {
        return switch (code) {
            case DEPTH_EXCEEDED -> "JSON container nesting depth exceeds limit of " + MAX_DEPTH;
            case VALUE_LIMIT_EXCEEDED -> "JSON numeric token length or decimal scale exceeds configured limit";
            case INVALID_UTF8 -> "JSON body contained invalid UTF-8 or a prohibited BOM";
            default -> "Malformed JSON Hub message body";
        };
    }

    /**
     * Creates a {@link BodyReadResult.Failure} with a safe static diagnostic message.
     *
     * @param code typed wire error code
     * @param detail safe diagnostic message
     * @return body read failure result
     */
    private static BodyReadResult.Failure failRead(WireErrorCode code, String detail) {
        return new BodyReadResult.Failure(code, detail);
    }

    /**
     * Creates a {@link BodyWriteResult.Failure} with a safe static diagnostic message.
     *
     * @param code typed wire error code
     * @param detail safe diagnostic message
     * @return body write failure result
     */
    private static BodyWriteResult.Failure failWrite(WireErrorCode code, String detail) {
        return new BodyWriteResult.Failure(code, detail);
    }

    /**
     * Internal outcome of reading a single bounded {@link HubValue} from Jackson streaming tokens.
     *
     * @param value decoded Hub value when {@code error} is null
     * @param error wire error code when parsing failed, or null on success
     * @param detail safe diagnostic message when {@code error} is non-null
     */
    private record ValueReadOutcome(HubValue value, WireErrorCode error, String detail) {

        /**
         * Creates a successful value read outcome.
         *
         * @param value decoded Hub value
         * @return successful outcome
         */
        private static ValueReadOutcome ok(HubValue value) {
            return new ValueReadOutcome(value, null, null);
        }

        /**
         * Creates a failed value read outcome.
         *
         * @param code wire error classification
         * @param detail safe diagnostic message
         * @return failed outcome
         */
        private static ValueReadOutcome error(WireErrorCode code, String detail) {
            return new ValueReadOutcome(null, code, detail);
        }
    }

    /**
     * Private single-use output buffer enforcing a strict maximum byte ceiling without ever allocating past it.
     */
    private static final class BoundedBuffer extends ByteArrayOutputStream {
        private final int maxBytes;
        private boolean overflow;

        /**
         * Creates a bounded buffer capped at {@code maxBytes}.
         *
         * @param maxBytes maximum permitted output length in bytes
         */
        private BoundedBuffer(int maxBytes) {
            super(Math.min(maxBytes, 256));
            this.maxBytes = maxBytes;
        }

        /**
         * Returns whether any write attempt exceeded {@code maxBytes}.
         *
         * @return {@code true} if the output byte budget was exceeded
         */
        private boolean isOverflowed() {
            return overflow;
        }

        /**
         * Appends one byte if within budget, otherwise marks overflow without growing the backing array.
         *
         * @param b byte to append
         */
        @Override
        public void write(int b) {
            if (overflow || count >= maxBytes) {
                overflow = true;
                return;
            }
            super.write(b);
        }

        /**
         * Appends a byte range if it fits completely within budget, otherwise marks overflow.
         *
         * @param b source array
         * @param off start offset
         * @param len number of bytes to write
         */
        @Override
        public void write(byte[] b, int off, int len) {
            if (overflow || len > maxBytes - count) {
                overflow = true;
                return;
            }
            super.write(b, off, len);
        }
    }
}
