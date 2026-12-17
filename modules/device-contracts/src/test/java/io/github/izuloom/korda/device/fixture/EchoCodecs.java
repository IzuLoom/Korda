package io.github.izuloom.korda.device.fixture;

import io.github.izuloom.korda.device.Codec;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.internal.FieldLimits;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Deterministic UTF-8 JSON object codecs for the DEV-C01 echo service sample ({@code demo.input}
 * and {@code demo.output}).
 */
public final class EchoCodecs {
    /** Prevents instantiation of this codec factory. */
    private EchoCodecs() {}

    /**
     * Returns a deterministic codec encoding {@code {"text":"<value>"}} under schema
     * {@code demo.input}.
     *
     * @return input codec for echo requests
     */
    public static Codec<String> inputCodec() {
        return new SingleStringFieldCodec("demo.input", "text");
    }

    /**
     * Returns a deterministic codec encoding {@code {"echo":"<value>"}} under schema
     * {@code demo.output}.
     *
     * @return output codec for echo responses
     */
    public static Codec<String> outputCodec() {
        return new SingleStringFieldCodec("demo.output", "echo");
    }

    /**
     * Creates the canonical DEV-C01 {@code demo/echo} v1 method definition.
     *
     * @param progress whether progress notices are enabled
     * @param cancellable whether explicit cancellation is enabled
     * @return typed echo method definition
     */
    public static Method<String, String> echoMethod(boolean progress, boolean cancellable) {
        return new Method<>(
                "demo",
                "echo",
                1,
                "demo.read",
                4,
                progress,
                cancellable,
                inputCodec(),
                outputCodec());
    }

    /**
     * Escapes a string value according to DEV-C01 compact JSON rules: literal scalar Unicode except
     * double quote, backslash and U+0000..U+001F as lowercase six-byte Unicode escapes.
     *
     * @param value string to escape
     * @return JSON-escaped content without enclosing quotes
     */
    public static String escapeJsonString(String value) {
        Objects.requireNonNull(value, "value");
        FieldLimits.validateScalarUnicode(value, "value", false);
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c < 0x20) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Single-property deterministic UTF-8 JSON object codec rejecting unknown or missing fields.
     */
    private static final class SingleStringFieldCodec implements Codec<String> {
        private final String schemaId;
        private final String property;

        /**
         * Creates a codec bound to {@code schemaId} and a single required string property.
         *
         * @param schemaId opaque dotted schema ID
         * @param property sole required JSON property name
         */
        SingleStringFieldCodec(String schemaId, String property) {
            this.schemaId = FieldLimits.requireDottedId(schemaId, "schemaId");
            this.property = FieldLimits.requirePlainId(property, "property");
        }

        /**
         * Returns the schema identifier.
         *
         * @return dotted schema identifier
         */
        @Override
        public String schemaId() {
            return schemaId;
        }

        /**
         * Encodes {@code value} into compact UTF-8 JSON {@code {"<property>":"<escaped>"}}.
         *
         * @param value non-null string value
         * @return owned UTF-8 byte copy
         */
        @Override
        public byte[] encode(String value) {
            Objects.requireNonNull(value, "value");
            String json = "{\"" + property + "\":\"" + escapeJsonString(value) + "\"}";
            byte[] raw = json.getBytes(StandardCharsets.UTF_8);
            FieldLimits.validateJsonObjectBytes(raw, FieldLimits.MAX_PAYLOAD_BYTES, "encoded");
            return raw;
        }

        /**
         * Validates and decodes a single-property UTF-8 JSON object.
         *
         * @param payload UTF-8 JSON bytes
         * @return decoded string property value
         */
        @Override
        public String decode(byte[] payload) {
            byte[] copy = FieldLimits.copyAndValidateJsonPayload(payload, "payload");
            String text = FieldLimits.decodeStrictUtf8(copy, "payload").trim();
            int pos = skipWs(text, 1);
            if (pos >= text.length() || text.charAt(pos) != '"') {
                throw new IllegalArgumentException("Missing required property " + property);
            }
            ParsedString key = readJsonString(text, pos);
            if (!property.equals(key.value)) {
                throw new IllegalArgumentException("Unexpected property: " + key.value);
            }
            pos = skipWs(text, key.nextPos);
            if (pos >= text.length() || text.charAt(pos) != ':') {
                throw new IllegalArgumentException("Expected ':'");
            }
            pos = skipWs(text, pos + 1);
            if (pos >= text.length() || text.charAt(pos) != '"') {
                throw new IllegalArgumentException("Property value must be a JSON string");
            }
            ParsedString val = readJsonString(text, pos);
            pos = skipWs(text, val.nextPos);
            if (pos != text.length() - 1 || text.charAt(pos) != '}') {
                throw new IllegalArgumentException("Unexpected extra fields in object");
            }
            return val.value;
        }

        /**
         * Advances past JSON whitespace characters starting at {@code idx}.
         *
         * @param text source text
         * @param idx starting offset
         * @return offset of first non-whitespace character
         */
        private static int skipWs(String text, int idx) {
            int pos = idx;
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
            return pos;
        }

        /**
         * Reads a JSON string literal beginning at the opening quote offset.
         *
         * @param text source JSON text
         * @param start offset of opening double quote
         * @return decoded value and next character offset
         */
        private static ParsedString readJsonString(String text, int start) {
            int pos = start + 1;
            StringBuilder sb = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') {
                    return new ParsedString(sb.toString(), pos);
                }
                if (c == '\\') {
                    char esc = text.charAt(pos++);
                    switch (esc) {
                        case '"':
                        case '\\':
                        case '/':
                            sb.append(esc);
                            break;
                        case 'b':
                            sb.append('\b');
                            break;
                        case 'f':
                            sb.append('\f');
                            break;
                        case 'n':
                            sb.append('\n');
                            break;
                        case 'r':
                            sb.append('\r');
                            break;
                        case 't':
                            sb.append('\t');
                            break;
                        case 'u':
                            sb.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("Invalid escape");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        /**
         * Holder for a decoded JSON string and the index immediately after its closing quote.
         */
        private static final class ParsedString {
            final String value;
            final int nextPos;

            /**
             * Creates a parsed string result.
             *
             * @param value decoded string
             * @param nextPos index after closing quote
             */
            ParsedString(String value, int nextPos) {
                this.value = value;
                this.nextPos = nextPos;
            }
        }
    }
}
