package io.github.izuloom.korda.mcp.internal;

import java.util.Objects;
import java.util.Set;

/**
 * Shared low-level shape, identifier, UTF-8 byte-budget, and surrogate checks for {@code mcp-core}
 * public value constructors.
 *
 * <p>All methods are stateless, thread-safe, perform no I/O, and emit sanitized messages without
 * echoing caller values, credentials, or payload text.
 */
public final class ValueChecks {
    /** Maximum length in ASCII characters for identifiers, names, versions, cursors, and scopes. */
    public static final int MAX_IDENTIFIER_LENGTH = 128;

    /** Maximum number of unique scope tokens permitted on an identity. */
    public static final int MAX_SCOPES = 64;

    /** Maximum UTF-8 byte length permitted for tool and schema descriptions. */
    public static final int MAX_DESCRIPTION_BYTES = 2048;

    /** Maximum UTF-8 byte length permitted for each tool input or output JSON schema. */
    public static final int MAX_SCHEMA_BYTES = 32_768;

    /** Maximum UTF-8 byte length permitted for tool request arguments JSON. */
    public static final int MAX_ARGUMENTS_BYTES = 65_536;

    /** Maximum UTF-8 byte length permitted for an optional progress message. */
    public static final int MAX_PROGRESS_MESSAGE_BYTES = 256;

    /** Maximum number of content blocks permitted in a single tool result. */
    public static final int MAX_RESULT_BLOCKS = 64;

    /** Maximum combined serialized UTF-8 byte length permitted for a logical tool result. */
    public static final int MAX_RESULT_BYTES = 262_144;

    /** Allowed block content type tags admitted by the core contract. */
    public static final Set<String> ALLOWED_BLOCK_TYPES = Set.of("text", "resource_link");

    /** Allowed sanitized failure codes accepted by {@code McpFailure}. */
    public static final Set<String> ALLOWED_FAILURE_CODES = Set.of(
            "AUTH",
            "DEADLINE",
            "CLOSED",
            "UNAVAILABLE",
            "BAD_CURSOR",
            "PROTOCOL",
            "LIMIT",
            "BAD_SCHEMA",
            "BAD_INPUT",
            "BAD_OUTPUT",
            "VERSION");

    /** Prevents instantiation of this stateless validation utility. */
    private ValueChecks() {
        throw new UnsupportedOperationException("ValueChecks cannot be instantiated");
    }

