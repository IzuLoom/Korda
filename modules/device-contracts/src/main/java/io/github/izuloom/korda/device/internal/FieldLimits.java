package io.github.izuloom.korda.device.internal;

import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.CatalogPage;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Pure-JDK DEV-C01 Wire v1 field, scalar, base64url, UTF-8 and JSON object validation rules.
 *
 * <p>All methods are stateless, thread-safe and throw {@link NullPointerException} for null
 * references or {@link IllegalArgumentException} for malformed values without performing I/O.
 */
public final class FieldLimits {
    /** Maximum length of wire identifiers, refs and JSON object property names. */
    public static final int MAX_ID_LENGTH = 128;

    /** Minimum allowed capability version and maxParallel value. */
    public static final int MIN_UINT16_POSITIVE = 1;

    /** Maximum allowed capability version and maxParallel value. */
    public static final int MAX_UINT16 = 65_535;

    /** Maximum UTF-8 byte length of a sanitized {@link Problem} message. */
    public static final int MAX_PROBLEM_MESSAGE_BYTES = 256;

    /** Maximum decoded JSON payload size in bytes (32 KiB). */
    public static final int MAX_PAYLOAD_BYTES = 32_768;

    /** Maximum assembled UTF-8 Wire v1 envelope size in bytes (64 KiB). */
    public static final int MAX_ENVELOPE_BYTES = 65_536;

    /** Minimum negotiated Wire v1 envelope size in bytes (8 KiB). */
    public static final int MIN_ENVELOPE_BYTES = 8_192;

    /** Maximum length of canonical unpadded base64url text for a 32 KiB payload. */
    public static final int MAX_BASE64URL_LENGTH = 43_691;

    /** Maximum credential proof length in bytes for {@link Evidence}. */
    public static final int MAX_EVIDENCE_BYTES = 16_384;

    /** Maximum capability entries in a {@link Manifest} or {@link Services} table. */
    public static final int MAX_CAPABILITIES = 64;

    /** Maximum entries in a single {@link CatalogPage}. */
    public static final int MAX_CATALOG_PAGE_LIMIT = 100;

    /** Maximum transfer byte length (1 TiB inclusive). */
    public static final long MAX_TRANSFER_BYTES = 1_099_511_627_776L;

    /** Fixed v1 transfer part size in bytes (4 MiB). */
    public static final long TRANSFER_PART_BYTES = 4_194_304L;

    /** Maximum JSON nesting depth permitted by Wire v1. */
    public static final int MAX_JSON_DEPTH = 16;

    /** Maximum JSON token count permitted by Wire v1. */
    public static final int MAX_JSON_TOKENS = 4_096;

    /** Maximum decoded JSON string character length permitted by Wire v1. */
    public static final int MAX_JSON_STRING_CHARS = 49_152;

    /** Default retry delay in milliseconds for retryable pre-dispatch codes. */
    public static final long DEFAULT_RETRY_AFTER_MS = 1_000L;

    /** Error codes permitted to carry {@code retryable = true}. */
    private static final Set<String> RETRYABLE_CODES = Set.of("BUSY", "OFFLINE", "STALE_ROUTE");

    /** Prevents instantiation of this stateless validation utility. */
    private FieldLimits() {}

