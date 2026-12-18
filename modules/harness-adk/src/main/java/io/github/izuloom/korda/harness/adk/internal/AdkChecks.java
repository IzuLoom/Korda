package io.github.izuloom.korda.harness.adk.internal;

import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.adk.AgentDefinition;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Internal validation, canonical JSON (RFC 8785 JCS), SHA-256, and safe {@link HarnessException}
 * utilities shared across {@code harness-adk}.
 */
public final class AdkChecks {
    /** Maximum byte length of one protected journal payload (4 MiB). */
    public static final int MAX_JOURNAL_BYTES = 4_194_304;

    /** Maximum byte length of a resolved trusted instruction text (64 KiB). */
    public static final int MAX_INSTRUCTION_BYTES = 65_536;

    /** Maximum depth of an {@link AgentDefinition} tree. */
    public static final int MAX_AGENT_DEPTH = 8;

    /** Maximum total nodes in an {@link AgentDefinition} tree. */
    public static final int MAX_AGENT_NODES = 32;

    /** Pinned Google ADK Java SDK version string. */
    public static final String PINNED_ADK_SDK_VERSION = "2.0.0";

    /** SHA-256 digest of the empty byte sequence. */
    public static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern INSTRUCTION_REF = Pattern.compile("^sha256:[0-9a-f]{64}$");
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");
    private static final Pattern AGENT_NAME = Pattern.compile("^[A-Za-z][A-Za-z0-9]{0,62}$");
    private static final Pattern DNS_HOST =
            Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$");
    private static final Pattern LOWER_REGION = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final SecureRandom RNG = new SecureRandom();
    private static final Base64.Encoder B64U = Base64.getUrlEncoder().withoutPadding();

    /** Prevents instantiation of this static utility class. */
    private AdkChecks() {
        throw new UnsupportedOperationException("AdkChecks cannot be instantiated");
    }

    /** Requires a non-null reference. */
    public static <T> T requireNonNull(T value, String name) {
        return Objects.requireNonNull(value, name + " must not be null");
    }

    /** Requires a non-null {@link Optional} container. */
    public static <T> Optional<T> requireOptional(Optional<T> value, String name) {
        return Objects.requireNonNull(value, name + " must not be null");
    }

