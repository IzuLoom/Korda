package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.Bound;
import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.Problem;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.FileRef;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Shared validation rules for execution-api identifiers, opaque tokens, digests, timestamps,
 * durations, resource bounds, media types, problem codes, and defensive collection copies.
 */
public final class Validation {
    /** Minimum default duration in whole milliseconds (1 ms). */
    public static final long MIN_DURATION_MILLIS = 1L;

    /** Maximum default duration in whole milliseconds (24 hours). */
    public static final long MAX_DURATION_MILLIS = 86_400_000L;

    /** Maximum cancellation or drain grace duration in whole milliseconds (30 seconds). */
    public static final long MAX_GRACE_MILLIS = 30_000L;

    /** Maximum retry hint or defer delay in whole milliseconds (60 seconds). */
    public static final long MAX_RETRY_AFTER_MILLIS = 60_000L;

    /** Minimum defer delay in whole milliseconds (1 second). */
    public static final long MIN_DEFER_MILLIS = 1_000L;

    /** Maximum length of ASCII domain identifiers. */
    public static final int MAX_ID_LENGTH = 128;

    /** Maximum UTF-8 byte length of opaque tokens (subject, scope, idempotencyKey, etc.). */
    public static final int MAX_OPAQUE_UTF8_BYTES = 256;

    /** Maximum number of scopes in a CallContext. */
    public static final int MAX_SCOPES = 256;

    /** Maximum length of a base64url cursor or continuation token. */
    public static final int MAX_CURSOR_LENGTH = 512;

    /** Maximum UTF-8 bytes for a Problem message. */
    public static final int MAX_PROBLEM_MESSAGE_BYTES = 512;

    /** Maximum entries in a Problem details map. */
    public static final int MAX_PROBLEM_DETAILS = 16;

    /** Maximum UTF-8 bytes for a Problem details key. */
    public static final int MAX_PROBLEM_DETAIL_KEY_BYTES = 64;

    /** Maximum UTF-8 bytes for a Problem details value. */
    public static final int MAX_PROBLEM_DETAIL_VALUE_BYTES = 256;

    /** Maximum command arguments count. */
    public static final int MAX_ARGV_COUNT = 1024;

    /** Maximum combined UTF-8 bytes across all command arguments (128 KiB). */
    public static final int MAX_ARGV_TOTAL_BYTES = 131_072;

    /** Maximum environment reference entries. */
    public static final int MAX_ENV_ENTRIES = 128;

    /** Maximum input file bindings per ExecutionSpec. */
    public static final int MAX_INPUTS = 4096;

    /** Maximum artifact specifications per ExecutionSpec. */
    public static final int MAX_ARTIFACTS = 256;

    /** Maximum encoded ExecutionSpec size in bytes (1 MiB). */
    public static final int MAX_ENCODED_SPEC_BYTES = 1_048_576;

    /** Maximum per-channel output retention in bytes (1 GiB). */
    public static final long MAX_OUTPUT_BYTES = 1_073_741_824L;

    /** Maximum artifact or transfer size in bytes (1 TiB). */
    public static final long MAX_OBJECT_BYTES = 1_099_511_627_776L;

    /** Fixed multipart transfer part size in bytes (4 MiB). */
    public static final int TRANSFER_PART_SIZE = 4_194_304;

    /** Maximum input or output chunk size in bytes (64 KiB). */
    public static final int MAX_CHUNK_BYTES = 65_536;

    /** Maximum queue capacity permitted in HostServices. */
    public static final int MAX_QUEUE_LIMIT = 4096;

    /** Maximum active execution slots permitted in HostServices. */
    public static final int MAX_SLOTS = 256;

    /** Maximum page size for journal pending, outbox, and events reads. */
    public static final int MAX_PAGE_LIMIT = 256;

    /** Lowercase SHA-256 hex digest of an empty byte array. */
    public static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    /** The nine canonical resource metric names required across observations and missing sets. */
    public static final Set<String> RESOURCE_METRICS = Set.of(
            "cpuTimeNanos",
            "rssBytes",
            "peakBytes",
            "ioRead",
            "ioWrite",
            "networkIn",
            "networkOut",
            "gpuTimeNanos",
            "vramBytes");

