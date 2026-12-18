package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.mcp.Progress;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.Objects;
import java.util.Optional;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;

/**
 * Canonical UTF-8 JSON codec translating MCP {@link Progress} samples to and from bounded
 * DEV-C01 {@link io.github.izuloom.korda.device.Progress} payload bytes.
 *
 * <p>Emits {@code {"value":"<plain>"}} or {@code {"value":"<plain>","total":"<plain>"}} using
 * {@code BigDecimal.valueOf(d).stripTrailingZeros().toPlainString()} with signed zeros normalized
 * to {@code "0"}. Drops any sample whose decimal representation exceeds 64 characters or carries
 * non-finite/negative numbers. Free-form {@code message} text is never serialized onto WSS.
 */
public final class DeviceProgressCodec {

    /** Maximum permitted decimal character length per progress number. */
    public static final int MAX_DECIMAL_CHARS = 64;

    /** Prevents instantiation of this static progress codec utility. */
    private DeviceProgressCodec() {}

    /**
     * Encodes an MCP {@link Progress} into canonical DEV-C01 progress JSON payload bytes, or
     * returns {@link Optional#empty()} when a numeric value cannot be represented within the
     * 64-character plain decimal bound.
     *
     * @param progress MCP progress sample (message field is intentionally dropped)
     * @return canonical UTF-8 JSON payload bytes, or empty if unrepresentable
     */
    public static Optional<byte[]> encodePayload(Progress progress) {
        Objects.requireNonNull(progress, "progress");
        Optional<String> valueStr = formatPlainDecimal(progress.value(), false);
        if (valueStr.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> totalStr = Optional.empty();
        if (progress.total().isPresent()) {
            totalStr = formatPlainDecimal(progress.total().get(), true);
            if (totalStr.isEmpty()) {
                return Optional.empty();
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        out.write('{');
        DeviceInputCodec.writeJsonString(out, "value");
        out.write(':');
        DeviceInputCodec.writeJsonString(out, valueStr.get());
        if (totalStr.isPresent()) {
            out.write(',');
            DeviceInputCodec.writeJsonString(out, "total");
            out.write(':');
            DeviceInputCodec.writeJsonString(out, totalStr.get());
        }
        out.write('}');
        return Optional.of(out.toByteArray());
    }

    /**
     * Decodes a DEV-C01 {@code Progress} payload into an MCP {@link Progress} with absent message.
     *
     * @param sequence positive progress sequence number
     * @param payload UTF-8 JSON progress payload bytes
     * @return decoded MCP {@link Progress}
     * @throws IllegalArgumentException if the payload is malformed, has unknown keys, exceeds
     *     64-character decimal bounds, or violates finite/sign rules
     */
    public static Progress decodePayload(long sequence, byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        if (sequence <= 0L) {
            throw new IllegalArgumentException("Progress sequence must be positive");
        }
        if (payload.length == 0 || payload.length > 512) {
            throw new IllegalArgumentException("Progress payload byte length out of range");
        }
        DeviceInputCodec.rejectBomAndValidateUtf8(payload);
        double value;
        Optional<Double> total = Optional.empty();
        try (JsonParser parser = DeviceInputCodec.JSON_FACTORY.createParser(ObjectReadContext.empty(), payload)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalArgumentException("Progress payload must be a JSON object");
            }
            String rawVal = DeviceInputCodec.readExpectedStringField(parser, "value");
            value = parsePlainDecimal(rawVal, false);
            JsonToken next = parser.nextToken();
            if (next == JsonToken.PROPERTY_NAME && "total".equals(parser.currentName())) {
                if (parser.nextToken() != JsonToken.VALUE_STRING) {
                    throw new IllegalArgumentException("Progress total must be a JSON string");
                }
                double t = parsePlainDecimal(parser.getString(), true);
                total = Optional.of(t);
                next = parser.nextToken();
            }
            if (next != JsonToken.END_OBJECT) {
                throw new IllegalArgumentException("Unexpected property in progress payload");
            }
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("Trailing token after progress payload");
            }
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Malformed progress JSON payload");
        }
        return new Progress(sequence, value, total, Optional.empty());
    }

    /** Formats a finite nonnegative (or strictly positive) double as a bounded plain decimal string. */
    private static Optional<String> formatPlainDecimal(double number, boolean requirePositive) {
        if (!Double.isFinite(number)) {
            return Optional.empty();
        }
        if (requirePositive ? number <= 0.0d : number < 0.0d) {
            return Optional.empty();
        }
        if (number == 0.0d) {
            return Optional.of("0");
        }
        String plain = BigDecimal.valueOf(number).stripTrailingZeros().toPlainString();
        if (plain.length() > MAX_DECIMAL_CHARS) {
            return Optional.empty();
        }
        return Optional.of(plain);
    }

    /** Parses a strict nonnegative (or strictly positive) plain decimal string up to 64 chars. */
    private static double parsePlainDecimal(String raw, boolean requirePositive) {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_DECIMAL_CHARS) {
            throw new IllegalArgumentException("Progress decimal string out of bounds");
        }
        if (raw.charAt(0) == '-' || raw.charAt(0) == '+' || raw.indexOf('e') >= 0 || raw.indexOf('E') >= 0) {
            throw new IllegalArgumentException("Progress decimal must be unsigned plain decimal");
        }
        BigDecimal bd;
        try {
            bd = new BigDecimal(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid progress decimal number");
        }
        double d = bd.doubleValue();
        if (!Double.isFinite(d) || (requirePositive ? d <= 0.0d : d < 0.0d)) {
            throw new IllegalArgumentException("Progress value out of range");
        }
        return d;
    }
}
