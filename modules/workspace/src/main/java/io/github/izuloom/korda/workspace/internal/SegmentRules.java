package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Validation rules for identifiers, opaque tokens, NFC path segments, durations, timestamps,
 * digests, grants, and error codes defined by the Workspace contract.
 */
public final class SegmentRules {
    /** Minimum allowed lease TTL in whole milliseconds (1 second). */
    public static final long MIN_TTL_MILLIS = 1_000L;

    /** Maximum allowed lease TTL in whole milliseconds (24 hours). */
    public static final long MAX_TTL_MILLIS = 86_400_000L;

    /** Maximum number of path segments permitted in a {@link FileRef}. */
    public static final int MAX_SEGMENTS = 64;

    /** Maximum UTF-8 byte length of a single path segment. */
    public static final int MAX_SEGMENT_UTF8_BYTES = 255;

    /** Maximum UTF-8 byte length of all path segments plus intervening slashes. */
    public static final int MAX_PATH_UTF8_BYTES = 4096;

    /** Maximum UTF-8 byte length of opaque tokens such as subject, scope, and idempotency key. */
    public static final int MAX_OPAQUE_UTF8_BYTES = 256;

    /** Maximum number of scope tokens permitted in a {@code CallContext}. */
    public static final int MAX_SCOPES = 256;

    /** Maximum number of grants permitted in a request or view. */
    public static final int MAX_GRANTS = 256;

    /** Maximum length of ASCII domain identifiers. */
    public static final int MAX_ID_LENGTH = 128;

    private static final Set<String> VALID_ERROR_CODES = Set.of(
            "ACCESS_DENIED",
            "STALE_WORKSPACE",
            "IDEMPOTENCY_CONFLICT",
            "BUSY",
            "DEADLINE_EXCEEDED",
            "UNSAFE_PATH",
            "LIMIT_EXCEEDED",
            "STORE_UNAVAILABLE",
            "CLOSED");

    /** Prevents instantiation of this stateless validation utility. */
    private SegmentRules() {}