    /**
     * Validates an opaque ASCII identifier matching {@code [A-Za-z0-9_-]{1,128}}.
     *
     * @param value candidate identifier
     * @param field field name for sanitized diagnostics
     * @return the validated identifier unchanged
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is empty, too long, or contains invalid characters
     */
    public static String requireOpaqueId(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len == 0 || len > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException(field + " length must be between 1 and 128");
        }
        for (int i = 0; i < len; i++) {
            if (!isOpaqueIdChar(value.charAt(i))) {
                throw new IllegalArgumentException(field + " contains an invalid identifier character");
            }
        }
        return value;
    }

    /**
     * Validates a case-sensitive tool name or version token matching {@code [A-Za-z0-9_.-]{1,128}}.
     *
     * @param value candidate tool name or version
     * @param field field name for sanitized diagnostics
     * @return the validated token unchanged
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is empty, too long, or contains invalid characters
     */
    public static String requireToolName(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len == 0 || len > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException(field + " length must be between 1 and 128");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (!isOpaqueIdChar(c) && c != '.') {
                throw new IllegalArgumentException(field + " contains an invalid name character");
            }
        }
        return value;
    }

    /**
     * Validates a case-sensitive scope token matching {@code [A-Za-z0-9:._/-]{1,128}}.
     *
     * @param value candidate scope token
     * @return the validated scope token unchanged
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is empty, too long, or contains invalid characters
     */
    public static String requireScopeToken(String value) {
        Objects.requireNonNull(value, "scope");
        int len = value.length();
        if (len == 0 || len > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException("scope length must be between 1 and 128");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (!isOpaqueIdChar(c) && c != ':' && c != '.' && c != '/') {
                throw new IllegalArgumentException("scope contains an invalid character");
            }
        }
        return value;
    }

    /**
     * Validates that a string contains no unpaired UTF-16 surrogates and fits within the given
     * UTF-8 byte bound without Unicode normalization.
     *
     * @param value candidate string
     * @param field field name for sanitized diagnostics
     * @param maxBytes maximum inclusive UTF-8 byte count
     * @param allowEmpty whether an empty string is allowed
     * @return the validated string unchanged
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if the string is empty when disallowed, contains an unpaired
     *     surrogate, or exceeds {@code maxBytes} UTF-8 bytes
     */
    public static String requireBoundedUtf8(String value, String field, int maxBytes, boolean allowEmpty) {
        Objects.requireNonNull(value, field);
        if (!allowEmpty && value.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be empty");
        }
        requireWellFormedUtf16(value, field);
        if (value.length() > maxBytes || utf8ByteLength(value) > maxBytes) {
            throw new IllegalArgumentException(field + " exceeds UTF-8 byte limit of " + maxBytes);
        }
        return value;
    }

    /**
     * Validates that a string contains no unpaired UTF-16 surrogates and is non-empty.
     *
     * @param value candidate non-empty text
     * @param field field name for sanitized diagnostics
     * @return the validated string unchanged
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is empty or contains an unpaired surrogate
     */
    public static String requireNonEmptyWellFormed(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be empty");
        }
        requireWellFormedUtf16(value, field);
        return value;
    }

    /**
     * Validates an optional sanitized progress message of at most 256 UTF-8 bytes without control
     * characters or unpaired surrogates.
     *
     * @param value candidate progress message
     * @return the validated message unchanged
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if the message contains control characters, unpaired
     *     surrogates, or exceeds 256 UTF-8 bytes
     */
    public static String requireProgressMessage(String value) {
        requireBoundedUtf8(value, "message", MAX_PROGRESS_MESSAGE_BYTES, true);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("message contains an unsanitized control character");
            }
        }
        return value;
    }

    /**
     * Verifies that {@code value} contains no unpaired high or low UTF-16 surrogates.
     *
     * @param value candidate text
     * @param field field name for sanitized diagnostics
     * @throws IllegalArgumentException if an unpaired surrogate is found
     */
    public static void requireWellFormedUtf16(String value, String field) {
        if (hasUnpairedSurrogate(value)) {
            throw new IllegalArgumentException(field + " contains an unpaired surrogate");
        }
    }

    /**
     * Checks whether {@code value} contains any unpaired UTF-16 surrogate code unit.
     *
     * @param value non-null character sequence to inspect
     * @return {@code true} if an unpaired high or low surrogate is present
     */
    public static boolean hasUnpairedSurrogate(String value) {
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    return true;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Computes the exact UTF-8 byte length of a well-formed Java string without allocating a byte array.
     *
     * @param value well-formed non-null string
     * @return exact UTF-8 encoded byte length
     * @throws ArithmeticException if the byte length exceeds the signed integer range
     */
    public static int utf8ByteLength(String value) {
        long bytes = 0;
        for (int i = 0; i < value.length(); ) {
            int scalar = value.codePointAt(i);
            bytes += scalar < 0x80 ? 1 : scalar < 0x800 ? 2 : scalar < 0x10000 ? 3 : 4;
            i += Character.charCount(scalar);
        }
        return Math.toIntExact(bytes);
    }

    /**
     * Tests whether {@code c} belongs to the ASCII identifier alphabet {@code [A-Za-z0-9_-]}.
     *
     * @param c character to inspect
     * @return {@code true} if {@code c} is an ASCII letter, digit, underscore, or hyphen
     */
    private static boolean isOpaqueIdChar(char c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '-';
    }
}
