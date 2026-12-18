package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.device.Codec;
import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.device.DeviceOutput;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;

/**
 * Deterministic canonical UTF-8 JSON codec for {@link DeviceOutput} using locked Jackson Core 3.2.1.
 *
 * <p>Enforces exact property order ({@code outcome}, {@code content}, optional
 * {@code structuredJson}, optional {@code receiptId}), omitting absent optionals, validating
 * every block object and inner JSON payload, and enforcing the 32,768-byte ceiling without
 * truncation.
 */
public final class DeviceOutputCodec implements Codec<DeviceOutput> {

    /** Fixed DEV-C01 output schema identifier for {@code mcp.invoke} v1. */
    public static final String SCHEMA_ID = "mcp.invoke.output.v1";

    /** Minimal 34-byte canonical {@code UNKNOWN} output emitted when an executed result cannot fit. */
    public static final DeviceOutput MINIMAL_UNKNOWN =
            new DeviceOutput(Outcome.UNKNOWN, List.of(), Optional.empty(), Optional.empty());

    /** Creates the {@code mcp.invoke.output.v1} codec. */
    public DeviceOutputCodec() {}

    /**
     * Returns {@code "mcp.invoke.output.v1"}.
     *
     * @return opaque output schema ID
     */
    @Override
    public String schemaId() {
        return SCHEMA_ID;
    }

    /**
     * Encodes {@code value} into canonical compact UTF-8 JSON bytes in exact declaration order
     * omitting absent optionals and enforcing the 32,768-byte cap.
     *
     * @param value device output to encode
     * @return canonical UTF-8 JSON bytes of length {@code <= 32768}
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if any inner JSON is malformed or encoded bytes exceed 32768
     */
    @Override
    public byte[] encode(DeviceOutput value) {
        Objects.requireNonNull(value, "value");
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        out.write('{');
        DeviceInputCodec.writeJsonString(out, "outcome");
        out.write(':');
        DeviceInputCodec.writeJsonString(out, value.outcome().name());
        out.write(',');
        DeviceInputCodec.writeJsonString(out, "content");
        out.write(':');
        out.write('[');
        List<Block> blocks = value.content();
        for (int i = 0; i < blocks.size(); i++) {
            if (i > 0) {
                out.write(',');
            }
            Block b = blocks.get(i);
            DeviceInputCodec.validateStrictJsonObject(b.json(), "block.json");
            out.write('{');
            DeviceInputCodec.writeJsonString(out, "type");
            out.write(':');
            DeviceInputCodec.writeJsonString(out, b.type());
            out.write(',');
            DeviceInputCodec.writeJsonString(out, "json");
            out.write(':');
            DeviceInputCodec.writeJsonString(out, b.json());
            out.write('}');
        }
        out.write(']');
        if (value.structuredJson().isPresent()) {
            String structured = value.structuredJson().get();
            DeviceInputCodec.validateStrictJsonObject(structured, "structuredJson");
            out.write(',');
            DeviceInputCodec.writeJsonString(out, "structuredJson");
            out.write(':');
            DeviceInputCodec.writeJsonString(out, structured);
        }
        if (value.receiptId().isPresent()) {
            out.write(',');
            DeviceInputCodec.writeJsonString(out, "receiptId");
            out.write(':');
            DeviceInputCodec.writeJsonString(out, value.receiptId().get());
        }
        out.write('}');
        byte[] bytes = out.toByteArray();
        if (bytes.length > DeviceInputCodec.MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Encoded DeviceOutput exceeds 32768 bytes");
        }
        return bytes;
    }

    /**
     * Strictly decodes canonical {@link DeviceOutput} bytes in exact declaration order, rejecting
     * unknown or reordered properties, duplicates, nulls, unpaired surrogates, trailing roots,
     * more than 64 blocks, and malformed inner JSON.
     *
     * @param payload UTF-8 JSON bytes
     * @return validated {@link DeviceOutput}
     * @throws NullPointerException if {@code payload} is null
     * @throws IllegalArgumentException if any structural, UTF-8, enum or size constraint fails
     */
    @Override
    public DeviceOutput decode(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        if (payload.length == 0 || payload.length > DeviceInputCodec.MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("DeviceOutput payload byte length out of range");
        }
        DeviceInputCodec.rejectBomAndValidateUtf8(payload);
        Outcome outcome;
        List<Block> blocks = new ArrayList<>();
        Optional<String> structuredJson = Optional.empty();
        Optional<String> receiptId = Optional.empty();
        try (JsonParser parser = DeviceInputCodec.JSON_FACTORY.createParser(ObjectReadContext.empty(), payload)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalArgumentException("DeviceOutput must be a JSON object");
            }
            String outcomeName = DeviceInputCodec.readExpectedStringField(parser, "outcome");
            outcome = Outcome.valueOf(outcomeName);
            if (parser.nextToken() != JsonToken.PROPERTY_NAME || !"content".equals(parser.currentName())) {
                throw new IllegalArgumentException("Expected content array after outcome");
            }
            if (parser.nextToken() != JsonToken.START_ARRAY) {
                throw new IllegalArgumentException("content must be a JSON array");
            }
            while (true) {
                JsonToken elem = parser.nextToken();
                if (elem == JsonToken.END_ARRAY) {
                    break;
                }
                if (elem != JsonToken.START_OBJECT) {
                    throw new IllegalArgumentException("content element must be a JSON object");
                }
                if (blocks.size() >= 64) {
                    throw new IllegalArgumentException("content exceeds 64 blocks");
                }
                String type = DeviceInputCodec.readExpectedStringField(parser, "type");
                String json = DeviceInputCodec.readExpectedStringField(parser, "json");
                if (parser.nextToken() != JsonToken.END_OBJECT) {
                    throw new IllegalArgumentException("Unexpected extra field in Block");
                }
                DeviceInputCodec.validateStrictJsonObject(json, "block.json");
                blocks.add(new Block(type, json));
            }
            JsonToken next = parser.nextToken();
            if (next == JsonToken.PROPERTY_NAME && "structuredJson".equals(parser.currentName())) {
                if (parser.nextToken() != JsonToken.VALUE_STRING) {
                    throw new IllegalArgumentException("structuredJson must be a JSON string");
                }
                String s = parser.getString();
                DeviceInputCodec.validateStrictJsonObject(s, "structuredJson");
                structuredJson = Optional.of(s);
                next = parser.nextToken();
            }
            if (next == JsonToken.PROPERTY_NAME && "receiptId".equals(parser.currentName())) {
                if (parser.nextToken() != JsonToken.VALUE_STRING) {
                    throw new IllegalArgumentException("receiptId must be a JSON string");
                }
                String r = parser.getString();
                DeviceInputCodec.validateScalarUnicode(r, "receiptId");
                receiptId = Optional.of(r);
                next = parser.nextToken();
            }
            if (next != JsonToken.END_OBJECT) {
                throw new IllegalArgumentException("Unexpected or out-of-order property in DeviceOutput");
            }
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("Trailing JSON token after DeviceOutput");
            }
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Malformed DeviceOutput JSON");
        }
        return new DeviceOutput(outcome, blocks, structuredJson, receiptId);
    }
}