    /**
     * Validates an ASCII identifier (1 to 128 letters, digits, underscore, or hyphen).
     *
     * @param value candidate identifier
     * @param field logical parameter name for diagnostics
     * @return the validated identifier
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is empty, too long, or contains disallowed characters
     */
    public static String requireId(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len < 1 || len > MAX_ID_LENGTH) {
            throw new IllegalArgumentException(field + " length must be 1..128");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!ok) {
                throw new IllegalArgumentException(field + " contains invalid character");
            }
        }
        return value;
    }

    /**
     * Validates a nonempty opaque UTF-8 token up to 256 UTF-8 bytes without control characters or
     * unpaired surrogates.
     *
     * @param value candidate token
     * @param field logical parameter name for diagnostics
     * @return the validated token
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} violates scalar, control, or length bounds
     */
    public static String requireOpaqueToken(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isEmpty()) {
            throw new IllegalArgumentException(field + " must be non-empty");
        }
        checkValidScalarsNoControls(value, field);
        byte[] utf8 = encodeStrictUtf8(value, field);
        if (utf8.length < 1 || utf8.length > MAX_OPAQUE_UTF8_BYTES) {
            throw new IllegalArgumentException(field + " UTF-8 length must be 1..256");
        }
        return value;
    }

    /**
     * Validates a 64-character lowercase hexadecimal SHA-256 digest or lease token.
     *
     * @param value candidate hex string
     * @param field logical parameter name for diagnostics
     * @return the validated hex string
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is not 64 lowercase hex digits
     */
    public static String requireHex64(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.length() != 64) {
            throw new IllegalArgumentException(field + " must be 64 lowercase hex digits");
        }
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                throw new IllegalArgumentException(field + " must contain only lowercase hex digits");
            }
        }
        return value;
    }

    /**
     * Validates that a durable UTC instant has whole millisecond precision and fits in signed
     * 64-bit epoch milliseconds.
     *
     * @param instant candidate timestamp
     * @param field logical parameter name for diagnostics
     * @return the validated instant
     * @throws NullPointerException if {@code instant} is null
     * @throws IllegalArgumentException if {@code instant} has sub-millisecond nanos or overflows epoch millis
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
     * Validates a lease TTL duration in whole milliseconds within {@code [1000, 86400000]}.
     *
     * @param ttl candidate duration
     * @return the validated duration
     * @throws NullPointerException if {@code ttl} is null
     * @throws IllegalArgumentException if {@code ttl} has sub-millisecond precision or is out of bounds
     */
    public static Duration requireTtl(Duration ttl) {
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        if (ttl.toNanosPart() % 1_000_000 != 0) {
            throw new IllegalArgumentException("ttl must have whole millisecond precision");
        }
        if (ttl.getSeconds() > MAX_TTL_MILLIS / 1_000L) {
            throw new IllegalArgumentException("ttl exceeds 86400000 ms");
        }
        long millis = ttl.toMillis();
        if (millis < MIN_TTL_MILLIS || millis > MAX_TTL_MILLIS) {
            throw new IllegalArgumentException("ttl must be between 1000 and 86400000 ms");
        }
        return ttl;
    }

    /**
     * Validates and defensively copies a segment list per Format and namespace rules.
     *
     * @param segments candidate segment list
     * @return an unmodifiable copy preserving iteration order
     * @throws NullPointerException if {@code segments} or any element is null
     * @throws IllegalArgumentException if any segment or total path violates contract bounds or naming rules
     */
    public static List<String> validateAndCopySegments(List<String> segments) {
        Objects.requireNonNull(segments, "segments");
        List<String> copy = new ArrayList<>(segments.size());
        for (String seg : segments) {
            copy.add(Objects.requireNonNull(seg, "segment"));
        }
        if (copy.size() > MAX_SEGMENTS) {
            throw new IllegalArgumentException("segments count exceeds 64");
        }
        int totalUtf8 = 0;
        for (int i = 0; i < copy.size(); i++) {
            String seg = copy.get(i);
            int segLen = validateSegment(seg);
            totalUtf8 += segLen + (i > 0 ? 1 : 0);
            if (totalUtf8 > MAX_PATH_UTF8_BYTES) {
                throw new IllegalArgumentException("total path UTF-8 length exceeds 4096");
            }
        }
        return List.copyOf(copy);
    }

    /**
     * Validates a single NFC logical path segment and returns its UTF-8 byte length.
     *
     * @param seg candidate segment
     * @return UTF-8 byte length in {@code [1, 255]}
     * @throws NullPointerException if {@code seg} is null
     * @throws IllegalArgumentException if {@code seg} violates NFC, character, length, or reserved-stem rules
     */
    public static int validateSegment(String seg) {
        Objects.requireNonNull(seg, "segment");
        if (seg.isEmpty()) {
            throw new IllegalArgumentException("segment must be non-empty");
        }
        checkValidScalarsNoControls(seg, "segment");
        if (!Normalizer.isNormalized(seg, Normalizer.Form.NFC)
                || !Normalizer.normalize(seg, Normalizer.Form.NFC).equals(seg)) {
            throw new IllegalArgumentException("segment must be NFC normalized");
        }
        byte[] utf8 = encodeStrictUtf8(seg, "segment");
        if (utf8.length < 1 || utf8.length > MAX_SEGMENT_UTF8_BYTES) {
            throw new IllegalArgumentException("segment UTF-8 length must be 1..255");
        }
        if (".".equals(seg) || "..".equals(seg)) {
            throw new IllegalArgumentException("dot segment is forbidden");
        }
        char last = seg.charAt(seg.length() - 1);
        if (last == ' ' || last == '.') {
            throw new IllegalArgumentException("trailing space or dot is forbidden");
        }
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            switch (c) {
                case '%', '/', '\\', ':', '*', '?', '"', '<', '>', '|' ->
                        throw new IllegalArgumentException("segment contains forbidden character");
                default -> {}
            }
        }
        if (isWindowsReservedStem(seg)) {
            throw new IllegalArgumentException("segment uses a Windows reserved device stem");
        }
        return utf8.length;
    }

    /**
     * Checks whether the stem before the first dot (after trimming trailing spaces, case-insensitively
     * in {@link Locale#ROOT}) matches a Windows reserved device name.
     *
     * @param seg validated non-empty segment
     * @return {@code true} if the stem is reserved
     */
    private static boolean isWindowsReservedStem(String seg) {
        int dot = seg.indexOf('.');
        String stem = dot >= 0 ? seg.substring(0, dot) : seg;
        int end = stem.length();
        while (end > 0 && stem.charAt(end - 1) == ' ') {
            end--;
        }
        String upper = stem.substring(0, end).toUpperCase(Locale.ROOT);
        if ("CON".equals(upper)
                || "PRN".equals(upper)
                || "AUX".equals(upper)
                || "NUL".equals(upper)
                || "CONIN$".equals(upper)
                || "CONOUT$".equals(upper)) {
            return true;
        }
        if (upper.length() == 4 && (upper.startsWith("COM") || upper.startsWith("LPT"))) {
            char digit = upper.charAt(3);
            return (digit >= '1' && digit <= '9')
                    || digit == '\u00B9'
                    || digit == '\u00B2'
                    || digit == '\u00B3';
        }
        return false;
    }

    /**
     * Validates and defensively copies a set of scope tokens.
     *
     * @param scopes candidate scope set (may be empty)
     * @return an unmodifiable set preserving insertion order
     * @throws NullPointerException if {@code scopes} or any element is null
     * @throws IllegalArgumentException if more than 256 scopes are present or any scope is malformed
     */
    public static Set<String> validateAndCopyScopes(Set<String> scopes) {
        Objects.requireNonNull(scopes, "scopes");
        Set<String> copy = new LinkedHashSet<>(scopes.size());
        for (String scope : scopes) {
            copy.add(Objects.requireNonNull(scope, "scope"));
        }
        if (copy.size() > MAX_SCOPES) {
            throw new IllegalArgumentException("scopes count exceeds 256");
        }
        for (String scope : copy) {
            requireOpaqueToken(scope, "scope");
        }
        return Collections.unmodifiableSet(copy);
    }

    /**
     * Validates and defensively copies a grant's access rights against its target subtree area.
     *
     * @param subtree validated target subtree
     * @param rights candidate access set
     * @return an unmodifiable defensive copy of {@code rights}
     * @throws NullPointerException if {@code subtree}, {@code rights}, or any element is null
     * @throws IllegalArgumentException if {@code rights} is empty or misuses {@link Access#EXPORT}
     */
    public static Set<Access> validateAndCopyRights(FileRef subtree, Set<Access> rights) {
        Objects.requireNonNull(subtree, "subtree");
        Objects.requireNonNull(rights, "rights");
        EnumSet<Access> copy = EnumSet.noneOf(Access.class);
        for (Access right : rights) {
            copy.add(Objects.requireNonNull(right, "right"));
        }
        if (copy.isEmpty()) {
            throw new IllegalArgumentException("rights must be non-empty");
        }
        if (copy.contains(Access.EXPORT)) {
            if (subtree.area() != Area.ARTIFACTS) {
                throw new IllegalArgumentException("EXPORT is permitted only under ARTIFACTS");
            }
            if (!copy.contains(Access.READ)) {
                throw new IllegalArgumentException("EXPORT requires READ");
            }
        }
        return Collections.unmodifiableSet(copy);
    }

    /**
     * Validates and defensively copies a non-empty list of distinct grants bound to {@code ref}.
     *
     * @param ref owning workspace reference
     * @param grants candidate grant list
     * @return an unmodifiable copy preserving iteration order
     * @throws NullPointerException if {@code ref}, {@code grants}, or any element is null
     * @throws IllegalArgumentException if count is outside 1..256, any grant targets another workspace, or subtrees duplicate
     */
    public static List<Grant> validateAndCopyGrants(WorkspaceRef ref, List<Grant> grants) {
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(grants, "grants");
        List<Grant> copy = new ArrayList<>(grants.size());
        for (Grant grant : grants) {
            copy.add(Objects.requireNonNull(grant, "grant"));
        }
        if (copy.isEmpty() || copy.size() > MAX_GRANTS) {
            throw new IllegalArgumentException("grants count must be 1..256");
        }
        Set<FileRef> seen = new HashSet<>(copy.size());
        for (Grant grant : copy) {
            if (!grant.subtree().workspace().equals(ref)) {
                throw new IllegalArgumentException("grant subtree workspace must match request ref");
            }
            if (!seen.add(grant.subtree())) {
                throw new IllegalArgumentException("duplicate grant subtree");
            }
        }
        return List.copyOf(copy);
    }

    /**
     * Validates that {@code code} is one of the nine failure codes specified by the Workspace contract.
     *
     * @param code candidate failure code
     * @return the validated failure code
     * @throws NullPointerException if {@code code} is null
     * @throws IllegalArgumentException if {@code code} is not a recognized workspace failure code
     */
    public static String requireErrorCode(String code) {
        Objects.requireNonNull(code, "code");
        if (!VALID_ERROR_CODES.contains(code)) {
            throw new IllegalArgumentException("unknown workspace error code");
        }
        return code;
    }

    /**
     * Verifies that every UTF-16 code unit forms a valid Unicode scalar value and that no control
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
                    throw new IllegalArgumentException(field + " contains an unpaired high surrogate");
                }
                cp = Character.toCodePoint(c, value.charAt(i + 1));
                i += 2;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(field + " contains an unpaired low surrogate");
            } else {
                cp = c;
                i += 1;
            }
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.CONTROL) {
                throw new IllegalArgumentException(field + " contains a control character");
            }
        }
    }

    /**
     * Encodes {@code value} as strict UTF-8 using a reporting encoder.
     *
     * @param value string to encode
     * @param field logical field name
     * @return exact UTF-8 byte sequence
     * @throws IllegalArgumentException if encoding reports malformed or unmappable characters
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
}
