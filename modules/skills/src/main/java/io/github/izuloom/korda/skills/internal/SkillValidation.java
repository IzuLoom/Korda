package io.github.izuloom.korda.skills.internal;

import io.github.izuloom.korda.skills.Manifest;
import io.github.izuloom.korda.skills.Scope;
import io.github.izuloom.korda.skills.SkillError;
import io.github.izuloom.korda.skills.SkillFile;
import io.github.izuloom.korda.skills.SkillId;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Shared input validation, defensive copying, canonical JSON encoding, and SHA-256 helpers for
 * Korda skills value types and catalog internals.
 */
public final class SkillValidation {
    /** Maximum byte length of a single path segment. */
    public static final int MAX_PATH_SEGMENT_BYTES = 255;

    /** Maximum byte length of a complete canonical relative path. */
    public static final int MAX_PATH_TOTAL_BYTES = 1_024;

    /** Maximum length of a valid skill name in ASCII characters. */
    public static final int MAX_SKILL_NAME_LENGTH = 64;

    /** Maximum number of Unicode scalar values in a skill description. */
    public static final int MAX_DESCRIPTION_SCALARS = 1_024;

    /** Maximum number of Unicode scalar values in a compatibility constraint. */
    public static final int MAX_COMPATIBILITY_SCALARS = 500;

    /** Maximum number of entries in frontmatter metadata. */
    public static final int MAX_METADATA_ENTRIES = 64;

    /** Maximum UTF-8 byte length of a frontmatter metadata key. */
    public static final int MAX_METADATA_KEY_BYTES = 128;

    /** Maximum UTF-8 byte length of a frontmatter metadata value. */
    public static final int MAX_METADATA_VALUE_BYTES = 1_024;

    private static final HexFormat LOWER_HEX = HexFormat.of();