    /** Requires valid UTF-8 with no unpaired surrogates. */
    public static String requireUtf8(String value, String name) {
        requireNonNull(value, name);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException(name + " contains an unpaired high surrogate");
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(name + " contains an unpaired low surrogate");
            }
        }
        return value;
    }

    /** Requires a non-null, non-blank valid UTF-8 string. */
    public static String requireNonBlank(String value, String name) {
        requireUtf8(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    /** Requires a non-blank NFC-normalized identifier up to 256 UTF-8 bytes. */
    public static String requireIdentifier(String value, String name) {
        requireNonBlank(value, name);
        if (!Normalizer.isNormalized(value, Normalizer.Form.NFC)) {
            throw new IllegalArgumentException(name + " must be NFC-normalized");
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > 256) {
            throw new IllegalArgumentException(name + " exceeds 256 UTF-8 bytes");
        }
        return value;
    }

    /** Requires a strict journal identifier matching {@code [A-Za-z0-9_-]{1,128}}. */
    public static String requireSafeId(String value, String name) {
        requireNonNull(value, name);
        if (!SAFE_ID.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " must match [A-Za-z0-9_-]{1,128}");
        }
        return value;
    }

    /** Requires a portable agent name matching {@code [A-Za-z][A-Za-z0-9]{0,62}} excluding {@code user}. */
    public static String requireAgentName(String value, String name) {
        requireNonNull(value, name);
        if (!AGENT_NAME.matcher(value).matches() || "user".equals(value)) {
            throw new IllegalArgumentException(name + " must match [A-Za-z][A-Za-z0-9]{0,62} and not equal 'user'");
        }
        return value;
    }

    /** Requires a lowercase 64-character SHA-256 hex digest. */
    public static String requireSha256(String value, String name) {
        requireNonNull(value, name);
        if (!SHA256_HEX.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " must be 64 lowercase hex characters");
        }
        return value;
    }

    /** Requires an instruction reference of the form {@code sha256:<64 lowercase hex>}. */
    public static String requireInstructionRef(String value, String name) {
        requireNonNull(value, name);
        if (!INSTRUCTION_REF.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " must match sha256:<64 lowercase hex>");
        }
        return value;
    }

    /** Requires a lowercase DNS host name with no scheme, port, or path. */
    public static String requireDnsHost(String value, String name) {
        requireNonBlank(value, name);
        if (value.length() > 253 || !DNS_HOST.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " must be a valid lowercase DNS hostname");
        }
        return value;
    }

    /** Requires a lowercase Google Cloud region/location identifier. */
    public static String requireRegion(String value, String name) {
        requireNonBlank(value, name);
        if (!LOWER_REGION.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " must be a lowercase region identifier");
        }
        return value;
    }

    /** Requires a non-blank safe object reference without path separators or traversal. */
    public static String requireObjectRef(String value, String name) {
        return requireSafeId(value, name);
    }

    /** Requires a nonnegative long value. */
    public static long requireNonNegative(long value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must be nonnegative");
        }
        return value;
    }

    /** Requires a positive long value. */
    public static long requirePositive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /** Requires an integer within {@code [min, max]}. */
    public static int requireRange(int value, int min, int max, String name) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be in [" + min + ", " + max + "]");
        }
        return value;
    }

    /** Requires a long within {@code [min, max]}. */
    public static long requireRange(long value, long min, long max, String name) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be in [" + min + ", " + max + "]");
        }
        return value;
    }

    /** Requires a strictly positive duration. */
    public static Duration requirePositiveDuration(Duration value, String name) {
        requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /** Defensively copies a list and rejects null elements. */
    public static <T> List<T> copyList(List<T> input, String name) {
        requireNonNull(input, name);
        List<T> copy = new ArrayList<>(input.size());
        for (T element : input) {
            if (element == null) {
                throw new NullPointerException(name + " must not contain null elements");
            }
            copy.add(element);
        }
        return Collections.unmodifiableList(copy);
    }

    /** Defensively copies a set and rejects null elements. */
    public static <T> Set<T> copySet(Set<T> input, String name) {
        requireNonNull(input, name);
        Set<T> copy = new LinkedHashSet<>(input.size() * 2);
        for (T element : input) {
            if (element == null) {
                throw new NullPointerException(name + " must not contain null elements");
            }
            copy.add(element);
        }
        return Collections.unmodifiableSet(copy);
    }

    /** Defensively copies a set of non-blank strings. */
    public static Set<String> copyNonBlankSet(Set<String> input, String name) {
        Set<String> copied = copySet(input, name);
        for (String element : copied) {
            requireNonBlank(element, name + " element");
        }
        return copied;
    }

    /** Defensively copies a list of non-blank strings. */
    public static List<String> copyNonBlankList(List<String> input, String name) {
        List<String> copied = copyList(input, name);
        for (String element : copied) {
            requireNonBlank(element, name + " element");
        }
        return copied;
    }

    /** Strictly decodes UTF-8 bytes rejecting malformed sequences and BOM when requested. */
    public static String decodeStrictUtf8(byte[] bytes, boolean rejectBom) throws CharacterCodingException {
        if (rejectBom && bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            throw new CharacterCodingException();
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer chars = decoder.decode(ByteBuffer.wrap(bytes));
        String s = chars.toString();
        if (rejectBom && !s.isEmpty() && s.charAt(0) == '\uFEFF') {
            throw new CharacterCodingException();
        }
        return s;
    }

    /** Strictly encodes a Java string as UTF-8 bytes rejecting unpaired surrogates. */
    public static byte[] encodeStrictUtf8(String text) {
        requireUtf8(text, "text");
        try {
            CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            ByteBuffer buf = encoder.encode(CharBuffer.wrap(text));
            byte[] out = new byte[buf.remaining()];
            buf.get(out);
            return out;
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("Invalid UTF-8 text", e);
        }
    }

    /** Computes lowercase hexadecimal SHA-256 of raw bytes. */
    public static String sha256Hex(byte[] bytes) {
        return toHex(sha256Bytes(bytes));
    }

    /** Computes lowercase hexadecimal SHA-256 of UTF-8 encoded string. */
    public static String sha256Utf8(String text) {
        return sha256Hex(encodeStrictUtf8(text));
    }

    /** Computes raw 32-byte SHA-256 digest. */
    public static byte[] sha256Bytes(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Encodes bytes as lowercase hexadecimal. */
    public static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    /** Decodes a lowercase hexadecimal string into raw bytes. */
    public static byte[] fromHex(String hex) {
        int len = hex.length();
        if ((len & 1) != 0) {
            throw new IllegalArgumentException("Odd hex length");
        }
        byte[] out = new byte[len / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex digit");
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** Generates an unpadded base64url random token of {@code byteLength} cryptographically secure bytes. */
    public static String randomBase64Url(int byteLength) {
        byte[] raw = new byte[byteLength];
        RNG.nextBytes(raw);
        return B64U.encodeToString(raw);
    }

    /** Generates a 32-char lowercase hex correlation trace identifier. */
    public static String randomTraceId() {
        byte[] raw = new byte[16];
        RNG.nextBytes(raw);
        return toHex(raw);
    }

    /** Builds a safe {@link HarnessException} with no raw content leakage. */
    public static HarnessException failure(String code, String message, boolean retryable, String traceId) {
        String safeTrace = (traceId == null || traceId.isBlank()) ? randomTraceId() : traceId;
        return new HarnessException(new Problem(code, message, retryable, Optional.empty(), safeTrace, Map.of()));
    }

    /**
     * Validates an {@link AgentDefinition} tree against depth ({@code <= 8}), total node count
     * ({@code <= 32}), distinct names, and absence of cycles.
     */
    public static void validateAgentTree(String rootName, List<AgentDefinition> rootChildren) {
        Set<String> names = new HashSet<>();
        names.add(rootName);
        int total = 1;
        for (AgentDefinition child : rootChildren) {
            total += walkAgentTree(child, 2, names);
            if (total > MAX_AGENT_NODES) {
                throw new IllegalArgumentException("Agent tree exceeds maximum node count " + MAX_AGENT_NODES);
            }
        }
    }

    /**
     * Validates a constructed {@link AgentDefinition} tree against depth, node count, and unique
     * name invariants.
     */
    public static void validateAgentTree(AgentDefinition root) {
        validateAgentTree(root.name(), root.children());
    }

    /** Recursively validates depth, distinct names, and counts total nodes in an agent tree. */
    private static int walkAgentTree(AgentDefinition node, int depth, Set<String> names) {
        if (depth > MAX_AGENT_DEPTH) {
            throw new IllegalArgumentException("Agent tree exceeds maximum depth " + MAX_AGENT_DEPTH);
        }
        if (!names.add(node.name())) {
            throw new IllegalArgumentException("Duplicate agent name in tree: " + node.name());
        }
        int count = 1;
        for (AgentDefinition child : node.children()) {
            count += walkAgentTree(child, depth + 1, names);
            if (count > MAX_AGENT_NODES) {
                throw new IllegalArgumentException("Agent tree exceeds maximum node count " + MAX_AGENT_NODES);
            }
        }
        return count;
    }

    /**
     * Serializes a restricted JSON value (null, Boolean, Integer/Long/BigDecimal/Double, String,
     * List, or Map with String keys) to RFC 8785 JCS canonical UTF-8 text.
     */
    public static String toJcs(Object value) {
        StringBuilder sb = new StringBuilder();
        appendJcs(sb, value);
        return sb.toString();
    }

    /** Appends canonical JCS representation of {@code value} to {@code sb}. */
    private static void appendJcs(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            sb.append(value.toString());
        } else if (value instanceof Double d) {
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("Non-finite number in JCS");
            }
            if (d == 0.0) {
                sb.append('0');
            } else {
                long l = d.longValue();
                if (d == (double) l && Math.abs(d) < 1e15) {
                    sb.append(l);
                } else {
                    sb.append(Double.toString(d));
                }
            }
        } else if (value instanceof Number n) {
            sb.append(n.toString());
        } else if (value instanceof String s) {
            appendJsonString(sb, s);
        } else if (value instanceof Collection<?> col) {
            sb.append('[');
            boolean first = true;
            for (Object item : col) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                appendJcs(sb, item);
            }
            sb.append(']');
        } else if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>(AdkChecks::compareUtf16CodeUnits);
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String k)) {
                    throw new IllegalArgumentException("JCS object keys must be strings");
                }
                sorted.put(k, entry.getValue());
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                appendJsonString(sb, entry.getKey());
                sb.append(':');
                appendJcs(sb, entry.getValue());
            }
            sb.append('}');
        } else {
            throw new IllegalArgumentException("Unsupported JCS value type: " + value.getClass().getName());
        }
    }

    /** Compares two Java strings by UTF-16 code units as specified by RFC 8785 Section 3.2.3. */
    private static int compareUtf16CodeUnits(String a, String b) {
        int len = Math.min(a.length(), b.length());
        for (int i = 0; i < len; i++) {
            int diff = a.charAt(i) - b.charAt(i);
            if (diff != 0) {
                return diff;
            }
        }
        return a.length() - b.length();
    }

    /** Appends an RFC 8785 JCS JSON string literal. */
    public static void appendJsonString(StringBuilder sb, String value) {
        requireUtf8(value, "jsonString");
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append("\\u00");
                        sb.append(HEX[(c >>> 4) & 0xF]);
                        sb.append(HEX[c & 0xF]);
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    /** Creates a mutable ordered map with the provided key-value pairs for JCS construction. */
    public static Map<String, Object> mapOf(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }
}
