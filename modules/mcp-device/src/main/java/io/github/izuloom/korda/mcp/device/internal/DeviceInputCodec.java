package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.device.Codec;
import io.github.izuloom.korda.mcp.device.DeviceInput;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

/**
 * Deterministic canonical UTF-8 JSON codec for {@link DeviceInput} using locked Jackson Core 3.2.1.
 *
 * <p>Enforces exact property order ({@code route}, {@code version}, {@code argumentsJson}), zero
 * unknown or duplicate keys, zero nulls, zero unpaired UTF-16 surrogates, zero trailing tokens,
 * valid inner JSON object structure, and the strict 32,768-byte decoded payload ceiling.
 */
public final class DeviceInputCodec implements Codec<DeviceInput> {

    /** Fixed DEV-C01 input schema identifier for {@code mcp.invoke} v1. */
    public static final String SCHEMA_ID = "mcp.invoke.input.v1";

    /** Strict decoded payload ceiling in UTF-8 bytes (32 KiB). */
    public static final int MAX_PAYLOAD_BYTES = 32_768;

    /** Maximum permitted JSON nesting depth across outer and inner documents. */
    public static final int MAX_DEPTH = 16;

    /** Maximum permitted JSON token count across outer and inner documents. */
    public static final int MAX_TOKENS = 4_096;

    /** Maximum permitted JSON property name length. */
    public static final int MAX_NAME_CHARS = 128;

    /** Maximum permitted JSON string length. */
    public static final int MAX_STRING_CHARS = 49_152;