    private static final Set<String> RESERVED_DEVICE_NAMES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    );

    /** Prevents instantiation of this stateless validation utility. */
    private SkillValidation() {
        throw new AssertionError("No instances");
    }

    /**
     * Validates a required non-blank identity or metadata string containing no control characters
     * or unpaired UTF-16 surrogates.
     *
     * @param value candidate string value
     * @param fieldName diagnostic label for the field
     * @return the validated input string
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is blank, contains ISO control characters,
     *     or contains unpaired surrogates
     */
    public static String requireIdentityField(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName);
        if (value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        requireNoControlOrUnpairedSurrogates(value, fieldName, false);
        return value;
    }

    /**
     * Validates a skill name according to HNS-01: 1 to 64 ASCII lowercase alphanumerics separated
     * by single interior hyphens.
     *
     * @param name candidate skill name
     * @return the validated skill name
     * @throws NullPointerException if {@code name} is null
     * @throws IllegalArgumentException if {@code name} violates the HNS-01 skill name grammar
     */
    public static String requireSkillName(String name) {
        Objects.requireNonNull(name, "name");
        if (!isValidSkillName(name)) {
            throw new IllegalArgumentException("name must be 1-64 lowercase ASCII alphanumerics with single interior hyphens");
        }
        return name;
    }

    /**
     * Returns whether the given string satisfies the HNS-01 skill name grammar.
     *
     * @param name candidate skill name
     * @return {@code true} when {@code name} is 1 to 64 ASCII lowercase alphanumerics with single
     *     interior hyphens
     */
    public static boolean isValidSkillName(String name) {
        if (name == null || name.isEmpty() || name.length() > MAX_SKILL_NAME_LENGTH) {
            return false;
        }
        boolean previousHyphen = false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean alnum = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (alnum) {
                previousHyphen = false;
            } else if (c == '-') {
                if (i == 0 || i == name.length() - 1 || previousHyphen) {
                    return false;
                }
                previousHyphen = true;
            } else {
                return false;
            }
        }
        return true;
    }

    /**
     * Validates a lowercase 64-character hexadecimal SHA-256 digest string.
     *
     * @param hex candidate digest string
     * @param fieldName diagnostic label for the field
     * @return the validated digest string
     * @throws NullPointerException if {@code hex} is null
     * @throws IllegalArgumentException if {@code hex} is not 64 lowercase hexadecimal characters
     */
    public static String requireSha256Hex(String hex, String fieldName) {
        Objects.requireNonNull(hex, fieldName);
        if (hex.length() != 64) {
            throw new IllegalArgumentException(fieldName + " must be 64 lowercase hex characters");
        }
        for (int i = 0; i < 64; i++) {
            char c = hex.charAt(i);
            boolean valid = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!valid) {
                throw new IllegalArgumentException(fieldName + " must contain only lowercase hex characters");
            }
        }
        return hex;
    }

    /**
     * Validates a canonical portable relative path according to HNS-01.
     *
     * @param path candidate relative path
     * @return the validated canonical path
     * @throws NullPointerException if {@code path} is null
     * @throws IllegalArgumentException if {@code path} is empty, absolute, non-NFC, exceeds byte
     *     limits, contains forbidden characters or segments, ends in a dot, or names a reserved
     *     device
     */
    public static String requireCanonicalPath(String path) {
        Objects.requireNonNull(path, "path");
        if (path.isEmpty()) {
            throw new IllegalArgumentException("path must not be empty");
        }
        byte[] utf8 = path.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > MAX_PATH_TOTAL_BYTES) {
            throw new IllegalArgumentException("path exceeds maximum length of " + MAX_PATH_TOTAL_BYTES + " bytes");
        }
        if (!Normalizer.isNormalized(path, Normalizer.Form.NFC)) {
            throw new IllegalArgumentException("path must be NFC normalized");
        }
        if (path.charAt(0) == '/' || path.charAt(path.length() - 1) == '/') {
            throw new IllegalArgumentException("path must be relative without leading or trailing slash");
        }
        int segmentStart = 0;
        for (int i = 0; i <= path.length(); i++) {
            if (i == path.length() || path.charAt(i) == '/') {
                int len = i - segmentStart;
                if (len == 0) {
                    throw new IllegalArgumentException("path must not contain empty segments");
                }
                if (len > MAX_PATH_SEGMENT_BYTES) {
                    throw new IllegalArgumentException("path segment exceeds " + MAX_PATH_SEGMENT_BYTES + " bytes");
                }
                String segment = path.substring(segmentStart, i);
                validatePathSegment(segment);
                segmentStart = i + 1;
            }
        }
        return path;
    }

    /**
     * Validates a single canonical path segment against the portable ASCII subset, dot rules, and
     * reserved device names.
     *
     * @param segment non-empty path segment
     * @throws IllegalArgumentException if the segment violates any portable path constraint
     */
    private static void validatePathSegment(String segment) {
        if (segment.equals(".") || segment.equals("..")) {
            throw new IllegalArgumentException("path must not contain dot segments");
        }
        if (segment.charAt(segment.length() - 1) == '.') {
            throw new IllegalArgumentException("path segment must not end with a dot");
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            boolean allowed = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '.'
                    || c == '_'
                    || c == '-';
            if (!allowed) {
                throw new IllegalArgumentException("path segment contains forbidden character");
            }
        }
        int firstDot = segment.indexOf('.');
        String base = (firstDot >= 0 ? segment.substring(0, firstDot) : segment).toUpperCase(Locale.ROOT);
        if (RESERVED_DEVICE_NAMES.contains(base)) {
            throw new IllegalArgumentException("path segment uses a reserved device name");
        }
    }

    /**
     * Validates that a numeric count or revision is nonnegative.
     *
     * @param value candidate numeric value
     * @param fieldName diagnostic label for the field
     * @return the validated value
     * @throws IllegalArgumentException if {@code value} is negative
     */
    public static long requireNonNegative(long value, String fieldName) {
        if (value < 0L) {
            throw new IllegalArgumentException(fieldName + " must be nonnegative");
        }
        return value;
    }

    /**
     * Validates that an integer count is nonnegative.
     *
     * @param value candidate count
     * @param fieldName diagnostic label for the field
     * @return the validated count
     * @throws IllegalArgumentException if {@code value} is negative
     */
    public static int requireNonNegativeInt(int value, String fieldName) {
        if (value < 0) {
            throw new IllegalArgumentException(fieldName + " must be nonnegative");
        }
        return value;
    }

    /**
     * Validates a nonblank skill description bounded to 1,024 Unicode scalar values.
     *
     * @param description candidate description text
     * @return the validated description
     * @throws NullPointerException if {@code description} is null
     * @throws IllegalArgumentException if {@code description} is blank, contains NUL or unpaired
     *     surrogates, or exceeds 1,024 Unicode scalar values
     */
    public static String requireDescription(String description) {
        Objects.requireNonNull(description, "description");
        if (description.isBlank()) {
            throw new IllegalArgumentException("description must not be blank");
        }
        int scalars = countScalarsCheckingNulAndSurrogates(description, "description");
        if (scalars > MAX_DESCRIPTION_SCALARS) {
            throw new IllegalArgumentException("description exceeds " + MAX_DESCRIPTION_SCALARS + " Unicode scalar values");
        }
        return description;
    }

    /**
     * Validates an optional compatibility string bounded to 500 Unicode scalar values when present.
     *
     * @param compatibility candidate optional compatibility text
     * @return the validated optional compatibility
     * @throws NullPointerException if {@code compatibility} is null
     * @throws IllegalArgumentException if present and blank, contains NUL or unpaired surrogates,
     *     or exceeds 500 Unicode scalar values
     */
    public static Optional<String> requireCompatibility(Optional<String> compatibility) {
        Objects.requireNonNull(compatibility, "compatibility");
        if (compatibility.isPresent()) {
            String value = compatibility.get();
            if (value.isBlank()) {
                throw new IllegalArgumentException("compatibility must not be blank when present");
            }
            int scalars = countScalarsCheckingNulAndSurrogates(value, "compatibility");
            if (scalars > MAX_COMPATIBILITY_SCALARS) {
                throw new IllegalArgumentException("compatibility exceeds " + MAX_COMPATIBILITY_SCALARS + " Unicode scalar values");
            }
        }
        return compatibility;
    }

    /**
     * Validates a sanitized diagnostic message for {@link io.github.izuloom.korda.skills.SkillException}.
     *
     * @param safeMessage candidate safe diagnostic message
     * @return the validated message
     * @throws NullPointerException if {@code safeMessage} is null
     * @throws IllegalArgumentException if {@code safeMessage} is blank or contains NUL/unpaired surrogates
     */
    public static String requireSafeMessage(String safeMessage) {
        Objects.requireNonNull(safeMessage, "safeMessage");
        if (safeMessage.isBlank()) {
            throw new IllegalArgumentException("safeMessage must not be blank");
        }
        countScalarsCheckingNulAndSurrogates(safeMessage, "safeMessage");
        return safeMessage;
    }

    /**
     * Returns an unmodifiable set containing the validated string elements ordered lexically by
     * UTF-16 code unit order.
     *
     * @param values candidate set of permission identifiers
     * @param fieldName diagnostic label for the field
     * @return an unmodifiable defensively copied set in lexical order
     * @throws NullPointerException if {@code values} or any element is null
     * @throws IllegalArgumentException if any element is blank or contains control characters or
     *     unpaired surrogates
     */
    public static Set<String> canonicalSortedSet(Set<String> values, String fieldName) {
        Objects.requireNonNull(values, fieldName);
        if (values.isEmpty()) {
            return Set.of();
        }
        List<String> copy = new ArrayList<>(values.size());
        for (String item : values) {
            copy.add(requireIdentityField(item, fieldName + " element"));
        }
        Collections.sort(copy);
        LinkedHashSet<String> ordered = new LinkedHashSet<>(copy.size());
        ordered.addAll(copy);
        return Collections.unmodifiableSet(ordered);
    }

    /**
     * Returns an unmodifiable list of skill files ordered lexically by relative path, rejecting
     * null elements and duplicate paths.
     *
     * @param files candidate file list
     * @return an unmodifiable sorted list of files
     * @throws NullPointerException if {@code files} or any element is null
     * @throws IllegalArgumentException if any duplicate path is present
     */
    public static List<SkillFile> canonicalSortedFiles(List<SkillFile> files) {
        Objects.requireNonNull(files, "files");
        if (files.isEmpty()) {
            return List.of();
        }
        List<SkillFile> copy = new ArrayList<>(files.size());
        for (SkillFile file : files) {
            copy.add(Objects.requireNonNull(file, "files element"));
        }
        copy.sort(Comparator.comparing(SkillFile::path));
        for (int i = 1; i < copy.size(); i++) {
            if (copy.get(i - 1).path().equals(copy.get(i).path())) {
                throw new IllegalArgumentException("Duplicate file path in manifest");
            }
        }
        return List.copyOf(copy);
    }

    /**
     * Returns an unmodifiable copy of frontmatter metadata sorted by key, enforcing HNS-01 key,
     * value, and entry count bounds.
     *
     * @param metadata candidate metadata map
     * @return an unmodifiable sorted metadata map
     * @throws NullPointerException if {@code metadata} or any key or value is null
     * @throws IllegalArgumentException if entry count, key byte length, value byte length, empty
     *     key, NUL, or unpaired surrogate rules are violated
     */
    public static Map<String, String> canonicalMetadataMap(Map<String, String> metadata) {
        Objects.requireNonNull(metadata, "metadata");
        if (metadata.isEmpty()) {
            return Map.of();
        }
        if (metadata.size() > MAX_METADATA_ENTRIES) {
            throw new IllegalArgumentException("metadata exceeds " + MAX_METADATA_ENTRIES + " entries");
        }
        TreeMap<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, String> entry : metadata.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), "metadata key");
            String val = Objects.requireNonNull(entry.getValue(), "metadata value");
            if (key.isEmpty()) {
                throw new IllegalArgumentException("metadata key must not be empty");
            }
            countScalarsCheckingNulAndSurrogates(key, "metadata key");
            countScalarsCheckingNulAndSurrogates(val, "metadata value");
            if (key.getBytes(StandardCharsets.UTF_8).length > MAX_METADATA_KEY_BYTES) {
                throw new IllegalArgumentException("metadata key exceeds " + MAX_METADATA_KEY_BYTES + " UTF-8 bytes");
            }
            if (val.getBytes(StandardCharsets.UTF_8).length > MAX_METADATA_VALUE_BYTES) {
                throw new IllegalArgumentException("metadata value exceeds " + MAX_METADATA_VALUE_BYTES + " UTF-8 bytes");
            }
            sorted.put(key, val);
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(sorted));
    }

    /**
     * Counts Unicode scalar values while rejecting NUL bytes and unpaired UTF-16 surrogates.
     *
     * @param value string to inspect
     * @param fieldName diagnostic field label
     * @return the count of Unicode scalar values in {@code value}
     * @throws IllegalArgumentException if {@code value} contains NUL or an unpaired surrogate
     */
    public static int countScalarsCheckingNulAndSurrogates(String value, String fieldName) {
        int scalars = 0;
        int i = 0;
        int len = value.length();
        while (i < len) {
            char c = value.charAt(i);
            if (c == '\0') {
                throw new IllegalArgumentException(fieldName + " must not contain NUL");
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException(fieldName + " contains an unpaired surrogate");
                }
                i += 2;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(fieldName + " contains an unpaired surrogate");
            } else {
                i += 1;
            }
            scalars++;
        }
        return scalars;
    }

    /**
     * Checks that a string has no unpaired surrogates and no ISO control characters.
     *
     * @param value string to inspect
     * @param fieldName diagnostic field label
     * @param allowLineBreaks whether LF/CR/TAB are permitted
     * @throws IllegalArgumentException if a forbidden control character or unpaired surrogate is found
     */
    private static void requireNoControlOrUnpairedSurrogates(String value, String fieldName, boolean allowLineBreaks) {
        int i = 0;
        int len = value.length();
        while (i < len) {
            char c = value.charAt(i);
            int cp;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException(fieldName + " contains an unpaired surrogate");
                }
                cp = Character.toCodePoint(c, value.charAt(i + 1));
                i += 2;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(fieldName + " contains an unpaired surrogate");
            } else {
                cp = c;
                i += 1;
            }
            if (Character.isISOControl(cp)) {
                boolean tolerated = allowLineBreaks && (cp == '\n' || cp == '\r' || cp == '\t');
                if (!tolerated) {
                    throw new IllegalArgumentException(fieldName + " must not contain control characters");
                }
            }
        }
    }

    /**
     * Creates a fresh SHA-256 {@link MessageDigest} instance.
     *
     * @return a new SHA-256 digest
     */
    public static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Formats digest bytes as 64 lowercase hexadecimal characters.
     *
     * @param digestBytes raw digest bytes
     * @return lowercase hexadecimal encoding
     */
    public static String toLowerHex(byte[] digestBytes) {
        return LOWER_HEX.formatHex(digestBytes);
    }

    /**
     * Computes the lowercase SHA-256 hex digest of the supplied bytes.
     *
     * @param data input bytes
     * @return lowercase 64-character SHA-256 hex string
     */
    public static String sha256Hex(byte[] data) {
        return toLowerHex(newSha256().digest(data));
    }

    /**
     * Encodes a {@link Manifest} (excluding {@code digest} and {@code trustRef}) as RFC 8785
     * canonical UTF-8 JSON bytes with no BOM and no trailing newline.
     *
     * @param manifest validated manifest to serialize
     * @return RFC 8785 canonical UTF-8 bytes
     */
    public static byte[] canonicalManifestBytes(Manifest manifest) {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        boolean needComma = false;
        if (manifest.compatibility().isPresent()) {
            sb.append("\"compatibility\":");
            appendJsonString(sb, manifest.compatibility().get());
            needComma = true;
        }
        if (needComma) {
            sb.append(',');
        }
        sb.append("\"files\":[");
        List<SkillFile> files = manifest.files();
        for (int i = 0; i < files.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            SkillFile file = files.get(i);
            sb.append("{\"length\":").append(file.length()).append(",\"path\":");
            appendJsonString(sb, file.path());
            sb.append(",\"sha256\":");
            appendJsonString(sb, file.sha256());
            sb.append('}');
        }
        sb.append("],\"id\":{\"name\":");
        appendJsonString(sb, manifest.id().name());
        sb.append(",\"origin\":");
        appendJsonString(sb, manifest.id().origin());
        sb.append(",\"version\":");
        appendJsonString(sb, manifest.id().version());
        sb.append("},\"requiredPermissions\":[");
        int idx = 0;
        for (String perm : manifest.requiredPermissions()) {
            if (idx++ > 0) {
                sb.append(',');
            }
            appendJsonString(sb, perm);
        }
        sb.append("]}");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Computes the RFC 8785 canonical SHA-256 digest of a {@link Manifest}.
     *
     * @param manifest manifest to hash
     * @return lowercase 64-character SHA-256 hex digest
     */
    public static String computeManifestDigest(Manifest manifest) {
        return sha256Hex(canonicalManifestBytes(manifest));
    }

    /**
     * Hashes the HNS activation array, encoding the 64-bit grant revision as decimal text to
     * preserve precision across JSON implementations.
     *
     * @param scope caller scope
     * @param manifestDigest verified lowercase SHA-256 manifest digest
     * @param issuerNonce fresh 16-byte nonce for this issuance
     * @return lowercase 64-character SHA-256 hex digest
     */
    public static String computeScopeDigest(Scope scope, String manifestDigest, byte[] issuerNonce) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("[\"hns.activate.1\",");
        appendJsonString(sb, scope.namespace());
        sb.append(',');
        appendJsonString(sb, scope.subject());
        sb.append(",[");
        int idx = 0;
        for (String perm : scope.permissions()) {
            if (idx++ > 0) {
                sb.append(',');
            }
            appendJsonString(sb, perm);
        }
        sb.append("],");
        appendJsonString(sb, Long.toString(scope.grantRevision()));
        sb.append(',');
        appendJsonString(sb, manifestDigest);
        sb.append(',');
        appendJsonString(sb, toLowerHex(issuerNonce));
        sb.append(']');
        return sha256Hex(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Produces a safe diagnostic summary of a skill identity containing only origin, name, and
     * version.
     *
     * @param id skill identity, or null if unavailable
     * @return sanitized identifier text suitable for diagnostics
     */
    public static String safeIdSummary(SkillId id) {
        if (id == null) {
            return "<unknown>";
        }
        return id.origin() + "/" + id.name() + "@" + id.version();
    }

    /**
     * Builds a sanitized diagnostic message for a catalog error code without including paths,
     * scripts, or secrets.
     *
     * @param code stable skill error code
     * @param id optional skill identity
     * @param detail brief safe summary
     * @return sanitized diagnostic message
     */
    public static String safeDiagnostic(SkillError code, SkillId id, String detail) {
        if (id == null) {
            return code.name() + ": " + detail;
        }
        return code.name() + " [" + safeIdSummary(id) + "]: " + detail;
    }

    /**
     * Appends an RFC 8785 canonical JSON string literal to {@code sb}.
     *
     * @param sb destination buffer
     * @param value string to encode
     */
    private static void appendJsonString(StringBuilder sb, String value) {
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
                        sb.append(Character.forDigit((c >> 4) & 0xF, 16));
                        sb.append(Character.forDigit(c & 0xF, 16));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
