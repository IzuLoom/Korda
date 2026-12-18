package io.github.izuloom.korda.release.internal.report;

import io.github.izuloom.korda.release.internal.Validation;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.json.JsonFactory;

/**
 * Strict Jackson Core 3.3.0 streaming JSON utilities enforcing REL-1.3 input safety: no UTF-8 BOM,
 * valid UTF-8 decoding, no duplicate object keys, no trailing tokens, depth cap 64, scalar cap
 * 64 KiB UTF-8, and canonical integer validation without reflection or polymorphic binding.
 */
public final class StrictJson {

    /** Shared stateless Jackson 3.3.0 streaming factory with strict bounds and duplicate detection. */
    private static final JsonFactory FACTORY = JsonFactory.builder()
            .disable(TokenStreamFactory.Feature.CHARSET_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(Validation.MAX_PATH_DEPTH)
                    .maxStringLength(Validation.MAX_SCALAR_BYTES)
                    .maxNameLength(Validation.MAX_SCALAR_BYTES)
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    /** Prevents instantiation of this stateless JSON helper. */
    private StrictJson() {}

    /**
     * Validates raw JSON bytes (non-empty, no UTF-8 BOM, valid UTF-8 sequence) and opens a strict
     * Jackson streaming {@link JsonParser}.
     *
     * @param bytes raw UTF-8 JSON bytes
     * @return open streaming parser positioned before the first token
     * @throws IOException if bytes are empty, start with a BOM, contain invalid UTF-8, or fail
     *     parser initialization
     */
    public static JsonParser openParser(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) {
            throw new IOException("Empty JSON document");
        }
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            throw new IOException("UTF-8 BOM is forbidden in JSON document");
        }
        verifyStrictUtf8(bytes);
        try {
            return FACTORY.createParser(ObjectReadContext.empty(), bytes);
        } catch (JacksonException ex) {
            throw new IOException("Malformed JSON input", ex);
        }
    }

    /**
     * Verifies that {@code bytes} is valid UTF-8 without surrogate or overlong encodings.
     *
     * @param bytes raw bytes
     * @throws IOException if decoding fails
     */
    private static void verifyStrictUtf8(byte[] bytes) throws IOException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            decoder.decode(ByteBuffer.wrap(bytes));
        } catch (CharacterCodingException ex) {
            throw new IOException("Invalid UTF-8 byte sequence in JSON input", ex);
        }
    }

    /**
     * Ensures no trailing JSON token exists after the root value.
     *
     * @param p active JSON parser positioned at the end of the root value
     * @throws IOException if trailing data or malformed syntax follows the root value
     */
    public static void expectEndOfInput(JsonParser p) throws IOException {
        try {
            JsonToken trailing = p.nextToken();
            if (trailing != null) {
                throw new IOException("Unexpected trailing JSON token: " + trailing);
            }
        } catch (JacksonException ex) {
            throw new IOException("Trailing garbage in JSON document", ex);
        }
    }

    /**
     * Advances to the next token, translating Jackson runtime exceptions into {@link IOException}.
     *
     * @param p active JSON parser
     * @return next token or null at EOF
     * @throws IOException on syntax or constraint violation
     */
    public static JsonToken nextToken(JsonParser p) throws IOException {
        try {
            return p.nextToken();
        } catch (JacksonException ex) {
            throw new IOException("JSON syntax or bound error: " + ex.getOriginalMessage(), ex);
        }
    }

    /**
     * Reads a bounded Unicode string from the current {@link JsonToken#VALUE_STRING} token.
     *
     * @param p active JSON parser positioned at a string token
     * @param field field name for diagnostics
     * @return validated bounded Unicode string
     * @throws IOException if the current token is not a string or fails Unicode/size validation
     */
    public static String readString(JsonParser p, String field) throws IOException {
        if (p.currentToken() != JsonToken.VALUE_STRING) {
            throw new IOException("Expected string for " + field + ", got " + p.currentToken());
        }
        try {
            String val = p.getString();
            return Validation.requireBoundedUnicode(val, field);
        } catch (JacksonException | IllegalArgumentException ex) {
            throw new IOException("Invalid string for " + field, ex);
        }
    }

    /**
     * Reads a canonical decimal signed 64-bit integer from the current
     * {@link JsonToken#VALUE_NUMBER_INT} token, rejecting floats, exponents, and {@code -0}.
     *
     * @param p active JSON parser positioned at an integer token
     * @param field field name for diagnostics
     * @return parsed long integer
     * @throws IOException if the token is not a canonical integer
     */
    public static long readCanonicalLong(JsonParser p, String field) throws IOException {
        if (p.currentToken() != JsonToken.VALUE_NUMBER_INT) {
            throw new IOException("Expected canonical integer for " + field + ", got " + p.currentToken());
        }
        try {
            String raw = p.getString();
            if (raw == null || raw.isEmpty() || raw.equals("-0")
                    || raw.indexOf('e') >= 0 || raw.indexOf('E') >= 0 || raw.indexOf('.') >= 0) {
                throw new IOException("Noncanonical integer for " + field + ": " + raw);
            }
            return Long.parseLong(raw);
        } catch (JacksonException | NumberFormatException ex) {
            throw new IOException("Invalid integer for " + field, ex);
        }
    }

    /**
     * Reads a canonical decimal signed 32-bit integer from the current integer token.
     *
     * @param p active JSON parser positioned at an integer token
     * @param field field name for diagnostics
     * @return parsed int value
     * @throws IOException if the token is not a canonical 32-bit integer
     */
    public static int readCanonicalInt(JsonParser p, String field) throws IOException {
        long val = readCanonicalLong(p, field);
        if (val < Integer.MIN_VALUE || val > Integer.MAX_VALUE) {
            throw new IOException("Integer out of 32-bit range for " + field + ": " + val);
        }
        return (int) val;
    }

    /**
     * Skips an arbitrary JSON value while enforcing strict nesting depth and string bounds.
     *
     * @param p active JSON parser positioned at the start of the value to skip
     * @throws IOException if the skipped subtree violates JSON syntax, duplicate keys, or bounds
     */
    public static void skipValueStrictly(JsonParser p) throws IOException {
        JsonToken tok = p.currentToken();
        if (tok == null) {
            throw new IOException("Unexpected EOF while skipping value");
        }
        if (tok == JsonToken.VALUE_STRING) {
            readString(p, "ignored");
            return;
        }
        if (tok == JsonToken.START_OBJECT) {
            while (nextToken(p) != JsonToken.END_OBJECT) {
                if (p.currentToken() != JsonToken.PROPERTY_NAME) {
                    throw new IOException("Expected property name while skipping object");
                }
                nextToken(p);
                skipValueStrictly(p);
            }
            return;
        }
        if (tok == JsonToken.START_ARRAY) {
            while (nextToken(p) != JsonToken.END_ARRAY) {
                skipValueStrictly(p);
            }
        }
    }
}