    /** Shared strict Jackson Core 3.2.1 streaming factory. */
    static final JsonFactory JSON_FACTORY = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_DEPTH)
                    .maxStringLength(MAX_STRING_CHARS)
                    .maxNameLength(MAX_NAME_CHARS)
                    .maxNumberLength(256)
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    /** Creates the {@code mcp.invoke.input.v1} codec. */
    public DeviceInputCodec() {}

    /**
     * Returns {@code "mcp.invoke.input.v1"}.
     *
     * @return opaque input schema ID
     */
    @Override
    public String schemaId() {
        return SCHEMA_ID;
    }

    /**
     * Encodes {@code value} into canonical compact UTF-8 JSON bytes in exact declaration order
     * while validating inner JSON object structure and the 32,768-byte ceiling.
     *
     * @param value device input to encode
     * @return canonical UTF-8 JSON bytes of length {@code <= 32768}
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if inner JSON is invalid or encoded bytes exceed 32768
     */
    @Override
    public byte[] encode(DeviceInput value) {
        Objects.requireNonNull(value, "value");
        validateStrictJsonObject(value.argumentsJson(), "argumentsJson");
        ByteArrayOutputStream out = new ByteArrayOutputStream(128 + value.argumentsJson().length());
        out.write('{');
        writeJsonString(out, "route");
        out.write(':');
        writeJsonString(out, value.route());
        out.write(',');
        writeJsonString(out, "version");
        out.write(':');
        writeJsonString(out, value.version());
        out.write(',');
        writeJsonString(out, "argumentsJson");
        out.write(':');
        writeJsonString(out, value.argumentsJson());
        out.write('}');
        byte[] bytes = out.toByteArray();
        if (bytes.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Encoded DeviceInput exceeds 32768 bytes");
        }
        return bytes;
    }

    /**
     * Strictly decodes canonical {@link DeviceInput} bytes, rejecting BOMs, malformed UTF-8,
     * oversized payloads, wrong property order, unknown/duplicate fields, nulls, unpaired
     * surrogates, trailing roots, and malformed inner {@code argumentsJson}.
     *
     * @param payload UTF-8 JSON bytes
     * @return validated {@link DeviceInput}
     * @throws NullPointerException if {@code payload} is null
     * @throws IllegalArgumentException if any structural, UTF-8 or size constraint fails
     */
    @Override
    public DeviceInput decode(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        if (payload.length == 0 || payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("DeviceInput payload byte length out of range");
        }
        rejectBomAndValidateUtf8(payload);
        String route;
        String version;
        String argumentsJson;
        try (JsonParser parser = JSON_FACTORY.createParser(ObjectReadContext.empty(), payload)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalArgumentException("DeviceInput must be a JSON object");
            }
            route = readExpectedStringField(parser, "route");
            version = readExpectedStringField(parser, "version");
            argumentsJson = readExpectedStringField(parser, "argumentsJson");
            if (parser.nextToken() != JsonToken.END_OBJECT) {
                throw new IllegalArgumentException("Unexpected extra field in DeviceInput");
            }
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("Trailing JSON token after DeviceInput");
            }
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Malformed DeviceInput JSON");
        }
        validateStrictJsonObject(argumentsJson, "argumentsJson");
        return new DeviceInput(route, version, argumentsJson);
    }

    /**
     * Checks that a decoded payload of {@code decodedBytes} fits within negotiated envelope limit
     * {@code negotiatedMaxBytes} when base64url-encoded into an envelope of empty-payload size
     * {@code emptyEnvelopeHeaderBytes} (MD13).
     *
     * @param emptyEnvelopeHeaderBytes exact UTF-8 byte length of the outer envelope with {@code ""} payload
     * @param decodedBytes decoded payload UTF-8 byte length
     * @param negotiatedMaxBytes negotiated outer envelope byte ceiling
     * @return {@code true} if both the 32768-byte cap and outer envelope budget hold
     */
    public static boolean fitsNegotiatedEnvelope(
            int emptyEnvelopeHeaderBytes, int decodedBytes, int negotiatedMaxBytes) {
        if (emptyEnvelopeHeaderBytes > negotiatedMaxBytes
                || decodedBytes < 0
                || decodedBytes > MAX_PAYLOAD_BYTES) {
            return false;
        }
        long b64Chars = (4L * decodedBytes + 2L) / 3L;
        return emptyEnvelopeHeaderBytes + b64Chars <= negotiatedMaxBytes;
    }

    /** Reads one required string property in exact expected field order. */
    static String readExpectedStringField(JsonParser parser, String expectedName) {
        JsonToken nameToken = parser.nextToken();
        if (nameToken != JsonToken.PROPERTY_NAME || !expectedName.equals(parser.currentName())) {
            throw new IllegalArgumentException("Expected property " + expectedName + " in exact order");
        }
        JsonToken valToken = parser.nextToken();
        if (valToken != JsonToken.VALUE_STRING) {
            throw new IllegalArgumentException("Property " + expectedName + " must be a JSON string");
        }
        String value = parser.getString();
        validateScalarUnicode(value, expectedName);
        return value;
    }

    /** Rejects UTF-8 BOM and verifies strict UTF-8 byte sequences. */
    static void rejectBomAndValidateUtf8(byte[] bytes) {
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            throw new IllegalArgumentException("UTF-8 BOM is forbidden");
        }
        try {
            CharBuffer decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            if (decoded.length() == 0) {
                throw new IllegalArgumentException("Empty JSON payload");
            }
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Invalid UTF-8 byte sequence");
        }
    }

    /** Validates that an inner JSON string parses as one strict UTF-8 JSON object within limits. */
    static void validateStrictJsonObject(String json, String field) {
        Objects.requireNonNull(json, field);
        validateScalarUnicode(json, field);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(field + " byte length out of range");
        }
        rejectBomAndValidateUtf8(bytes);
        int[] tokens = new int[1];
        try (JsonParser parser = JSON_FACTORY.createParser(ObjectReadContext.empty(), bytes)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalArgumentException(field + " must be a JSON object");
            }
            walkObject(parser, 1, tokens, field);
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException(field + " contains trailing JSON tokens");
            }
        } catch (JacksonException ex) {
            throw new IllegalArgumentException(field + " is malformed JSON");
        }
    }

    /** Recursively validates an inner JSON object for depth, tokens, duplicates, nulls and surrogates. */
    private static void walkObject(JsonParser parser, int depth, int[] tokens, String field) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException(field + " exceeds nesting depth 16");
        }
        bumpToken(tokens, field);
        while (true) {
            JsonToken next = parser.nextToken();
            if (next == null) {
                throw new IllegalArgumentException(field + " unterminated object");
            }
            if (next == JsonToken.END_OBJECT) {
                bumpToken(tokens, field);
                return;
            }
            if (next != JsonToken.PROPERTY_NAME) {
                throw new IllegalArgumentException(field + " expected property name");
            }
            bumpToken(tokens, field);
            String key = parser.currentName();
            validateScalarUnicode(key, field);
            JsonToken val = parser.nextToken();
            if (val == null) {
                throw new IllegalArgumentException(field + " missing property value");
            }
            walkValue(parser, val, depth, tokens, field);
        }
    }

    /** Recursively validates an inner JSON array. */
    private static void walkArray(JsonParser parser, int depth, int[] tokens, String field) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException(field + " exceeds nesting depth 16");
        }
        bumpToken(tokens, field);
        while (true) {
            JsonToken next = parser.nextToken();
            if (next == null) {
                throw new IllegalArgumentException(field + " unterminated array");
            }
            if (next == JsonToken.END_ARRAY) {
                bumpToken(tokens, field);
                return;
            }
            walkValue(parser, next, depth, tokens, field);
        }
    }

    /** Validates one inner JSON value, rejecting nulls and unpaired surrogates. */
    private static void walkValue(JsonParser parser, JsonToken token, int parentDepth, int[] tokens, String field) {
        switch (token) {
            case START_OBJECT -> walkObject(parser, parentDepth + 1, tokens, field);
            case START_ARRAY -> walkArray(parser, parentDepth + 1, tokens, field);
            case VALUE_STRING -> {
                bumpToken(tokens, field);
                validateScalarUnicode(parser.getString(), field);
            }
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT, VALUE_TRUE, VALUE_FALSE -> bumpToken(tokens, field);
            case VALUE_NULL -> throw new IllegalArgumentException(field + " forbids JSON null");
            default -> throw new IllegalArgumentException(field + " unexpected JSON token");
        }
    }

    /** Increments and bounds the JSON token counter. */
    private static void bumpToken(int[] tokens, String field) {
        if (++tokens[0] > MAX_TOKENS) {
            throw new IllegalArgumentException(field + " exceeds 4096 JSON tokens");
        }
    }

    /** Validates that every code unit forms a valid Unicode scalar value. */
    static void validateScalarUnicode(String text, String field) {
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    throw new IllegalArgumentException(field + " contains unpaired high surrogate");
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(field + " contains unpaired low surrogate");
            }
        }
    }

    /**
     * Writes a canonical MCP-02 JSON string with minimal escapes (standard short escapes for
     * {@code \b \f \n \r \t}, {@code \"}, {@code \\}, lowercase four-hex Unicode escapes for other controls,
     * literal UTF-8 for all other valid scalar Unicode).
     *
     * @param out target byte stream
     * @param text validated scalar Unicode text
     */
    static void writeJsonString(ByteArrayOutputStream out, String text) {
        validateScalarUnicode(text, "jsonString");
        out.write('"');
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> {
                    out.write('\\');
                    out.write('"');
                }
                case '\\' -> {
                    out.write('\\');
                    out.write('\\');
                }
                case '\b' -> {
                    out.write('\\');
                    out.write('b');
                }
                case '\f' -> {
                    out.write('\\');
                    out.write('f');
                }
                case '\n' -> {
                    out.write('\\');
                    out.write('n');
                }
                case '\r' -> {
                    out.write('\\');
                    out.write('r');
                }
                case '\t' -> {
                    out.write('\\');
                    out.write('t');
                }
                default -> {
                    if (c < 0x20) {
                        byte[] esc = String.format("\\u%04x", (int) c).getBytes(StandardCharsets.US_ASCII);
                        out.write(esc, 0, esc.length);
                    } else if (Character.isHighSurrogate(c)) {
                        byte[] utf8 = text.substring(i, i + 2).getBytes(StandardCharsets.UTF_8);
                        out.write(utf8, 0, utf8.length);
                        i++;
                    } else if (c < 0x80) {
                        out.write(c);
                    } else {
                        byte[] utf8 = Character.toString(c).getBytes(StandardCharsets.UTF_8);
                        out.write(utf8, 0, utf8.length);
                    }
                }
            }
        }
        out.write('"');
    }
}
