package io.github.izuloom.korda.harness.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Shared synchronous validation, defensive copying, hashing, and identifier utilities for
 * {@code harness-api} and its {@code usage} subpackage.
 */
public final class Validation {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final int MAX_ID_LENGTH = 128;
    private static final int MAX_CURSOR_BYTES = 512;
    private static final int SHA256_HEX_LENGTH = 64;

    /** Prevents instantiation of this static utility class. */
    private Validation() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Ensures {@code value} is non-null.
     *
     * @param <T> the value type
     * @param value the value to check
     * @param name the parameter name for diagnostics
     * @return the validated non-null value
     * @throws NullPointerException if {@code value} is null
     */
    public static <T> T requireNonNull(T value, String name) {
        return Objects.requireNonNull(value, name + " must not be null");
    }

    /**
     * Validates a case-sensitive domain identifier (1 to 128 ASCII letters, digits, underscore, or hyphen).
     *
     * @param value the identifier string
     * @param name the field name for diagnostics
     * @return the validated identifier
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} does not match the identifier grammar
     */
    public static String requireId(String value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        int len = value.length();
        if (len < 1 || len > MAX_ID_LENGTH) {
            throw new IllegalArgumentException(name + " must be 1..128 ASCII identifier characters");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!ok) {
                throw new IllegalArgumentException(name + " contains invalid identifier character at index " + i);
            }
        }
        return value;
    }

    /**
     * Validates that {@code value} is a well-formed UTF-16 sequence containing no unpaired surrogates.
     *
     * @param value the string to check
     * @param name the field name for diagnostics
     * @return the validated string
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} contains an unpaired surrogate
     */
    public static String requireUtf8(String value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException(name + " contains an unpaired high surrogate");
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(name + " contains an unpaired low surrogate");
            }
        }
        return value;
    }

    /**
     * Validates that {@code value} is non-blank and contains valid Unicode scalar values.
     *
     * @param value the string to check
     * @param name the field name for diagnostics
     * @return the validated string
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is blank or contains unpaired surrogates
     */
    public static String requireNonBlank(String value, String name) {
        requireUtf8(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    /**
     * Validates that {@code value} is non-blank, valid UTF-8, and does not exceed {@code maxBytes} UTF-8 bytes.
     *
     * @param value the string to check
     * @param maxBytes the maximum UTF-8 byte length
     * @param name the field name for diagnostics
     * @return the validated string
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is blank, malformed, or oversized
     */
    public static String requireNonBlankMaxBytes(String value, int maxBytes, String name) {
        requireNonBlank(value, name);
        if (value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException(name + " exceeds maximum UTF-8 byte length " + maxBytes);
        }
        return value;
    }

    /**
     * Validates that {@code value} is valid UTF-8 and does not exceed {@code maxBytes} UTF-8 bytes.
     *
     * @param value the string to check
     * @param maxBytes the maximum UTF-8 byte length
     * @param name the field name for diagnostics
     * @return the validated string
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is malformed or oversized
     */
    public static String requireUtf8MaxBytes(String value, int maxBytes, String name) {
        requireUtf8(value, name);
        if (value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException(name + " exceeds maximum UTF-8 byte length " + maxBytes);
        }
        return value;
    }

    /**
     * Validates an opaque cursor string: either empty or unpadded base64url of at most 512 ASCII bytes.
     *
     * @param value the cursor value
     * @return the validated cursor value
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} exceeds 512 bytes or contains invalid characters
     */
    public static String requireCursor(String value) {
        Objects.requireNonNull(value, "cursor value must not be null");
        if (value.isEmpty()) {
            return value;
        }
        int len = value.length();
        if (len > MAX_CURSOR_BYTES) {
            throw new IllegalArgumentException("cursor value exceeds 512 bytes");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!ok) {
                throw new IllegalArgumentException("cursor value must be unpadded base64url");
            }
        }
        return value;
    }

    /**
     * Validates a lowercase 64-character hexadecimal SHA-256 digest.
     *
     * @param value the digest string
     * @param name the field name for diagnostics
     * @return the validated digest
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is not 64 lowercase hex characters
     */
    public static String requireSha256(String value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value.length() != SHA256_HEX_LENGTH) {
            throw new IllegalArgumentException(name + " must be 64 lowercase hex characters");
        }
        for (int i = 0; i < SHA256_HEX_LENGTH; i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                throw new IllegalArgumentException(name + " must be lowercase hexadecimal SHA-256");
            }
        }
        return value;
    }

    /**
     * Validates an uppercase ASCII error or status code (letters, digits, underscore).
     *
     * @param value the code string
     * @param name the field name for diagnostics
     * @return the validated code
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is not a valid uppercase ASCII code
     */
    public static String requireCode(String value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        int len = value.length();
        if (len < 1 || len > MAX_ID_LENGTH) {
            throw new IllegalArgumentException(name + " must be 1..128 uppercase ASCII code characters");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
            if (!ok) {
                throw new IllegalArgumentException(name + " must contain only A-Z, 0-9, or _");
            }
        }
        return value;
    }

    /**
     * Validates a nonnegative {@code long}.
     *
     * @param value the value to check
     * @param name the field name for diagnostics
     * @return the validated value
     * @throws IllegalArgumentException if {@code value} is negative
     */
    public static long requireNonNegative(long value, String name) {
        if (value < 0L) {
            throw new IllegalArgumentException(name + " must be nonnegative");
        }
        return value;
    }

    /**
     * Validates a positive {@code long}.
     *
     * @param value the value to check
     * @param name the field name for diagnostics
     * @return the validated value
     * @throws IllegalArgumentException if {@code value} is not positive
     */
    public static long requirePositive(long value, String name) {
        if (value <= 0L) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /**
     * Validates a nonnegative {@code int}.
     *
     * @param value the value to check
     * @param name the field name for diagnostics
     * @return the validated value
     * @throws IllegalArgumentException if {@code value} is negative
     */
    public static int requireNonNegative(int value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must be nonnegative");
        }
        return value;
    }

    /**
     * Validates a positive {@code int}.
     *
     * @param value the value to check
     * @param name the field name for diagnostics
     * @return the validated value
     * @throws IllegalArgumentException if {@code value} is not positive
     */
    public static int requirePositive(int value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /**
     * Validates an {@code int} within an inclusive range {@code [min, max]}.
     *
     * @param value the value to check
     * @param min the inclusive minimum
     * @param max the inclusive maximum
     * @param name the field name for diagnostics
     * @return the validated value
     * @throws IllegalArgumentException if {@code value} is outside {@code [min, max]}
     */
    public static int requireRange(int value, int min, int max, String name) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be in [" + min + ", " + max + "]");
        }
        return value;
    }

    /**
     * Validates a finite {@code double}.
     *
     * @param value the value to check
     * @param name the field name for diagnostics
     * @return the validated finite double
     * @throws IllegalArgumentException if {@code value} is NaN or infinite
     */
    public static double requireFinite(double value, String name) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(name + " must be finite");
        }
        return value;
    }

    /**
     * Validates a non-null positive {@link Duration}.
     *
     * @param value the duration to check
     * @param name the field name for diagnostics
     * @return the validated duration
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is zero or negative
     */
    public static Duration requirePositiveDuration(Duration value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /**
     * Validates a non-null nonnegative {@link Duration}.
     *
     * @param value the duration to check
     * @param name the field name for diagnostics
     * @return the validated duration
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is negative
     */
    public static Duration requireNonNegativeDuration(Duration value, String name) {
        Objects.requireNonNull(value, name + " must not be null");
        if (value.isNegative()) {
            throw new IllegalArgumentException(name + " must be nonnegative");
        }
        return value;
    }

    /**
     * Returns an unmodifiable snapshot copy of {@code list}, rejecting null list or null elements.
     *
     * @param <T> the element type
     * @param list the input list
     * @param name the field name for diagnostics
     * @return an immutable copy of {@code list}
     * @throws NullPointerException if {@code list} or any element is null
     */
    public static <T> List<T> copyList(List<T> list, String name) {
        Objects.requireNonNull(list, name + " must not be null");
        return List.copyOf(list);
    }

    /**
     * Returns an unmodifiable snapshot copy of {@code set}, rejecting null set or null elements.
     *
     * @param <T> the element type
     * @param set the input set
     * @param name the field name for diagnostics
     * @return an immutable copy of {@code set}
     * @throws NullPointerException if {@code set} or any element is null
     */
    public static <T> Set<T> copySet(Set<T> set, String name) {
        Objects.requireNonNull(set, name + " must not be null");
        return Set.copyOf(set);
    }

    /**
     * Returns an unmodifiable snapshot copy of {@code map}, rejecting null map, keys, or values.
     *
     * @param <K> the key type
     * @param <V> the value type
     * @param map the input map
     * @param name the field name for diagnostics
     * @return an immutable copy of {@code map}
     * @throws NullPointerException if {@code map} or any key or value is null
     */
    public static <K, V> Map<K, V> copyMap(Map<K, V> map, String name) {
        Objects.requireNonNull(map, name + " must not be null");
        return Map.copyOf(map);
    }

    /**
     * Returns an unmodifiable insertion-order snapshot copy of {@code map}, rejecting null map, keys, or values.
     *
     * @param <K> the key type
     * @param <V> the value type
     * @param map the input map
     * @param name the field name for diagnostics
     * @return an unmodifiable ordered copy of {@code map}
     * @throws NullPointerException if {@code map} or any key or value is null
     */
    public static <K, V> Map<K, V> copyOrderedMap(Map<K, V> map, String name) {
        Objects.requireNonNull(map, name + " must not be null");
        Map<K, V> copy = new LinkedHashMap<>();
        for (Map.Entry<K, V> entry : map.entrySet()) {
            K k = Objects.requireNonNull(entry.getKey(), name + " key must not be null");
            V v = Objects.requireNonNull(entry.getValue(), name + " value must not be null");
            copy.put(k, v);
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Returns a deep unmodifiable copy of a nested string-keyed map, validating non-blank keys.
     *
     * @param <V> the inner value type
     * @param map the outer map
     * @param name the field name for diagnostics
     * @return a deep unmodifiable copy
     * @throws NullPointerException if any map, key, or value is null
     * @throws IllegalArgumentException if any key is blank or malformed
     */
    public static <V> Map<String, Map<String, V>> copyNestedStringMap(Map<String, Map<String, V>> map, String name) {
        Objects.requireNonNull(map, name + " must not be null");
        Map<String, Map<String, V>> outer = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, V>> e : map.entrySet()) {
            String k1 = requireNonBlank(e.getKey(), name + " outer key");
            Map<String, V> innerIn = Objects.requireNonNull(e.getValue(), name + " inner map must not be null");
            Map<String, V> inner = new LinkedHashMap<>();
            for (Map.Entry<String, V> ie : innerIn.entrySet()) {
                String k2 = requireNonBlank(ie.getKey(), name + " inner key");
                V v = Objects.requireNonNull(ie.getValue(), name + " inner value must not be null");
                inner.put(k2, v);
            }
            outer.put(k1, Collections.unmodifiableMap(inner));
        }
        return Collections.unmodifiableMap(outer);
    }

    /**
     * Validates a non-null {@link Optional}.
     *
     * @param <T> the optional element type
     * @param opt the optional reference
     * @param name the field name for diagnostics
     * @return the validated optional
     * @throws NullPointerException if {@code opt} is null
     */
    public static <T> Optional<T> requireOptional(Optional<T> opt, String name) {
        return Objects.requireNonNull(opt, name + " must not be null");
    }

    /**
     * Validates a non-null {@link OptionalLong}.
     *
     * @param opt the optional long reference
     * @param name the field name for diagnostics
     * @return the validated optional long
     * @throws NullPointerException if {@code opt} is null
     */
    public static OptionalLong requireOptionalLong(OptionalLong opt, String name) {
        return Objects.requireNonNull(opt, name + " must not be null");
    }

    /**
     * Validates a non-null {@link OptionalInt}.
     *
     * @param opt the optional int reference
     * @param name the field name for diagnostics
     * @return the validated optional int
     * @throws NullPointerException if {@code opt} is null
     */
    public static OptionalInt requireOptionalInt(OptionalInt opt, String name) {
        return Objects.requireNonNull(opt, name + " must not be null");
    }

    /**
     * Validates a non-null {@link OptionalDouble}.
     *
     * @param opt the optional double reference
     * @param name the field name for diagnostics
     * @return the validated optional double
     * @throws NullPointerException if {@code opt} is null
     */
    public static OptionalDouble requireOptionalDouble(OptionalDouble opt, String name) {
        return Objects.requireNonNull(opt, name + " must not be null");
    }

    /**
     * Computes the lowercase hexadecimal SHA-256 digest of {@code bytes}.
     *
     * @param bytes the input byte array
     * @return the 64-character lowercase hex SHA-256 digest
     * @throws NullPointerException if {@code bytes} is null
     */
    public static String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes must not be null");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Computes the lowercase hexadecimal SHA-256 digest of the UTF-8 encoding of {@code text}.
     *
     * @param text the input text
     * @return the 64-character lowercase hex SHA-256 digest
     * @throws NullPointerException if {@code text} is null
     */
    public static String sha256Hex(String text) {
        Objects.requireNonNull(text, "text must not be null");
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Formats a UTC {@link Instant} with exactly nine fractional digits as required by the HNS-01 codec.
     *
     * @param instant the instant to format
     * @return ISO-8601 UTC string with 9 fractional second digits
     * @throws NullPointerException if {@code instant} is null
     */
    public static String formatInstant9(Instant instant) {
        Objects.requireNonNull(instant, "instant must not be null");
        String iso = instant.toString();
        int z = iso.length() - 1;
        int dot = iso.indexOf('.');
        if (dot < 0) {
            return iso.substring(0, z) + ".000000000Z";
        }
        int fracLen = z - dot - 1;
        if (fracLen == 9) {
            return iso;
        }
        StringBuilder sb = new StringBuilder(iso.substring(0, z));
        for (int i = fracLen; i < 9; i++) {
            sb.append('0');
        }
        sb.append('Z');
        return sb.toString();
    }

    /**
     * Generates a random 128-bit opaque ASCII identifier safe for domain ID records.
     *
     * @return a 32-character lowercase hexadecimal identifier
     */
    public static String randomId128() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    /**
     * Generates a random 192-bit unpadded base64url token suitable for opaque cursors.
     *
     * @return a 32-character unpadded base64url token
     */
    public static String randomToken192() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return BASE64_URL.encodeToString(bytes);
    }

    /**
     * Validates a string map whose keys and values must both be valid UTF-8 strings.
     *
     * @param map the input map
     * @param name the field name for diagnostics
     * @return an immutable copy of the validated map
     * @throws NullPointerException if {@code map} or any key/value is null
     * @throws IllegalArgumentException if any key is blank or any string contains unpaired surrogates
     */
    public static Map<String, String> copyStringMap(Map<String, String> map, String name) {
        Objects.requireNonNull(map, name + " must not be null");
        Map<String, String> copy = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : map.entrySet()) {
            String k = requireNonBlank(e.getKey(), name + " key");
            String v = requireUtf8(e.getValue(), name + " value");
            copy.put(k, v);
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Validates a string-to-nonnegative-long map (e.g., ceilings or resources).
     *
     * @param map the input map
     * @param name the field name for diagnostics
     * @return an immutable copy of the validated map
     * @throws NullPointerException if {@code map} or any key/value is null
     * @throws IllegalArgumentException if any key is blank or any value is negative
     */
    public static Map<String, Long> copyNonNegativeLongMap(Map<String, Long> map, String name) {
        Objects.requireNonNull(map, name + " must not be null");
        Map<String, Long> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Long> e : map.entrySet()) {
            String k = requireNonBlank(e.getKey(), name + " key");
            Long v = Objects.requireNonNull(e.getValue(), name + " value must not be null");
            requireNonNegative(v, name + " value");
            copy.put(k, v);
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Counts Unicode scalar values (code points) in {@code text}.
     *
     * @param text the validated string
     * @return the number of Unicode scalar values
     * @throws NullPointerException if {@code text} is null
     */
    public static int scalarCount(String text) {
        Objects.requireNonNull(text, "text must not be null");
        return text.codePointCount(0, text.length());
    }

    /**
     * Truncates a validated UTF-8 string to at most {@code maxBytes} bytes without splitting a Unicode scalar value.
     *
     * @param text the input string
     * @param maxBytes the maximum UTF-8 byte length
     * @return the prefix fitting within {@code maxBytes} UTF-8 bytes
     * @throws NullPointerException if {@code text} is null
     * @throws IllegalArgumentException if {@code maxBytes} is negative
     */
    public static String truncateUtf8OnScalarBoundary(String text, int maxBytes) {
        requireUtf8(text, "text");
        requireNonNegative(maxBytes, "maxBytes");
        if (text.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        int bytes = 0;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int cpBytes = cp <= 0x7F ? 1 : (cp <= 0x7FF ? 2 : (cp <= 0xFFFF ? 3 : 4));
            if (bytes + cpBytes > maxBytes) {
                break;
            }
            sb.appendCodePoint(cp);
            bytes += cpBytes;
            i += Character.charCount(cp);
        }
        return sb.toString();
    }
}