    /**
     * Validates a case-sensitive plain Wire v1 identifier matching {@code [A-Za-z0-9_-]{1,128}}.
     *
     * @param value identifier text to check
     * @param field logical parameter name for diagnostics
     * @return the validated identifier
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} violates the plain ID grammar
     */
    public static String requirePlainId(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len == 0 || len > MAX_ID_LENGTH) {
            throw new IllegalArgumentException(field + " length out of range");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (!isPlainIdChar(c)) {
                throw new IllegalArgumentException(field + " contains invalid character");
            }
        }
        return value;
    }

    /**
     * Validates a case-sensitive dotted Wire v1 identifier matching {@code [A-Za-z0-9._-]{1,128}}.
     *
     * @param value dotted identifier text to check
     * @param field logical parameter name for diagnostics
     * @return the validated identifier
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} violates the dotted ID grammar
     */
    public static String requireDottedId(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len == 0 || len > MAX_ID_LENGTH) {
            throw new IllegalArgumentException(field + " length out of range");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (!isPlainIdChar(c) && c != '.') {
                throw new IllegalArgumentException(field + " contains invalid character");
            }
        }
        return value;
    }

    /**
     * Validates an inclusive positive 16-bit integer in {@code 1..65535}.
     *
     * @param value integer value to check
     * @param field logical parameter name for diagnostics
     * @return the validated integer
     * @throws IllegalArgumentException if {@code value} is outside {@code 1..65535}
     */
    public static int requirePositiveUint16(int value, String field) {
        if (value < MIN_UINT16_POSITIVE || value > MAX_UINT16) {
            throw new IllegalArgumentException(field + " must be in 1..65535");
        }
        return value;
    }

    /**
     * Validates a strictly positive 64-bit integer.
     *
     * @param value long value to check
     * @param field logical parameter name for diagnostics
     * @return the validated positive long
     * @throws IllegalArgumentException if {@code value <= 0}
     */
    public static long requirePositiveLong(long value, String field) {
        if (value <= 0L) {
            throw new IllegalArgumentException(field + " must be positive");
        }
        return value;
    }

    /**
     * Validates a nonnegative 64-bit integer.
     *
     * @param value long value to check
     * @param field logical parameter name for diagnostics
     * @return the validated nonnegative long
     * @throws IllegalArgumentException if {@code value < 0}
     */
    public static long requireNonNegativeLong(long value, String field) {
        if (value < 0L) {
            throw new IllegalArgumentException(field + " must be nonnegative");
        }
        return value;
    }

    /**
     * Validates a lowercase 64-character hexadecimal SHA-256 digest string.
     *
     * @param value digest string to check
     * @param field logical parameter name for diagnostics
     * @return the validated digest
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is not 64 lowercase hex characters
     */
    public static String requireSha256Hex(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.length() != 64) {
            throw new IllegalArgumentException(field + " must be 64 lowercase hex characters");
        }
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                throw new IllegalArgumentException(field + " must be lowercase hexadecimal");
            }
        }
        return value;
    }

    /**
     * Validates a safe UTF-8 {@link Problem} message of at most 256 UTF-8 bytes without unpaired
     * surrogates or ASCII control characters.
     *
     * @param message message text to check
     * @return the validated message
     * @throws NullPointerException if {@code message} is null
     * @throws IllegalArgumentException if {@code message} exceeds 256 UTF-8 bytes or contains
     *     unpaired surrogates or control characters
     */
    public static String requireProblemMessage(String message) {
        Objects.requireNonNull(message, "message");
        validateScalarUnicode(message, "message", true);
        if (message.getBytes(StandardCharsets.UTF_8).length > MAX_PROBLEM_MESSAGE_BYTES) {
            throw new IllegalArgumentException("message exceeds 256 UTF-8 bytes");
        }
        return message;
    }

    /**
     * Validates {@link Problem} retryability and delay invariants.
     *
     * @param code already-validated problem code
     * @param retryable requested retry flag
     * @param retryAfterMs requested retry delay in milliseconds
     * @throws IllegalArgumentException if retryability or delay violates DEV-C01 error rules
     */
    public static void validateProblemRetry(String code, boolean retryable, long retryAfterMs) {
        if (retryAfterMs < 0L) {
            throw new IllegalArgumentException("retryAfterMs must be nonnegative");
        }
        if (retryable && !RETRYABLE_CODES.contains(code)) {
            throw new IllegalArgumentException("Problem code is not retryable");
        }
        if (!retryable && retryAfterMs > 0L) {
            throw new IllegalArgumentException("Non-retryable problem must have zero retryAfterMs");
        }
    }

    /**
     * Returns whether the given machine code permits pre-dispatch retries under DEV-C01.
     *
     * @param code machine error code
     * @return {@code true} only for {@code BUSY}, {@code OFFLINE} and {@code STALE_ROUTE}
     */
    public static boolean isRetryableCode(String code) {
        return code != null && RETRYABLE_CODES.contains(code);
    }

    /**
     * Parses a strict Wire v1 decimal long string representing a signed 64-bit nonnegative integer
     * with no sign, whitespace or leading zero other than {@code "0"}.
     *
     * @param text decimal text to parse
     * @param field logical field name for diagnostics
     * @return parsed nonnegative {@code long}
     * @throws NullPointerException if {@code text} is null
     * @throws IllegalArgumentException if {@code text} violates Wire v1 decimal long grammar or
     *     overflows {@link Long#MAX_VALUE}
     */
    public static long parseDecimalLong(String text, String field) {
        Objects.requireNonNull(text, field);
        int len = text.length();
        if (len == 0 || len > 19) {
            throw new IllegalArgumentException(field + " is not a valid decimal long");
        }
        if (len > 1 && text.charAt(0) == '0') {
            throw new IllegalArgumentException(field + " must not have leading zeros");
        }
        long acc = 0L;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException(field + " contains non-digit character");
            }
            int digit = c - '0';
            if (acc > (Long.MAX_VALUE - digit) / 10L) {
                throw new IllegalArgumentException(field + " overflows signed 64-bit integer");
            }
            acc = acc * 10L + digit;
        }
        return acc;
    }

    /**
     * Encodes a nonnegative byte slice using canonical unpadded base64url.
     *
     * @param raw bytes to encode
     * @return canonical unpadded base64url text
     * @throws NullPointerException if {@code raw} is null
     */
    public static String encodeBase64Url(byte[] raw) {
        Objects.requireNonNull(raw, "raw");
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /**
     * Decodes a canonical unpadded base64url string bounded to at most 32768 decoded bytes.
     *
     * @param encoded canonical unpadded base64url text
     * @param field logical field name for diagnostics
     * @return freshly allocated decoded byte array
     * @throws NullPointerException if {@code encoded} is null
     * @throws IllegalArgumentException if {@code encoded} is non-canonical, oversized or invalid
     */
    public static byte[] decodeBase64Url(String encoded, String field) {
        Objects.requireNonNull(encoded, field);
        int len = encoded.length();
        if (len > MAX_BASE64URL_LENGTH || (len & 3) == 1) {
            throw new IllegalArgumentException(field + " base64url length invalid");
        }
        for (int i = 0; i < len; i++) {
            char c = encoded.charAt(i);
            if (!isPlainIdChar(c)) {
                throw new IllegalArgumentException(field + " contains invalid base64url character");
            }
        }
        byte[] decoded = Base64.getUrlDecoder().decode(encoded);
        if (decoded.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(field + " decoded payload exceeds 32768 bytes");
        }
        String reencoded = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded);
        if (!reencoded.equals(encoded)) {
            throw new IllegalArgumentException(field + " is not canonical unpadded base64url");
        }
        return decoded;
    }

    /**
     * Copies and validates a bounded UTF-8 JSON object payload of at most 32768 bytes.
     *
     * @param payload raw payload bytes
     * @param field logical field name for diagnostics
     * @return owned defensive copy of the validated JSON object bytes
     * @throws NullPointerException if {@code payload} is null
     * @throws IllegalArgumentException if {@code payload} is empty, oversized, malformed UTF-8 or
     *     not a single bounded Wire v1 JSON object
     */
    public static byte[] copyAndValidateJsonPayload(byte[] payload, String field) {
        Objects.requireNonNull(payload, field);
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(field + " length must be in 1.." + MAX_PAYLOAD_BYTES);
        }
        byte[] copy = payload.clone();
        validateJsonObjectBytes(copy, MAX_PAYLOAD_BYTES, field);
        return copy;
    }

    /**
     * Validates that {@code bytes} is a single strict UTF-8 JSON object within {@code maxBytes}
     * obeying all DEV-C01 Wire v1 structural limits (no BOM, no unpaired surrogates, no JSON null,
     * no duplicate keys even across escapes, depth <= 16, tokens <= 4096, key <= 128 chars, string
     * <= 49152 chars, no trailing tokens).
     *
     * @param bytes UTF-8 bytes to validate
     * @param maxBytes inclusive byte ceiling
     * @param field logical field name for diagnostics
     * @throws NullPointerException if {@code bytes} is null
     * @throws IllegalArgumentException if any UTF-8 or JSON constraint is violated
     */
    public static void validateJsonObjectBytes(byte[] bytes, int maxBytes, String field) {
        Objects.requireNonNull(bytes, field);
        if (bytes.length == 0 || bytes.length > maxBytes) {
            throw new IllegalArgumentException(field + " length must be in 1.." + maxBytes);
        }
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            throw new IllegalArgumentException(field + " must not start with a UTF-8 BOM");
        }
        String text = decodeStrictUtf8(bytes, field);
        new StrictJsonObjectValidator(text, field).validate();
    }

    /**
     * Decodes UTF-8 bytes strictly, rejecting malformed byte sequences and surrogate encodings.
     *
     * @param bytes UTF-8 input bytes
     * @param field logical field name for diagnostics
     * @return decoded Java string
     * @throws IllegalArgumentException if {@code bytes} is not valid UTF-8
     */
    public static String decodeStrictUtf8(byte[] bytes, String field) {
        try {
            CharBuffer chars = StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return chars.toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException(field + " contains invalid UTF-8");
        }
    }

    /**
     * Compares two endpoints in unsigned ASCII lexicographic order of device, application and
     * instance identifiers.
     *
     * @param a first endpoint
     * @param b second endpoint
     * @return negative, zero or positive comparison result
     */
    public static int compareEndpoints(Endpoint a, Endpoint b) {
        int c = a.deviceId().compareTo(b.deviceId());
        if (c != 0) {
            return c;
        }
        c = a.applicationId().compareTo(b.applicationId());
        if (c != 0) {
            return c;
        }
        return a.instanceId().compareTo(b.instanceId());
    }

    /**
     * Compares two capabilities by service, methodId and numeric version.
     *
     * @param a first capability
     * @param b second capability
     * @return negative, zero or positive comparison result
     */
    public static int compareCapabilities(Capability a, Capability b) {
        int c = a.service().compareTo(b.service());
        if (c != 0) {
            return c;
        }
        c = a.methodId().compareTo(b.methodId());
        if (c != 0) {
            return c;
        }
        return Integer.compare(a.version(), b.version());
    }

    /**
     * Verifies that every code unit in {@code text} forms valid Unicode scalar values.
     *
     * @param text string to check
     * @param field logical field name for diagnostics
     * @param forbidControls whether ASCII control characters below {@code 0x20} or {@code 0x7F} are forbidden
     * @throws IllegalArgumentException if an unpaired surrogate or forbidden control character is found
     */
    public static void validateScalarUnicode(String text, String field, boolean forbidControls) {
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (forbidControls && (c < 0x20 || c == 0x7F)) {
                throw new IllegalArgumentException(field + " contains control character");
            }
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
     * Checks whether a character belongs to the plain Wire v1 ID alphabet {@code [A-Za-z0-9_-]}.
     *
     * @param c character to check
     * @return {@code true} if permitted in a plain ID
     */
    private static boolean isPlainIdChar(char c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '-';
    }

    /**
     * Recursive-descent validator for strict DEV-C01 Wire v1 UTF-8 JSON objects.
     */
    private static final class StrictJsonObjectValidator {
        private final String text;
        private final String field;
        private final int length;
        private int pos;
        private int tokens;

        /**
         * Creates a validator over a decoded UTF-8 string.
         *
         * @param text decoded UTF-8 text
         * @param field logical field name for diagnostics
         */
        StrictJsonObjectValidator(String text, String field) {
            this.text = text;
            this.field = field;
            this.length = text.length();
        }

        /**
         * Validates that the input is exactly one Wire v1 JSON object with no trailing tokens.
         */
        void validate() {
            skipWhitespace();
            if (pos >= length || text.charAt(pos) != '{') {
                throw new IllegalArgumentException(field + " must be a JSON object");
            }
            parseObject(1);
            skipWhitespace();
            if (pos != length) {
                throw new IllegalArgumentException(field + " has trailing JSON content");
            }
        }

        /**
         * Advances past insignificant JSON whitespace characters.
         */
        private void skipWhitespace() {
            while (pos < length) {
                char c = text.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        /**
         * Consumes one JSON token from the bounded 4096-token budget.
         */
        private void consumeToken() {
            tokens++;
            if (tokens > MAX_JSON_TOKENS) {
                throw new IllegalArgumentException(field + " exceeds maximum JSON token count");
            }
        }

        /**
         * Validates a JSON object at the given 1-based nesting depth.
         *
         * @param depth current nesting depth
         */
        private void parseObject(int depth) {
            if (depth > MAX_JSON_DEPTH) {
                throw new IllegalArgumentException(field + " exceeds maximum JSON depth");
            }
            consumeToken(); // '{'
            pos++;
            skipWhitespace();
            if (pos < length && text.charAt(pos) == '}') {
                consumeToken(); // '}'
                pos++;
                return;
            }
            Set<String> keys = new HashSet<>();
            while (true) {
                skipWhitespace();
                if (pos >= length || text.charAt(pos) != '"') {
                    throw new IllegalArgumentException(field + " expected JSON object key");
                }
                String key = parseString(MAX_ID_LENGTH);
                if (!keys.add(key)) {
                    throw new IllegalArgumentException(field + " contains duplicate JSON property");
                }
                skipWhitespace();
                if (pos >= length || text.charAt(pos) != ':') {
                    throw new IllegalArgumentException(field + " expected ':' after property name");
                }
                pos++;
                parseValue(depth);
                skipWhitespace();
                if (pos >= length) {
                    throw new IllegalArgumentException(field + " unterminated JSON object");
                }
                char sep = text.charAt(pos);
                if (sep == ',') {
                    pos++;
                } else if (sep == '}') {
                    consumeToken(); // '}'
                    pos++;
                    return;
                } else {
                    throw new IllegalArgumentException(field + " expected ',' or '}' in object");
                }
            }
        }

        /**
         * Validates a JSON array at the given 1-based nesting depth.
         *
         * @param depth current nesting depth
         */
        private void parseArray(int depth) {
            if (depth > MAX_JSON_DEPTH) {
                throw new IllegalArgumentException(field + " exceeds maximum JSON depth");
            }
            consumeToken(); // '['
            pos++;
            skipWhitespace();
            if (pos < length && text.charAt(pos) == ']') {
                consumeToken(); // ']'
                pos++;
                return;
            }
            while (true) {
                parseValue(depth);
                skipWhitespace();
                if (pos >= length) {
                    throw new IllegalArgumentException(field + " unterminated JSON array");
                }
                char sep = text.charAt(pos);
                if (sep == ',') {
                    pos++;
                } else if (sep == ']') {
                    consumeToken(); // ']'
                    pos++;
                    return;
                } else {
                    throw new IllegalArgumentException(field + " expected ',' or ']' in array");
                }
            }
        }

        /**
         * Validates a single JSON value at the parent container depth.
         *
         * @param parentDepth nesting depth of the enclosing container
         */
        private void parseValue(int parentDepth) {
            skipWhitespace();
            if (pos >= length) {
                throw new IllegalArgumentException(field + " unexpected end of JSON");
            }
            char c = text.charAt(pos);
            switch (c) {
                case '{':
                    parseObject(parentDepth + 1);
                    break;
                case '[':
                    parseArray(parentDepth + 1);
                    break;
                case '"':
                    parseString(MAX_JSON_STRING_CHARS);
                    break;
                case 't':
                    expectLiteral("true");
                    break;
                case 'f':
                    expectLiteral("false");
                    break;
                case 'n':
                    throw new IllegalArgumentException(field + " JSON null is forbidden");
                default:
                    parseNumber();
                    break;
            }
        }

        /**
         * Matches an exact JSON literal token ({@code true} or {@code false}).
         *
         * @param literal literal text to match
         */
        private void expectLiteral(String literal) {
            consumeToken();
            if (!text.startsWith(literal, pos)) {
                throw new IllegalArgumentException(field + " invalid JSON literal");
            }
            pos += literal.length();
        }

        /**
         * Parses and validates a JSON string token up to {@code maxChars} decoded UTF-16 units,
         * rejecting unpaired surrogates after escape decoding.
         *
         * @param maxChars inclusive decoded length limit
         * @return decoded string value
         */
        private String parseString(int maxChars) {
            consumeToken();
            pos++; // opening quote
            StringBuilder out = new StringBuilder();
            while (pos < length) {
                char c = text.charAt(pos++);
                if (c == '"') {
                    String decoded = out.toString();
                    validateScalarUnicode(decoded, field, false);
                    return decoded;
                }
                if (c < 0x20) {
                    throw new IllegalArgumentException(field + " unescaped control character in string");
                }
                if (c == '\\') {
                    if (pos >= length) {
                        throw new IllegalArgumentException(field + " unterminated string escape");
                    }
                    char esc = text.charAt(pos++);
                    char decodedChar;
                    switch (esc) {
                        case '"':
                        case '\\':
                        case '/':
                            decodedChar = esc;
                            break;
                        case 'b':
                            decodedChar = '\b';
                            break;
                        case 'f':
                            decodedChar = '\f';
                            break;
                        case 'n':
                            decodedChar = '\n';
                            break;
                        case 'r':
                            decodedChar = '\r';
                            break;
                        case 't':
                            decodedChar = '\t';
                            break;
                        case 'u':
                            decodedChar = parseHex4();
                            break;
                        default:
                            throw new IllegalArgumentException(field + " invalid JSON escape");
                    }
                    appendBounded(out, decodedChar, maxChars);
                } else {
                    appendBounded(out, c, maxChars);
                }
            }
            throw new IllegalArgumentException(field + " unterminated JSON string");
        }

        /**
         * Appends one decoded character while enforcing the configured decoded character bound.
         *
         * @param out accumulator buffer
         * @param c character to append
         * @param maxChars maximum permitted decoded length
         */
        private void appendBounded(StringBuilder out, char c, int maxChars) {
            if (out.length() >= maxChars) {
                throw new IllegalArgumentException(field + " JSON string exceeds maximum length");
            }
            out.append(c);
        }

        /**
         * Parses four hexadecimal digits for a {@code \\uXXXX} escape sequence.
         *
         * @return decoded 16-bit code unit
         */
        private char parseHex4() {
            if (pos + 4 > length) {
                throw new IllegalArgumentException(field + " truncated unicode escape");
            }
            int code = 0;
            for (int i = 0; i < 4; i++) {
                char h = text.charAt(pos++);
                int digit = h <= 0x7f ? Character.digit(h, 16) : -1;
                if (digit < 0) {
                    throw new IllegalArgumentException(field + " invalid hex digit in unicode escape");
                }
                code = (code << 4) | digit;
            }
            return (char) code;
        }

        /**
         * Validates RFC 8259 JSON number grammar without leading zeros or leading plus signs.
         */
        private void parseNumber() {
            consumeToken();
            if (pos < length && text.charAt(pos) == '-') {
                pos++;
            }
            if (pos >= length) {
                throw new IllegalArgumentException(field + " invalid JSON number");
            }
            char first = text.charAt(pos);
            if (first == '0') {
                pos++;
                if (pos < length && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
                    throw new IllegalArgumentException(field + " JSON number must not have leading zero");
                }
            } else if (first >= '1' && first <= '9') {
                pos++;
                while (pos < length && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
                    pos++;
                }
            } else {
                throw new IllegalArgumentException(field + " invalid JSON number");
            }
            if (pos < length && text.charAt(pos) == '.') {
                pos++;
                if (pos >= length || text.charAt(pos) < '0' || text.charAt(pos) > '9') {
                    throw new IllegalArgumentException(field + " invalid fraction in JSON number");
                }
                while (pos < length && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
                    pos++;
                }
            }
            if (pos < length && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
                pos++;
                if (pos < length && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
                    pos++;
                }
                if (pos >= length || text.charAt(pos) < '0' || text.charAt(pos) > '9') {
                    throw new IllegalArgumentException(field + " invalid exponent in JSON number");
                }
                while (pos < length && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
                    pos++;
                }
            }
        }
    }
}