    /** The six monotonic counter metrics in {@link #RESOURCE_METRICS}. */
    public static final Set<String> COUNTER_METRICS = Set.of(
            "cpuTimeNanos",
            "ioRead",
            "ioWrite",
            "networkIn",
            "networkOut",
            "gpuTimeNanos");

    /** All thirty recognized v1 execution-api error codes. */
    public static final Set<String> RECOGNIZED_PROBLEM_CODES = Set.of(
            "ACCESS_DENIED",
            "INVALID_SPEC",
            "STALE_WORKSPACE",
            "APPROVAL_EXPIRED",
            "POLICY_CHANGED",
            "IDEMPOTENCY_CONFLICT",
            "ISOLATION_UNAVAILABLE",
            "LIMIT_UNENFORCEABLE",
            "BUSY",
            "UNAVAILABLE",
            "UNKNOWN",
            "INPUT_UNKNOWN",
            "CLEANUP_PENDING",
            "CURSOR_EXPIRED",
            "OUTPUT_GAP",
            "INPUT_GAP",
            "OUTPUT_LIMIT",
            "OUTPUT_INCOMPLETE",
            "START_FAILED",
            "ARTIFACT_MISSING",
            "INTEGRITY_FAILURE",
            "TRANSFER_EXPIRED",
            "CANCELLED",
            "DEADLINE_EXCEEDED",
            "CLOSED",
            "POLICY_REJECTED",
            "ARGUMENTS_UNREPRESENTABLE",
            "UNSUPPORTED",
            "STALE_DECISION",
            "NOT_FOUND");

    /** Prevents instantiation of this stateless validation utility. */
    private Validation() {}

