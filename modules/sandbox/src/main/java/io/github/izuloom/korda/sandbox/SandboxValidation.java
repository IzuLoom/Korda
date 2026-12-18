package io.github.izuloom.korda.sandbox;

import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Package-private validation, framing, and canonical value rules shared across the {@code sandbox}
 * contract records, admission engine, digest functions, and reaper.
 */
final class SandboxValidation {

    /** Minimum valid lease TTL or launch timeout in milliseconds (1 ms). */
    static final long MIN_DURATION_MILLIS = 1L;

    /** Maximum valid lease TTL or launch timeout in milliseconds (24 h). */
    static final long MAX_DURATION_MILLIS = 86_400_000L;

    /** Maximum valid proof or capability report lifetime in milliseconds (60 s). */
    static final long MAX_PROOF_LIFETIME_MILLIS = 60_000L;

    /** Maximum valid stop grace period in milliseconds (30 s). */
    static final long MAX_GRACE_MILLIS = 30_000L;

    /** Maximum allowed length of an ASCII opaque identifier. */
    static final int MAX_ID_LENGTH = 128;

    /** Maximum allowed UTF-8 byte length for opaque text values. */
    static final int MAX_OPAQUE_UTF8_BYTES = 256;

    /** Maximum allowed warnings or outstanding cleanup codes in a record. */
    static final int MAX_CODE_LIST = 64;

    /** Maximum allowed UTF-8 byte length of a single warning or outstanding code. */
    static final int MAX_CODE_BYTES = 64;

    /** Maximum allowed grants in a {@link SandboxSpec}. */
    static final int MAX_GRANTS = 256;

    /** Closed v1 set of valid {@link SandboxException} error codes. */
    static final Set<String> VALID_ERROR_CODES =
            Set.of(
                    "ISOLATION_UNAVAILABLE",
                    "LIMIT_UNENFORCEABLE",
                    "STALE_DECISION",
                    "INVALID_STATE",
                    "POLICY_REJECTED",
                    "ARGUMENTS_UNREPRESENTABLE",
                    "BUSY",
                    "OUTPUT_INCOMPLETE",
                    "CLEANUP_PENDING",
                    "UNKNOWN",
                    "CLOSED",
                    "ACCESS_DENIED");

    /** Closed v1 set of valid {@link Exit#reason()} values. */
    static final Set<String> VALID_EXIT_REASONS =
            Set.of(
                    "EXITED",
                    "EXECUTION_TIMEOUT",
                    "CANCELLED",
                    "TERMINATED",
                    "CLIENT_CLOSED",
                    "CAPTURE_LIMIT");

    /** Host-managed environment keys forbidden from caller-controlled allowlists and refs. */
    private static final Set<String> HOST_MANAGED_ENV_KEYS =
            Set.of(
                    "HOME",
                    "USERPROFILE",
                    "TMPDIR",
                    "TEMP",
                    "TMP",
                    "PATH",
                    "LD_PRELOAD",
                    "LD_LIBRARY_PATH",
                    "DYLD_INSERT_LIBRARIES",
                    "DYLD_LIBRARY_PATH",
                    "KORDA_WORKSPACE",
                    "KORDA_SANDBOX_ID");

    private static final HexFormat HEX = HexFormat.of();

    /** Prevents instantiation of this static validation helper. */
    private SandboxValidation() {}