    /**
     * Validates an ASCII domain identifier ({@code [A-Za-z0-9_-]{1,128}}).
     *
     * @param value candidate identifier
     * @param field logical field name for diagnostics
     * @return the validated identifier
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} violates identifier length or grammar
     */
    public static String requireId(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len < 1 || len > MAX_ID_LENGTH) {
            throw new IllegalArgumentException(field + " length must be 1..128");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (!isIdChar(c)) {
                throw new IllegalArgumentException(field + " contains invalid character");
            }
        }
        return value;
    }

    /**
     * Checks whether {@code c} is an ASCII letter, digit, underscore, or hyphen.
     *
     * @param c character to check
     * @return {@code true} if allowed in identifiers and base64url tokens
     */
    private static boolean isIdChar(char c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '-';
    }

    /**
     * Validates an uppercase problem or reason code matching {@code [A-Z][A-Z0-9_]{0,63}}.
     *
     * @param value candidate code
     * @param field logical field name
     * @return the validated code
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} does not match the uppercase code grammar
     */
    public static String requireProblemCode(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len < 1 || len > 64) {
            throw new IllegalArgumentException(field + " length must be 1..64");
        }
        char first = value.charAt(0);
        if (first < 'A' || first > 'Z') {
            throw new IllegalArgumentException(field + " must start with uppercase ASCII letter");
        }
        for (int i = 1; i < len; i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
            if (!ok) {
                throw new IllegalArgumentException(field + " contains invalid code character");
            }
        }
        return value;
    }

    /**
     * Validates an unpadded base64url cursor token ({@code [A-Za-z0-9_-]{minLen..512}}).
     *
     * @param value candidate token
     * @param field logical field name
     * @param allowEmpty whether the empty string is accepted
     * @return the validated token
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if length or alphabet is invalid
     */
    public static String requireBase64Url(String value, String field, boolean allowEmpty) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if ((!allowEmpty && len == 0) || len > MAX_CURSOR_LENGTH) {
            throw new IllegalArgumentException(field + " length out of bounds");
        }
        for (int i = 0; i < len; i++) {
            if (!isIdChar(value.charAt(i))) {
                throw new IllegalArgumentException(field + " must be unpadded base64url");
            }
        }
        return value;
    }

    /**
     * Validates a 64-character lowercase hexadecimal SHA-256 digest.
     *
     * @param value candidate hex string
     * @param field logical field name
     * @return the validated lowercase hex string
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if length is not 64 or any character is not lowercase hex
     */
    public static String requireHex64(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.length() != 64) {
            throw new IllegalArgumentException(field + " must be 64 lowercase hex digits");
        }
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!ok) {
                throw new IllegalArgumentException(field + " must be lowercase hex");
            }
        }
        return value;
    }

    /**
     * Validates a nonempty opaque UTF-8 token up to 256 UTF-8 bytes without control characters or
     * unpaired surrogates.
     *
     * @param value candidate token
     * @param field logical field name
     * @return the validated token
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if empty, too long, or containing controls or invalid scalars
     */
    public static String requireOpaqueToken(String value, String field) {
        return requireBoundedText(value, field, 1, MAX_OPAQUE_UTF8_BYTES);
    }

    /**
     * Validates a strict UTF-8 string without control characters or unpaired surrogates within the
     * specified UTF-8 byte length bounds.
     *
     * @param value candidate string
     * @param field logical field name
     * @param minBytes minimum UTF-8 byte length
     * @param maxBytes maximum UTF-8 byte length
     * @return the validated string
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if bounds, scalars, or control-character rules fail
     */
    public static String requireBoundedText(String value, String field, int minBytes, int maxBytes) {
        Objects.requireNonNull(value, field);
        checkValidScalarsNoControls(value, field);
        byte[] utf8 = encodeStrictUtf8(value, field);
        if (utf8.length < minBytes || utf8.length > maxBytes) {
            throw new IllegalArgumentException(
                    field + " UTF-8 length must be " + minBytes + ".." + maxBytes);
        }
        return value;
    }

    /**
     * Validates a command argument string as strict UTF-8 without embedded NUL or unpaired surrogates
     * and returns its exact UTF-8 byte length.
     *
     * @param value candidate argument string (may be empty)
     * @param field logical field name
     * @return UTF-8 byte length of {@code value}
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} contains NUL or malformed UTF-16 surrogates
     */
    public static int validateArgString(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        for (int i = 0; i < len; ) {
            char c = value.charAt(i);
            if (c == '\u0000') {
                throw new IllegalArgumentException(field + " must not contain embedded NUL");
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException(field + " contains unpaired high surrogate");
                }
                i += 2;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(field + " contains unpaired low surrogate");
            } else {
                i += 1;
            }
        }
        return encodeStrictUtf8(value, field).length;
    }

    /**
     * Validates that every UTF-16 code unit forms a valid Unicode scalar value and that no control
     * characters occur.
     *
     * @param value string to inspect
     * @param field logical field name
     * @throws IllegalArgumentException if an unpaired surrogate or control character is present
     */
    public static void checkValidScalarsNoControls(String value, String field) {
        int len = value.length();
        for (int i = 0; i < len; ) {
            char c = value.charAt(i);
            int cp;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException(field + " contains unpaired high surrogate");
                }
                cp = Character.toCodePoint(c, value.charAt(i + 1));
                i += 2;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(field + " contains unpaired low surrogate");
            } else {
                cp = c;
                i += 1;
            }
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.CONTROL) {
                throw new IllegalArgumentException(field + " contains control character");
            }
        }
    }

    /**
     * Encodes {@code value} as strict UTF-8 using a reporting encoder.
     *
     * @param value string to encode
     * @param field logical field name
     * @return exact UTF-8 byte sequence
     * @throws IllegalArgumentException if encoding reports malformed or unmappable input
     */
    public static byte[] encodeStrictUtf8(String value, String field) {
        CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            ByteBuffer encoded = encoder.encode(CharBuffer.wrap(value));
            byte[] out = new byte[encoded.remaining()];
            encoded.get(out);
            return out;
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException(field + " is not valid UTF-8");
        }
    }

    /**
     * Decodes {@code bytes} as strict UTF-8 using a reporting decoder.
     *
     * @param bytes UTF-8 byte sequence
     * @param field logical field name
     * @return decoded string
     * @throws IllegalArgumentException if decoding reports malformed or unmappable input
     */
    public static String decodeStrictUtf8(byte[] bytes, String field) {
        Objects.requireNonNull(bytes, field);
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException(field + " contains malformed UTF-8");
        }
    }

    /**
     * Validates that a UTC instant has whole millisecond precision and fits in signed 64-bit epoch
     * milliseconds.
     *
     * @param instant candidate timestamp
     * @param field logical field name
     * @return the validated instant
     * @throws NullPointerException if {@code instant} is null
     * @throws IllegalArgumentException if sub-millisecond precision or epoch-milli overflow occurs
     */
    public static Instant requireWholeMillis(Instant instant, String field) {
        Objects.requireNonNull(instant, field);
        if (instant.getNano() % 1_000_000 != 0) {
            throw new IllegalArgumentException(field + " must have whole millisecond precision");
        }
        try {
            instant.toEpochMilli();
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException(field + " overflows signed 64-bit epoch milliseconds");
        }
        return instant;
    }

    /**
     * Validates a whole-millisecond duration within inclusive {@code [minMillis, maxMillis]}.
     *
     * @param duration candidate duration
     * @param field logical field name
     * @param minMillis inclusive lower bound in milliseconds
     * @param maxMillis inclusive upper bound in milliseconds
     * @return the validated duration
     * @throws NullPointerException if {@code duration} is null
     * @throws IllegalArgumentException if negative, sub-millisecond, or outside bounds
     */
    public static Duration requireDuration(
            Duration duration, String field, long minMillis, long maxMillis) {
        Objects.requireNonNull(duration, field);
        if (duration.isNegative()) {
            throw new IllegalArgumentException(field + " must not be negative");
        }
        if (duration.toNanosPart() % 1_000_000 != 0) {
            throw new IllegalArgumentException(field + " must have whole millisecond precision");
        }
        if (duration.getSeconds() > (maxMillis / 1_000L) + 1L) {
            throw new IllegalArgumentException(field + " exceeds maximum allowed duration");
        }
        long millis;
        try {
            millis = duration.toMillis();
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException(field + " overflows milliseconds");
        }
        if (millis < minMillis || millis > maxMillis) {
            throw new IllegalArgumentException(
                    field + " must be between " + minMillis + " and " + maxMillis + " ms");
        }
        return duration;
    }

    /**
     * Validates and defensively copies a set of up to 256 opaque scope tokens.
     *
     * @param scopes candidate scope set (may be empty)
     * @return unmodifiable defensive copy preserving iteration order
     * @throws NullPointerException if {@code scopes} or any element is null
     * @throws IllegalArgumentException if more than 256 scopes or any malformed scope is present
     */
    public static Set<String> validateAndCopyScopes(Set<String> scopes) {
        Objects.requireNonNull(scopes, "scopes");
        Set<String> copy = new LinkedHashSet<>(scopes.size());
        for (String scope : scopes) {
            copy.add(requireOpaqueToken(scope, "scope"));
        }
        if (copy.size() > MAX_SCOPES) {
            throw new IllegalArgumentException("scopes count exceeds 256");
        }
        return Collections.unmodifiableSet(copy);
    }

    /**
     * Validates and defensively copies a Problem details map (at most 16 entries, keys 1..64 UTF-8
     * bytes, values 1..256 UTF-8 bytes, no controls).
     *
     * @param details candidate details map
     * @return unmodifiable defensive copy
     * @throws NullPointerException if {@code details} or any key or value is null
     * @throws IllegalArgumentException if size or entry bounds fail
     */
    public static Map<String, String> validateAndCopyProblemDetails(Map<String, String> details) {
        Objects.requireNonNull(details, "details");
        Map<String, String> copy = new LinkedHashMap<>(details.size());
        for (Map.Entry<String, String> entry : details.entrySet()) {
            Objects.requireNonNull(entry, "details entry");
            String k = requireBoundedText(entry.getKey(), "details key", 1, MAX_PROBLEM_DETAIL_KEY_BYTES);
            String v = requireBoundedText(entry.getValue(), "details value", 1, MAX_PROBLEM_DETAIL_VALUE_BYTES);
            if (copy.put(k, v) != null) {
                throw new IllegalArgumentException("duplicate details key");
            }
        }
        if (copy.size() > MAX_PROBLEM_DETAILS) {
            throw new IllegalArgumentException("details count exceeds 16");
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Validates and defensively copies command argument tokens (at most 1024 arguments and 128 KiB
     * combined UTF-8 bytes, no NUL or unpaired surrogates).
     *
     * @param argv candidate argument list
     * @return unmodifiable defensive copy preserving order
     * @throws NullPointerException if {@code argv} or any element is null
     * @throws IllegalArgumentException if limits or string rules fail
     */
    public static List<String> validateAndCopyArgv(List<String> argv) {
        Objects.requireNonNull(argv, "argv");
        List<String> copy = new ArrayList<>(argv.size());
        int totalBytes = 0;
        for (String arg : argv) {
            Objects.requireNonNull(arg, "argv element");
            if (copy.size() >= MAX_ARGV_COUNT) {
                throw new IllegalArgumentException("argv count exceeds 1024");
            }
            int len = validateArgString(arg, "argv element");
            totalBytes += len;
            if (totalBytes > MAX_ARGV_TOTAL_BYTES) {
                throw new IllegalArgumentException("argv combined UTF-8 length exceeds 131072");
            }
            copy.add(arg);
        }
        return List.copyOf(copy);
    }

    /**
     * Validates and defensively copies versioned environment references (at most 128 entries, valid
     * non-aliasing environment variable names without {@code '='} or controls, opaque versioned
     * reference values).
     *
     * @param environmentRefs candidate environment reference map
     * @return unmodifiable defensive copy
     * @throws NullPointerException if {@code environmentRefs} or any key or value is null
     * @throws IllegalArgumentException if size, syntax, or case-insensitive alias checks fail
     */
    public static Map<String, String> validateAndCopyEnvironmentRefs(Map<String, String> environmentRefs) {
        Objects.requireNonNull(environmentRefs, "environmentRefs");
        Map<String, String> copy = new LinkedHashMap<>(environmentRefs.size());
        Set<String> foldedNames = new HashSet<>(environmentRefs.size());
        for (Map.Entry<String, String> entry : environmentRefs.entrySet()) {
            Objects.requireNonNull(entry, "environmentRefs entry");
            String key = requireOpaqueToken(entry.getKey(), "environment key");
            if (key.indexOf('=') >= 0) {
                throw new IllegalArgumentException("environment key must not contain '='");
            }
            String folded = key.toUpperCase(Locale.ROOT);
            if (!foldedNames.add(folded)) {
                throw new IllegalArgumentException("aliasing environment key detected");
            }
            String ref = requireOpaqueToken(entry.getValue(), "environment ref");
            copy.put(key, ref);
            if (copy.size() > MAX_ENV_ENTRIES) {
                throw new IllegalArgumentException("environmentRefs count exceeds 128");
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Validates a lowercase ASCII {@code type/subtype} media type without parameters.
     *
     * @param mediaType candidate media type
     * @return validated media type
     * @throws NullPointerException if {@code mediaType} is null
     * @throws IllegalArgumentException if syntax is invalid or parameters/uppercase are present
     */
    public static String requireMediaType(String mediaType) {
        Objects.requireNonNull(mediaType, "mediaType");
        int slash = mediaType.indexOf('/');
        if (slash <= 0 || slash != mediaType.lastIndexOf('/') || slash == mediaType.length() - 1) {
            throw new IllegalArgumentException("mediaType must be lowercase type/subtype");
        }
        String type = mediaType.substring(0, slash);
        String subtype = mediaType.substring(slash + 1);
        requireMediaTypeToken(type, "mediaType type");
        requireMediaTypeToken(subtype, "mediaType subtype");
        return mediaType;
    }

    /**
     * Validates one lowercase RFC 6838 media-type token of 1..64 characters.
     *
     * @param token candidate type or subtype token
     * @param field logical field name
     * @throws IllegalArgumentException if length or allowed character set fails
     */
    private static void requireMediaTypeToken(String token, String field) {
        int len = token.length();
        if (len < 1 || len > 64) {
            throw new IllegalArgumentException(field + " length must be 1..64");
        }
        char first = token.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= '0' && first <= '9'))) {
            throw new IllegalArgumentException(field + " must start with lowercase alphanumeric");
        }
        for (int i = 1; i < len; i++) {
            char c = token.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '!' || c == '#' || c == '$' || c == '&'
                    || c == '^' || c == '_' || c == '.' || c == '+' || c == '-';
            if (!ok) {
                throw new IllegalArgumentException(field + " contains disallowed character");
            }
        }
    }

    /**
     * Validates a positive decimal integer string without leading zeroes and returns its parsed value.
     *
     * @param value candidate integer string
     * @param field logical field name
     * @return strictly positive parsed {@code long}
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if syntax is invalid, zero, negative, or overflows {@code long}
     */
    public static long requirePositiveDecimalLong(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len == 0 || len > 19) {
            throw new IllegalArgumentException(field + " must be a positive decimal integer");
        }
        char first = value.charAt(0);
        if (first < '1' || first > '9') {
            throw new IllegalArgumentException(field + " must be positive without leading zeroes");
        }
        for (int i = 1; i < len; i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException(field + " must contain only ASCII digits");
            }
        }
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0L) {
                throw new IllegalArgumentException(field + " must be positive");
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(field + " overflows signed 64-bit integer");
        }
    }

    /**
     * Checks whether {@code value} is a canonical nonnegative decimal integer string parseable as a
     * nonnegative {@code long}.
     *
     * @param value candidate decimal string
     * @return {@code true} if {@code "0"} or a positive decimal {@code long} without leading zeroes
     */
    public static boolean isNonNegativeDecimalLong(String value) {
        if (value == null || value.isEmpty() || value.length() > 19) {
            return false;
        }
        if ("0".equals(value)) {
            return true;
        }
        char first = value.charAt(0);
        if (first < '1' || first > '9') {
            return false;
        }
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        try {
            return Long.parseLong(value) >= 0L;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    /**
     * Validates a CPU quota bound of the form {@code <quota>/<period>} where both are positive
     * decimal integers without leading zeroes and {@code period} is within {@code 1000..1000000} us.
     *
     * @param bound candidate CPU bound
     * @throws IllegalArgumentException if grammar or period range fails
     */
    public static void validateCpuQuota(Bound bound) {
        String v = bound.value();
        int slash = v.indexOf('/');
        if (slash <= 0 || slash != v.lastIndexOf('/') || slash == v.length() - 1) {
            throw new IllegalArgumentException("cpuQuota must be <quota>/<period>");
        }
        requirePositiveDecimalLong(v.substring(0, slash), "cpuQuota quota");
        long period = requirePositiveDecimalLong(v.substring(slash + 1), "cpuQuota period");
        if (period < 1_000L || period > 1_000_000L) {
            throw new IllegalArgumentException("cpuQuota period must be 1000..1000000 us");
        }
    }

    /**
     * Validates a network policy bound: either {@code "deny"} or {@code "profile/<64-hex>"}.
     *
     * @param bound candidate network bound
     * @throws IllegalArgumentException if value is neither {@code deny} nor an immutable profile digest
     */
    public static void validateNetworkPolicy(Bound bound) {
        String v = bound.value();
        if ("deny".equals(v)) {
            return;
        }
        if (!v.startsWith("profile/")) {
            throw new IllegalArgumentException("networkPolicy must be deny or profile/<sha256>");
        }
        requireHex64(v.substring("profile/".length()), "networkPolicy profile digest");
    }

    /**
     * Computes a case-folded logical destination key for detecting colliding file bindings within a
     * workspace.
     *
     * @param file validated file reference
     * @return canonical case-folded destination key string
     */
    public static String logicalDestinationKey(FileRef file) {
        StringBuilder sb = new StringBuilder();
        sb.append(file.area().name());
        for (String seg : file.segments()) {
            sb.append('\u0000').append(seg.toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }

    /**
     * Sanitizes a {@link Problem} for exposure through {@code ExecutionException}, enforcing the
     * recognized v1 code set, retryability restrictions, code-only message, and detail key allowlist.
     *
     * @param problem caller- or provider-supplied problem
     * @return sanitized immutable {@link Problem}
     * @throws NullPointerException if {@code problem} is null
     */
    public static Problem sanitizeForException(Problem problem) {
        Objects.requireNonNull(problem, "problem");
        String code = RECOGNIZED_PROBLEM_CODES.contains(problem.code()) ? problem.code() : "UNKNOWN";
        boolean retryable = problem.retryable() && ("BUSY".equals(code) || "UNAVAILABLE".equals(code));
        Optional<Duration> retryAfter = retryable ? problem.retryAfter() : Optional.empty();
        Map<String, String> safeDetails = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : problem.details().entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if ("channel".equals(k)) {
                if ("STDOUT".equals(v) || "STDERR".equals(v)) {
                    safeDetails.put(k, v);
                }
            } else if ("limit".equals(k) || "offset".equals(k)) {
                if (isNonNegativeDecimalLong(v)) {
                    safeDetails.put(k, v);
                }
            }
        }
        return new Problem(
                code,
                code,
                retryable,
                retryAfter,
                problem.traceId(),
                safeDetails.isEmpty() ? Map.of() : Collections.unmodifiableMap(safeDetails));
    }

    /**
     * Validates and defensively copies a two-channel {@code Map<Channel, T>} requiring both
     * {@link Channel#STDOUT} and {@link Channel#STDERR}.
     *
     * @param <T> channel value type
     * @param output candidate channel map
     * @param field logical field name
     * @return unmodifiable copy containing both channels
     * @throws NullPointerException if map, any key, or any value is null
     * @throws IllegalArgumentException if either {@link Channel#STDOUT} or {@link Channel#STDERR} is missing
     */
    public static <T> Map<Channel, T> validateAndCopyChannelMap(Map<Channel, T> output, String field) {
        Objects.requireNonNull(output, field);
        EnumMap<Channel, T> copy = new EnumMap<>(Channel.class);
        for (Map.Entry<Channel, T> entry : output.entrySet()) {
            Objects.requireNonNull(entry, field + " entry");
            Channel ch = Objects.requireNonNull(entry.getKey(), field + " key");
            T val = Objects.requireNonNull(entry.getValue(), field + " value");
            copy.put(ch, val);
        }
        if (!copy.containsKey(Channel.STDOUT) || !copy.containsKey(Channel.STDERR)) {
            throw new IllegalArgumentException(field + " must include both STDOUT and STDERR");
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Validates that a {@link FileRef} points to a file inside {@link Area#ARTIFACTS} (non-empty
     * segments).
     *
     * @param ref candidate artifact source reference
     * @throws NullPointerException if {@code ref} is null
     * @throws IllegalArgumentException if area is not {@link Area#ARTIFACTS} or segments are empty
     */
    public static void requireArtifactFileRef(FileRef ref) {
        Objects.requireNonNull(ref, "source");
        if (ref.area() != Area.ARTIFACTS) {
            throw new IllegalArgumentException("artifact source must be under ARTIFACTS");
        }
        if (ref.segments().isEmpty()) {
            throw new IllegalArgumentException("artifact source must refer to a file, not the area root");
        }
    }

    /**
     * Computes the exact required part count for a transfer of length {@code length}.
     *
     * @param length total object length in bytes ({@code 0..1_099_511_627_776})
     * @return {@code 0} when {@code length == 0}, otherwise {@code 1 + (length - 1) / 4194304}
     * @throws IllegalArgumentException if {@code length} is negative or exceeds 1 TiB
     */
    public static int transferPartCount(long length) {
        if (length < 0L || length > MAX_OBJECT_BYTES) {
            throw new IllegalArgumentException("transfer length must be 0..1099511627776");
        }
        if (length == 0L) {
            return 0;
        }
        return (int) (1L + ((length - 1L) / TRANSFER_PART_SIZE));
    }

    /**
     * Computes the exact expected byte length of part {@code index} for an object of {@code length}.
     *
     * @param length total object length in bytes
     * @param index zero-based part index
     * @return exact part byte length in {@code 1..4194304}
     * @throws IllegalArgumentException if {@code index} is out of range for {@code length}
     */
    public static int expectedTransferPartLength(long length, int index) {
        int partCount = transferPartCount(length);
        if (index < 0 || index >= partCount) {
            throw new IllegalArgumentException("transfer part index out of range");
        }
        long start = Math.multiplyExact((long) index, (long) TRANSFER_PART_SIZE);
        long remaining = Math.subtractExact(length, start);
        return (int) Math.min(TRANSFER_PART_SIZE, remaining);
    }

    /**
     * Validates a positive page limit in {@code 1..256}.
     *
     * @param limit candidate page limit
     * @param field logical parameter name
     * @return validated limit
     * @throws IllegalArgumentException if {@code limit < 1 || limit > 256}
     */
    public static int requirePageLimit(int limit, String field) {
        if (limit < 1 || limit > MAX_PAGE_LIMIT) {
            throw new IllegalArgumentException(field + " must be 1..256");
        }
        return limit;
    }
}