    /**
     * Validates an opaque ASCII identifier matching {@code [A-Za-z0-9_-]{1,128}}.
     *
     * @param value candidate identifier
     * @param field logical field name
     * @return validated identifier
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is empty, too long, or has disallowed characters
     */
    static String requireId(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len < 1 || len > MAX_ID_LENGTH) {
            throw new IllegalArgumentException(field + " length must be 1..128");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            boolean ok =
                    (c >= 'A' && c <= 'Z')
                            || (c >= 'a' && c <= 'z')
                            || (c >= '0' && c <= '9')
                            || c == '_'
                            || c == '-';
            if (!ok) {
                throw new IllegalArgumentException(field + " contains disallowed character");
            }
        }
        return value;
    }

    /**
     * Validates a 64-character lowercase hexadecimal SHA-256 digest or live decision ticket ID.
     *
     * @param value candidate hex string
     * @param field logical field name
     * @return validated lowercase 64-character hex string
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is not 64 lowercase hex digits
     */
    static String requireHex64(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.length() != 64) {
            throw new IllegalArgumentException(field + " must be 64 lowercase hex digits");
        }
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!ok) {
                throw new IllegalArgumentException(field + " must contain only lowercase hex digits");
            }
        }
        return value;
    }

    /**
     * Validates a {@link PolicyDecision#id()} which is either empty (unsigned) or 64 lowercase hex
     * digits (live provider-issued ticket).
     *
     * @param value candidate decision ID
     * @return validated decision ID
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if non-empty and not 64 lowercase hex digits
     */
    static String requireDecisionId(String value) {
        Objects.requireNonNull(value, "id");
        if (value.isEmpty()) {
            return value;
        }
        return requireHex64(value, "id");
    }

    /**
     * Validates a closed v1 {@link SandboxException} error code.
     *
     * @param code candidate error code
     * @return validated error code
     * @throws NullPointerException if {@code code} is null
     * @throws IllegalArgumentException if {@code code} is not in the closed v1 set
     */
    static String requireErrorCode(String code) {
        Objects.requireNonNull(code, "code");
        if (!VALID_ERROR_CODES.contains(code)) {
            throw new IllegalArgumentException("unregistered sandbox error code");
        }
        return code;
    }

    /**
     * Validates a closed v1 {@link Exit#reason()} value.
     *
     * @param reason candidate exit reason
     * @return validated exit reason
     * @throws NullPointerException if {@code reason} is null
     * @throws IllegalArgumentException if {@code reason} is not a recognized exit reason
     */
    static String requireExitReason(String reason) {
        Objects.requireNonNull(reason, "reason");
        if (!VALID_EXIT_REASONS.contains(reason)) {
            throw new IllegalArgumentException("unrecognized exit reason");
        }
        return reason;
    }

    /**
     * Validates a nonempty opaque UTF-8 token up to 256 UTF-8 bytes without control characters or
     * unpaired surrogates.
     *
     * @param value candidate token
     * @param field logical field name
     * @return validated token
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if empty, oversized, or containing control characters or bad UTF-8
     */
    static String requireOpaqueToken(String value, String field) {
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
     * Validates a list of stable code strings (up to 64 entries, each 1..64 ASCII bytes matching
     * {@code [A-Za-z0-9._:-]+}).
     *
     * @param codes candidate code list
     * @param field logical field name
     * @return unmodifiable defensive copy
     * @throws NullPointerException if {@code codes} or any element is null
     * @throws IllegalArgumentException if bounds or character rules are violated
     */
    static List<String> validateAndCopyCodeList(List<String> codes, String field) {
        Objects.requireNonNull(codes, field);
        if (codes.size() > MAX_CODE_LIST) {
            throw new IllegalArgumentException(field + " exceeds maximum count of " + MAX_CODE_LIST);
        }
        List<String> copy = new ArrayList<>(codes.size());
        for (String item : codes) {
            Objects.requireNonNull(item, field + " element");
            if (item.isEmpty() || item.length() > MAX_CODE_BYTES) {
                throw new IllegalArgumentException(field + " element length must be 1..64");
            }
            for (int i = 0; i < item.length(); i++) {
                char c = item.charAt(i);
                boolean ok =
                        (c >= 'A' && c <= 'Z')
                                || (c >= 'a' && c <= 'z')
                                || (c >= '0' && c <= '9')
                                || c == '_'
                                || c == '-'
                                || c == '.'
                                || c == ':';
                if (!ok) {
                    throw new IllegalArgumentException(field + " element contains disallowed character");
                }
            }
            copy.add(item);
        }
        return List.copyOf(copy);
    }

    /**
     * Validates a UTC instant with whole millisecond precision fitting in signed 64-bit epoch
     * milliseconds.
     *
     * @param instant candidate instant
     * @param field logical field name
     * @return validated instant
     * @throws NullPointerException if {@code instant} is null
     * @throws IllegalArgumentException if sub-millisecond nanos exist or epoch millis overflow
     */
    static Instant requireWholeMillis(Instant instant, String field) {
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
     * Validates a strictly increasing proof/report time interval {@code observedAt < expiresAt}
     * with span at most 60,000 ms.
     *
     * @param observedAt observation timestamp
     * @param expiresAt expiration timestamp
     * @param field logical owner name
     * @throws NullPointerException if either timestamp is null
     * @throws IllegalArgumentException if non-millisecond, non-increasing, or span exceeds 60 s
     */
    static void requireProofInterval(Instant observedAt, Instant expiresAt, String field) {
        requireWholeMillis(observedAt, field + ".observedAt");
        requireWholeMillis(expiresAt, field + ".expiresAt");
        long obs = observedAt.toEpochMilli();
        long exp = expiresAt.toEpochMilli();
        if (exp <= obs) {
            throw new IllegalArgumentException(field + " expiresAt must be strictly after observedAt");
        }
        long span;
        try {
            span = Math.subtractExact(exp, obs);
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException(field + " validity span overflows");
        }
        if (span > MAX_PROOF_LIFETIME_MILLIS) {
            throw new IllegalArgumentException(field + " validity exceeds 60 seconds");
        }
    }

    /**
     * Validates a whole-millisecond duration within {@code [1 ms, 24 h]}.
     *
     * @param duration candidate duration
     * @param field logical field name
     * @return validated duration
     * @throws NullPointerException if {@code duration} is null
     * @throws IllegalArgumentException if non-positive, sub-millisecond, or above 24 hours
     */
    static Duration requirePositiveDuration(Duration duration, String field) {
        Objects.requireNonNull(duration, field);
        if (duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException(field + " must be positive");
        }
        if (duration.toNanosPart() % 1_000_000 != 0) {
            throw new IllegalArgumentException(field + " must have whole millisecond precision");
        }
        if (duration.getSeconds() > MAX_DURATION_MILLIS / 1_000L) {
            throw new IllegalArgumentException(field + " exceeds 24 hours");
        }
        long millis = duration.toMillis();
        if (millis < MIN_DURATION_MILLIS || millis > MAX_DURATION_MILLIS) {
            throw new IllegalArgumentException(field + " must be between 1 ms and 24 h");
        }
        return duration;
    }

    /**
     * Validates a stop grace duration in whole milliseconds within {@code [0 ms, 30000 ms]}.
     *
     * @param grace candidate grace duration
     * @return validated grace duration
     * @throws NullPointerException if {@code grace} is null
     * @throws IllegalArgumentException if negative, sub-millisecond, or above 30 seconds
     */
    static Duration requireStopGrace(Duration grace) {
        Objects.requireNonNull(grace, "grace");
        if (grace.isNegative()) {
            throw new IllegalArgumentException("grace must be non-negative");
        }
        if (grace.toNanosPart() % 1_000_000 != 0) {
            throw new IllegalArgumentException("grace must have whole millisecond precision");
        }
        if (grace.getSeconds() > MAX_GRACE_MILLIS / 1_000L) {
            throw new IllegalArgumentException("grace exceeds 30 seconds");
        }
        long millis = grace.toMillis();
        if (millis > MAX_GRACE_MILLIS) {
            throw new IllegalArgumentException("grace must be between 0 and 30000 ms");
        }
        return grace;
    }

    /**
     * Validates an environment variable key matching {@code [A-Za-z_][A-Za-z0-9_]{0,127}} and not
     * in the host-managed key set.
     *
     * @param key candidate environment key
     * @return validated key
     * @throws NullPointerException if {@code key} is null
     * @throws IllegalArgumentException if malformed or host-managed
     */
    static String requireEnvKey(String key) {
        Objects.requireNonNull(key, "environment key");
        int len = key.length();
        if (len < 1 || len > MAX_ID_LENGTH) {
            throw new IllegalArgumentException("environment key length must be 1..128");
        }
        char first = key.charAt(0);
        if (!((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z') || first == '_')) {
            throw new IllegalArgumentException("environment key must start with ASCII letter or underscore");
        }
        for (int i = 1; i < len; i++) {
            char c = key.charAt(i);
            boolean ok =
                    (c >= 'A' && c <= 'Z')
                            || (c >= 'a' && c <= 'z')
                            || (c >= '0' && c <= '9')
                            || c == '_';
            if (!ok) {
                throw new IllegalArgumentException("environment key contains disallowed character");
            }
        }
        String upper = key.toUpperCase(Locale.ROOT);
        if (HOST_MANAGED_ENV_KEYS.contains(upper)) {
            throw new IllegalArgumentException("host-managed environment key is forbidden: " + upper);
        }
        return key;
    }

    /**
     * Validates and defensively copies a set of caller-allowed environment keys, rejecting
     * case-insensitive aliases and host-managed names.
     *
     * @param keys candidate key set
     * @return immutable defensive copy preserving iteration order
     * @throws NullPointerException if {@code keys} or any element is null
     * @throws IllegalArgumentException if any key is malformed, host-managed, or case-collides
     */
    static Set<String> validateAndCopyEnvKeys(Set<String> keys) {
        Objects.requireNonNull(keys, "environmentKeys");
        Set<String> copy = new LinkedHashSet<>(keys.size());
        Set<String> seenUpper = new HashSet<>(keys.size());
        for (String key : keys) {
            requireEnvKey(key);
            String upper = key.toUpperCase(Locale.ROOT);
            if (!seenUpper.add(upper)) {
                throw new IllegalArgumentException("case-colliding environment key alias");
            }
            copy.add(key);
        }
        return Collections.unmodifiableSet(copy);
    }

    /**
     * Validates and defensively copies a launch environment reference map, ensuring valid keys
     * without case collisions, host-managed exclusions, and immutable versioned reference syntax
     * (rejecting mutable or secret-bearing raw values).
     *
     * @param refs candidate environment reference map
     * @return immutable defensive copy
     * @throws NullPointerException if {@code refs} or any key/value is null
     * @throws IllegalArgumentException if any key or reference value is invalid
     */
    static Map<String, String> validateAndCopyEnvRefs(Map<String, String> refs) {
        Objects.requireNonNull(refs, "environmentRefs");
        Map<String, String> copy = new LinkedHashMap<>(refs.size());
        Set<String> seenUpper = new HashSet<>(refs.size());
        for (Map.Entry<String, String> entry : refs.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), "environmentRefs key");
            String ref = Objects.requireNonNull(entry.getValue(), "environmentRefs value");
            requireEnvKey(key);
            if (!seenUpper.add(key.toUpperCase(Locale.ROOT))) {
                throw new IllegalArgumentException("case-colliding environment reference key");
            }
            requireImmutableRef(ref);
            copy.put(key, ref);
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Validates an immutable versioned environment reference token (for example
     * {@code secret:name@v1} or {@code ref:id@sha256}). Rejects whitespace, control characters,
     * and unversioned or raw secret values.
     *
     * @param ref candidate reference value
     * @throws IllegalArgumentException if malformed or lacking immutable version anchor
     */
    private static void requireImmutableRef(String ref) {
        requireOpaqueToken(ref, "environmentRef");
        for (int i = 0; i < ref.length(); i++) {
            char c = ref.charAt(i);
            if (Character.isWhitespace(c)) {
                throw new IllegalArgumentException("environmentRef must not contain whitespace");
            }
        }
        int colon = ref.indexOf(':');
        int at = ref.lastIndexOf('@');
        if (colon <= 0 || at <= colon + 1 || at >= ref.length() - 1) {
            throw new IllegalArgumentException(
                    "environmentRef must use immutable versioned reference form '<scheme>:<id>@<version>'");
        }
    }

    /**
     * Validates and defensively copies a non-empty list of distinct grants bound to {@code workspace}.
     *
     * @param workspace owning workspace reference
     * @param grants candidate grant list
     * @return unmodifiable copy
     * @throws NullPointerException if {@code workspace}, {@code grants}, or any element is null
     * @throws IllegalArgumentException if empty, oversized, mismatched workspace, or duplicate subtree
     */
    static List<Grant> validateAndCopyGrants(WorkspaceRef workspace, List<Grant> grants) {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(grants, "grants");
        if (grants.isEmpty() || grants.size() > MAX_GRANTS) {
            throw new IllegalArgumentException("grants count must be 1.." + MAX_GRANTS);
        }
        List<Grant> copy = new ArrayList<>(grants.size());
        Set<FileRef> seen = new HashSet<>(grants.size());
        for (Grant g : grants) {
            Objects.requireNonNull(g, "grant");
            if (!g.subtree().workspace().equals(workspace)) {
                throw new IllegalArgumentException("grant subtree workspace must match spec workspace");
            }
            if (!seen.add(g.subtree())) {
                throw new IllegalArgumentException("duplicate grant subtree");
            }
            copy.add(g);
        }
        return List.copyOf(copy);
    }

    /**
     * Validates and defensively copies a list of {@link Requirement} records with at most one entry
     * per {@link Feature}.
     *
     * @param requirements candidate requirement list
     * @return unmodifiable copy preserving input order
     * @throws NullPointerException if {@code requirements} or any element is null
     * @throws IllegalArgumentException if duplicate {@link Feature} entries appear
     */
    static List<Requirement> validateAndCopyUniqueRequirements(List<Requirement> requirements) {
        Objects.requireNonNull(requirements, "requirements");
        EnumSet<Feature> seen = EnumSet.noneOf(Feature.class);
        List<Requirement> copy = new ArrayList<>(requirements.size());
        for (Requirement req : requirements) {
            Objects.requireNonNull(req, "requirement");
            if (!seen.add(req.feature())) {
                throw new IllegalArgumentException("duplicate requirement for feature " + req.feature().name());
            }
            copy.add(req);
        }
        return List.copyOf(copy);
    }

    /**
     * Validates a canonical value string for {@code feature} per the Sandbox admission contract.
     *
     * @param feature policy feature axis
     * @param value candidate canonical value string
     * @return validated canonical value
     * @throws NullPointerException if {@code feature} or {@code value} is null
     * @throws IllegalArgumentException if {@code value} violates the feature's canonical grammar
     */
    static String requireFeatureValue(Feature feature, String value) {
        Objects.requireNonNull(feature, "feature");
        Objects.requireNonNull(value, "value");
        return switch (feature) {
            case MEMORY, DISK, VRAM, PIDS -> {
                parseCanonicalPositiveLong(value, feature.name());
                yield value;
            }
            case WALL -> {
                long ms = parseCanonicalPositiveLong(value, "WALL");
                if (ms > MAX_DURATION_MILLIS) {
                    throw new IllegalArgumentException("WALL exceeds 24 hours (" + MAX_DURATION_MILLIS + " ms)");
                }
                yield value;
            }
            case CPU -> {
                validateCpuQuota(value);
                yield value;
            }
            case GPU -> requireId(value, "GPU");
            case NETWORK -> {
                if ("deny".equals(value)) {
                    yield value;
                }
                if (value.startsWith("profile/") && value.length() == "profile/".length() + 64) {
                    requireHex64(value.substring("profile/".length()), "NETWORK profile digest");
                    yield value;
                }
                throw new IllegalArgumentException("NETWORK value must be 'deny' or 'profile/<sha256>'");
            }
            case FILESYSTEM, TOOL_IDENTITY, EXEC_ALLOWLIST, ENVIRONMENT ->
                    requireHex64(value, feature.name());
            case PROCESS_TREE, REUSE -> {
                if (!"required".equals(value)) {
                    throw new IllegalArgumentException(feature.name() + " value must be 'required'");
                }
                yield value;
            }
        };
    }

    /**
     * Parses a canonical positive signed 64-bit decimal integer with no whitespace, sign prefix,
     * or leading zeroes.
     *
     * @param value decimal string
     * @param field logical field name
     * @return parsed positive {@code long}
     * @throws IllegalArgumentException if malformed, zero, negative, or overflowing signed 64-bit long
     */
    static long parseCanonicalPositiveLong(String value, String field) {
        if (value.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be empty");
        }
        if (value.charAt(0) < '1' || value.charAt(0) > '9') {
            throw new IllegalArgumentException(
                    field + " must be a canonical positive integer without leading zeroes or signs");
        }
        for (int i = 1; i < value.length(); i++) {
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
     * Validates a canonical CPU quota string {@code quota/period} in microseconds where both are
     * canonical positive longs and {@code period} is within {@code [1000, 1000000]}.
     *
     * @param value candidate CPU quota string
     * @throws IllegalArgumentException if malformed or period is out of range
     */
    private static void validateCpuQuota(String value) {
        int slash = value.indexOf('/');
        if (slash <= 0 || slash >= value.length() - 1 || value.indexOf('/', slash + 1) >= 0) {
            throw new IllegalArgumentException("CPU value must be '<quota>/<period>'");
        }
        String quotaPart = value.substring(0, slash);
        String periodPart = value.substring(slash + 1);
        parseCanonicalPositiveLong(quotaPart, "CPU quota");
        long period = parseCanonicalPositiveLong(periodPart, "CPU period");
        if (period < 1_000L || period > 1_000_000L) {
            throw new IllegalArgumentException("CPU period must be within 1000..1000000 microseconds");
        }
    }

    /**
     * Computes the SHA-256 hex digest of framed, unsigned-UTF-8-sorted allowed environment keys.
     *
     * @param keys validated allowed environment key set
     * @return lowercase 64-character SHA-256 hex digest
     */
    static String environmentKeysDigest(Set<String> keys) {
        List<byte[]> sorted = new ArrayList<>(keys.size());
        for (String key : keys) {
            sorted.add(key.getBytes(StandardCharsets.UTF_8));
        }
        sorted.sort(Arrays::compareUnsigned);
        FrameWriter out = new FrameWriter();
        out.writeU32(sorted.size());
        for (byte[] keyBytes : sorted) {
            out.writeBytes(keyBytes);
        }
        return sha256Hex(out.toByteArray());
    }

    /**
     * Verifies every UTF-16 code unit forms a valid Unicode scalar value and contains no ISO
     * control characters.
     *
     * @param value text to inspect
     * @param field logical field name
     * @throws IllegalArgumentException if unpaired surrogate or control character is present
     */
    static void checkValidScalarsNoControls(String value, String field) {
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
     * @return UTF-8 bytes
     * @throws IllegalArgumentException if malformed or unmappable
     */
    static byte[] encodeStrictUtf8(String value, String field) {
        CharsetEncoder encoder =
                StandardCharsets.UTF_8
                        .newEncoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            ByteBuffer buf = encoder.encode(CharBuffer.wrap(value));
            byte[] out = new byte[buf.remaining()];
            buf.get(out);
            return out;
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException(field + " is not valid UTF-8");
        }
    }

    /**
     * Decodes strict UTF-8 bytes using a reporting decoder.
     *
     * @param bytes UTF-8 bytes
     * @param field logical field name
     * @return decoded string
     * @throws IllegalArgumentException if malformed UTF-8
     */
    static String decodeStrictUtf8(byte[] bytes, String field) {
        CharsetDecoder decoder =
                StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException(field + " contains malformed UTF-8");
        }
    }

    /**
     * Computes lowercase SHA-256 hex for {@code bytes}.
     *
     * @param bytes input bytes
     * @return 64-character lowercase SHA-256 hex digest
     */
    static String sha256Hex(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Encodes a {@link FileRef} using WS-A length-prefixed big-endian framing.
     *
     * @param ref validated file reference
     * @return canonical encoded bytes
     */
    static byte[] encodeFileRef(FileRef ref) {
        FrameWriter out = new FrameWriter();
        out.writeFileRef(ref);
        return out.toByteArray();
    }

    /**
     * Big-endian WS-A framing buffer used for deterministic digest calculations.
     */
    static final class FrameWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(256);

        /** Creates an empty framing buffer. */
        FrameWriter() {}

        /**
         * Writes an unsigned 8-bit integer.
         *
         * @param value value in {@code 0..255}
         */
        void writeU8(int value) {
            out.write(value & 0xFF);
        }

        /**
         * Writes a boolean as a single 0/1 byte.
         *
         * @param value boolean flag
         */
        void writeBool(boolean value) {
            out.write(value ? 1 : 0);
        }

        /**
         * Writes a big-endian unsigned 32-bit length or count.
         *
         * @param value non-negative 32-bit integer
         */
        void writeU32(int value) {
            if (value < 0) {
                throw new IllegalArgumentException("u32 value must be non-negative");
            }
            out.write((value >>> 24) & 0xFF);
            out.write((value >>> 16) & 0xFF);
            out.write((value >>> 8) & 0xFF);
            out.write(value & 0xFF);
        }

        /**
         * Writes a big-endian signed 64-bit integer.
         *
         * @param value signed 64-bit value
         */
        void writeI64(long value) {
            out.write((int) ((value >>> 56) & 0xFF));
            out.write((int) ((value >>> 48) & 0xFF));
            out.write((int) ((value >>> 40) & 0xFF));
            out.write((int) ((value >>> 32) & 0xFF));
            out.write((int) ((value >>> 24) & 0xFF));
            out.write((int) ((value >>> 16) & 0xFF));
            out.write((int) ((value >>> 8) & 0xFF));
            out.write((int) (value & 0xFF));
        }

        /**
         * Writes raw bytes without a length prefix.
         *
         * @param raw byte array
         */
        void writeRaw(byte[] raw) {
            out.writeBytes(raw);
        }

        /**
         * Writes a u32 byte-length prefix followed by raw bytes.
         *
         * @param bytes payload bytes
         */
        void writeBytes(byte[] bytes) {
            writeU32(bytes.length);
            out.writeBytes(bytes);
        }

        /**
         * Writes a u32-framed strict UTF-8 string.
         *
         * @param value string to encode
         */
        void writeString(String value) {
            byte[] utf8 = encodeStrictUtf8(value, "framedString");
            writeU32(utf8.length);
            out.writeBytes(utf8);
        }

        /**
         * Writes a {@link TargetRef} as three framed strings.
         *
         * @param target target reference
         */
        void writeTarget(TargetRef target) {
            writeString(target.deviceId());
            writeString(target.applicationId());
            writeString(target.instanceId());
        }

        /**
         * Writes a {@link WorkspaceRef} as target, workspace ID, and i64 generation.
         *
         * @param ref workspace reference
         */
        void writeWorkspaceRef(WorkspaceRef ref) {
            writeTarget(ref.target());
            writeString(ref.workspaceId());
            writeI64(ref.generation());
        }

        /**
         * Writes a {@link FileRef} as workspace ref, area name, and framed segment list.
         *
         * @param fileRef file reference
         */
        void writeFileRef(FileRef fileRef) {
            writeWorkspaceRef(fileRef.workspace());
            writeString(fileRef.area().name());
            writeU32(fileRef.segments().size());
            for (String seg : fileRef.segments()) {
                writeString(seg);
            }
        }

        /**
         * Writes a {@link BlobRef} as framed algorithm, digest, and i64 length.
         *
         * @param blob blob reference
         */
        void writeBlobRef(BlobRef blob) {
            writeString(blob.algorithm());
            writeString(blob.digest());
            writeI64(blob.length());
        }

        /**
         * Returns the accumulated framed byte array.
         *
         * @return framed bytes
         */
        byte[] toByteArray() {
            return out.toByteArray();
        }
    }
}
