package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubLifecycle;
import io.github.izuloom.korda.signalr.HubValue;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.regex.Pattern;

/**
 * Shared validation, Unicode scalar checking, ASCII folding, and defensive snapshotting helpers for SR-API types.
 */
public final class ValueChecks {

    /** Minimum integral millisecond duration allowed by SR-API timing options and timeouts. */
    public static final long MIN_DURATION_MILLIS = 1L;

    /** Maximum integral millisecond duration (24 hours) allowed by SR-API timing options and timeouts. */
    public static final long MAX_DURATION_MILLIS = 86_400_000L;

    /** Maximum UTF-8 byte length for user identifiers and group names. */
    public static final int MAX_ROUTING_ID_UTF8_BYTES = 256;

    private static final Pattern ENDPOINT_PATH_PATTERN =
            Pattern.compile("(?:/[A-Za-z0-9_-]++)++");

    private static final Pattern TARGET_NAME_PATTERN =
            Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]{0,127}$");

    private static final Set<String> ALLOWED_QUERY_KEYS =
            Set.of("id", "negotiateversion", "usestatefulreconnect");

    private static final Set<String> ALLOWED_HEADER_KEYS =
            Set.of("accept", "content-type");

    private static final HubLifecycle NO_OP_LIFECYCLE = new HubLifecycle() {
        /**
         * Completes immediately without side effects when no custom lifecycle is registered.
         *
         * @param connection logical hub connection
         * @return completed observation-only stage
         */
        @Override
        public CompletionStage<Void> connected(HubConnection connection) {
            Objects.requireNonNull(connection, "connection");
            return CompletableFuture.completedStage(null);
        }

        /**
         * Completes immediately without side effects when no custom lifecycle is registered.
         *
         * @param connection logical hub connection
         * @param reason optional disconnect failure
         * @return completed observation-only stage
         */
        @Override
        public CompletionStage<Void> disconnected(HubConnection connection, Optional<HubFailure> reason) {
            Objects.requireNonNull(connection, "connection");
            Objects.requireNonNull(reason, "reason");
            return CompletableFuture.completedStage(null);
        }
    };

    /** Prevents instantiation of this static validation utility. */
    private ValueChecks() {}

    /**
     * Returns the default no-op {@link HubLifecycle} whose callbacks return completed observation-only stages.
     *
     * @return reusable no-op lifecycle handler
     */
    public static HubLifecycle noOpLifecycle() {
        return NO_OP_LIFECYCLE;
    }

    /**
     * Validates that {@code value} is non-null and contains only Unicode scalar values (no unpaired UTF-16 surrogates).
     *
     * @param value string to validate
     * @param name parameter label used in sanitized error messages
     * @return validated {@code value}
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} contains an unpaired surrogate
     */
    public static String requireScalarString(String value, String name) {
        Objects.requireNonNull(value, name);
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException(name + " contains an unpaired UTF-16 surrogate");
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(name + " contains an unpaired UTF-16 surrogate");
            }
        }
        return value;
    }

    /**
     * Validates that {@code value} is a non-null, non-empty Unicode scalar string.
     *
     * @param value string to validate
     * @param name parameter label
     * @return validated {@code value}
     */
    public static String requireNonEmptyScalarString(String value, String name) {
        requireScalarString(value, name);
        if (value.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
        return value;
    }

    /**
     * Validates that {@code value} contains only Unicode scalar values and no ISO control characters.
     *
     * @param value string to validate
     * @param name parameter label
     * @return validated {@code value}
     */
    public static String requireScalarWithoutIsoControl(String value, String name) {
        requireScalarString(value, name);
        if (containsIsoControl(value)) {
            throw new IllegalArgumentException(name + " must not contain ISO control characters");
        }
        return value;
    }

    /**
     * Validates that {@code value} is non-empty, contains only Unicode scalar values, and has no ISO control characters.
     *
     * @param value string to validate
     * @param name parameter label
     * @return validated {@code value}
     */
    public static String requireNonEmptyWithoutIsoControl(String value, String name) {
        requireNonEmptyScalarString(value, name);
        if (containsIsoControl(value)) {
            throw new IllegalArgumentException(name + " must not contain ISO control characters");
        }
        return value;
    }

    /**
     * Validates that {@code value} is a routing identifier (user ID or group name) of 1 to 256 UTF-8 bytes without
     * ISO control characters or unpaired surrogates.
     *
     * @param value routing identifier to validate
     * @param name parameter label
     * @return validated {@code value}
     */
    public static String requireRoutingId(String value, String name) {
        requireNonEmptyWithoutIsoControl(value, name);
        int utf8Length = value.getBytes(StandardCharsets.UTF_8).length;
        if (utf8Length < 1 || utf8Length > MAX_ROUTING_ID_UTF8_BYTES) {
            throw new IllegalArgumentException(name + " must be between 1 and 256 UTF-8 bytes");
        }
        return value;
    }

    /**
     * Validates that {@code message} is a safe non-empty single-line string containing only Unicode scalar values
     * and no ISO control or Unicode line-break characters.
     *
     * @param message message text to validate
     * @param name parameter label
     * @return validated {@code message}
     */
    public static String requireSafeSingleLineMessage(String message, String name) {
        requireNonEmptyScalarString(message, name);
        int len = message.length();
        for (int i = 0; i < len; i++) {
            char c = message.charAt(i);
            if (c == '\r' || c == '\n' || c == '\u0085' || c == '\u2028' || c == '\u2029'
                    || Character.isISOControl(c)) {
                throw new IllegalArgumentException(name + " must be a single line without control characters");
            }
        }
        return message;
    }

    /**
     * Validates an integral millisecond duration in the closed range {@code [1, 86_400_000]} ms.
     *
     * @param duration duration to validate
     * @param name parameter label
     * @return exact duration in milliseconds
     */
    public static long requireIntegralMillis(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        long seconds = duration.getSeconds();
        int nanos = duration.getNano();
        if (seconds < 0 || seconds > 86_400L || (nanos % 1_000_000) != 0) {
            throw new IllegalArgumentException(name + " must be an integral number of milliseconds between 1 and 86,400,000");
        }
        long millis = seconds * 1_000L + (nanos / 1_000_000L);
        if (millis < MIN_DURATION_MILLIS || millis > MAX_DURATION_MILLIS) {
            throw new IllegalArgumentException(name + " must be between 1 and 86,400,000 ms");
        }
        return millis;
    }

    /**
     * Validates that an integer option falls within the inclusive range {@code [min, max]}.
     *
     * @param value integer value to check
     * @param min minimum allowed value inclusive
     * @param max maximum allowed value inclusive
     * @param name parameter label
     * @return validated {@code value}
     */
    public static int requireRange(int value, int min, int max, String name) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
        return value;
    }

    /**
     * Validates an application-relative hub endpoint path against {@code ^/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*$}.
     *
     * @param path endpoint path to validate
     * @return validated {@code path}
     * @throws NullPointerException if the path is null
     * @throws IllegalArgumentException if the path is not a canonical hub path
     */
    public static String requireEndpointPath(String path) {
        Objects.requireNonNull(path, "path");
        if (!ENDPOINT_PATH_PATTERN.matcher(path).matches()) {
            throw new IllegalArgumentException("path does not match required hub path syntax");
        }
        return path;
    }

    /**
     * Validates a hub target name against {@code ^[A-Za-z_][A-Za-z0-9_.-]{0,127}$}.
     *
     * @param target target name to validate
     * @return validated {@code target}
     */
    public static String requireTargetName(String target) {
        Objects.requireNonNull(target, "target");
        if (!TARGET_NAME_PATTERN.matcher(target).matches()) {
            throw new IllegalArgumentException("target does not match required ASCII hub target syntax");
        }
        return target;
    }

    /**
     * Folds only ASCII uppercase letters {@code 'A'..'Z'} to lowercase {@code 'a'..'z'}, leaving all other code units intact.
     *
     * @param value non-null input string
     * @return ASCII-folded string
     */
    public static String foldAscii(String value) {
        Objects.requireNonNull(value, "value");
        int len = value.length();
        StringBuilder sb = null;
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                if (sb == null) {
                    sb = new StringBuilder(len);
                    sb.append(value, 0, i);
                }
                sb.append((char) (c + ('a' - 'A')));
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb == null ? value : sb.toString();
    }

    /**
     * Copies a {@link HubValue} list into an immutable snapshot, rejecting null lists and null elements first.
     *
     * @param values list of hub values
     * @param name parameter label
     * @return immutable list copy in iteration order
     */
    public static List<HubValue> copyHubValueList(List<HubValue> values, String name) {
        Objects.requireNonNull(values, name);
        return List.copyOf(values);
    }

    /**
     * Validates and copies a {@link HubValue.ObjectValue} field map in iteration order, enforcing null checks
     * before Unicode scalar key validation.
     *
     * @param fields field map to validate and snapshot
     * @param name parameter label
     * @return unmodifiable ordered field map copy
     * @throws NullPointerException if the map, a key or a value is null
     * @throws IllegalArgumentException if a key is malformed or equal to another key
     */
    public static Map<String, HubValue> copyHubValueMap(Map<String, HubValue> fields, String name) {
        Objects.requireNonNull(fields, name);
        LinkedHashMap<String, HubValue> copy = new LinkedHashMap<>(fields.size());
        for (Map.Entry<String, HubValue> entry : fields.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), name + " key");
            HubValue value = Objects.requireNonNull(entry.getValue(), name + " value");
            copy.put(key, value);
        }
        if (copy.size() != fields.size()) {
            throw new IllegalArgumentException("Duplicate object field name");
        }
        for (String key : copy.keySet()) {
            requireScalarString(key, name + " key");
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Validates and deep-copies {@link io.github.izuloom.korda.signalr.HubIdentity} claims in iteration order,
     * rejecting any null map, key, list, or element before checking empty keys/lists or unpaired surrogates.
     *
     * @param claims claim map to validate and copy
     * @return unmodifiable deep-copied claims map
     * @throws NullPointerException if the map or a nested reference is null
     * @throws IllegalArgumentException if a claim is malformed or claim names collide
     */
    public static Map<String, List<String>> copyAndValidateClaims(Map<String, List<String>> claims) {
        Map<String, List<String>> copy = copyStringMultiMapNonNull(claims, "claims");
        if (copy.size() != claims.size()) {
            throw new IllegalArgumentException("Duplicate claim name");
        }
        for (Map.Entry<String, List<String>> entry : copy.entrySet()) {
            requireNonEmptyScalarString(entry.getKey(), "claims key");
            List<String> values = entry.getValue();
            if (values.isEmpty()) {
                throw new IllegalArgumentException("claims value list must not be empty");
            }
            for (String value : values) {
                requireScalarString(value, "claims value");
            }
        }
        return copy;
    }

    /**
     * Copies a string set in iteration order, validating non-null container and elements first.
     *
     * @param values input set
     * @param name parameter label
     * @return unmodifiable ordered set snapshot
     */
    public static Set<String> copyNonNullStringSet(Set<String> values, String name) {
        Objects.requireNonNull(values, name);
        LinkedHashSet<String> copy = new LinkedHashSet<>(values.size());
        for (String item : values) {
            copy.add(Objects.requireNonNull(item, name + " element"));
        }
        return Collections.unmodifiableSet(copy);
    }

    /**
     * Validates {@link HubAudience} invariants on already null-checked immutable sets.
     *
     * @param kind non-null audience kind
     * @param ids immutable non-null target ID set
     * @param excludedConnectionIds immutable non-null excluded connection ID set
     */
    public static void validateAudience(HubAudience.Kind kind, Set<String> ids, Set<String> excludedConnectionIds) {
        if (kind == HubAudience.Kind.ALL) {
            if (!ids.isEmpty()) {
                throw new IllegalArgumentException("ids must be empty for HubAudience.Kind.ALL");
            }
        } else {
            if (ids.isEmpty()) {
                throw new IllegalArgumentException("ids must not be empty for " + kind);
            }
            if (kind == HubAudience.Kind.USERS || kind == HubAudience.Kind.GROUPS) {
                for (String id : ids) {
                    requireRoutingId(id, "ids element");
                }
            } else {
                for (String id : ids) {
                    requireNonEmptyScalarString(id, "ids element");
                }
            }
        }
        for (String excluded : excludedConnectionIds) {
            requireNonEmptyScalarString(excluded, "excludedConnectionIds element");
        }
    }

    /**
     * Validates an RFC 9110 HTTP method token ({@code 1*tchar}).
     *
     * @param method HTTP method string
     * @return validated {@code method}
     */
    public static String requireHttpToken(String method) {
        Objects.requireNonNull(method, "method");
        if (method.isEmpty()) {
            throw new IllegalArgumentException("method must not be empty");
        }
        for (int i = 0; i < method.length(); i++) {
            if (!isHttpTokenChar(method.charAt(i))) {
                throw new IllegalArgumentException("method contains an invalid RFC 9110 HTTP token character");
            }
        }
        return method;
    }

    /**
     * Validates an HTTP protocol version string (non-empty, Unicode scalar values, no whitespace or ISO control chars).
     *
     * @param httpVersion HTTP version string
     * @return validated {@code httpVersion}
     */
    public static String requireHttpVersion(String httpVersion) {
        requireNonEmptyWithoutIsoControl(httpVersion, "httpVersion");
        for (int i = 0; i < httpVersion.length(); i++) {
            if (Character.isWhitespace(httpVersion.charAt(i))) {
                throw new IllegalArgumentException("httpVersion must not contain whitespace");
            }
        }
        return httpVersion;
    }

    /**
     * Deep-copies a multimap of string values in iteration order, enforcing null checks on all keys, lists, and items.
     *
     * @param map input multimap
     * @param name parameter label
     * @return unmodifiable deep-copied multimap
     */
    public static Map<String, List<String>> copyStringMultiMapNonNull(Map<String, List<String>> map, String name) {
        Objects.requireNonNull(map, name);
        LinkedHashMap<String, List<String>> copy = new LinkedHashMap<>(map.size());
        for (Map.Entry<String, List<String>> entry : map.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), name + " key");
            List<String> values = Objects.requireNonNull(entry.getValue(), name + " values");
            copy.put(key, List.copyOf(values));
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Validates allowlisted query keys and Unicode scalar query values on an already copied query map.
     *
     * @param query copied query map
     * @throws IllegalArgumentException for unknown keys, repeated or absent values, or malformed text
     */
    public static void validateAllowedQuery(Map<String, List<String>> query) {
        for (Map.Entry<String, List<String>> entry : query.entrySet()) {
            String key = entry.getKey();
            if (!ALLOWED_QUERY_KEYS.contains(key)) {
                throw new IllegalArgumentException("Disallowed or non-lowercase query parameter key");
            }
            if (entry.getValue().size() != 1) {
                throw new IllegalArgumentException("Each reserved query key requires exactly one value");
            }
            requireScalarString(entry.getValue().getFirst(), "query value");
        }
    }

    /**
     * Validates allowlisted header keys and Unicode scalar header values on an already copied header map.
     *
     * @param headers copied headers map
     */
    public static void validateAllowedHeaders(Map<String, List<String>> headers) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (!ALLOWED_HEADER_KEYS.contains(key)) {
                throw new IllegalArgumentException("Disallowed or non-lowercase header name");
            }
            for (String value : entry.getValue()) {
                requireScalarString(value, "headers value");
            }
        }
    }

    /**
     * Checks whether any character in {@code value} is an ISO control character.
     *
     * @param value string to scan
     * @return {@code true} if an ISO control character is present
     */
    private static boolean containsIsoControl(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether {@code c} is an RFC 9110 HTTP token character ({@code tchar}).
     *
     * @param c character to check
     * @return {@code true} if {@code c} is a legal RFC 9110 {@code tchar}
     */
    private static boolean isHttpTokenChar(char c) {
        if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
            return true;
        }
        return switch (c) {
            case '!', '#', '$', '%', '&', '\'', '*', '+', '-', '.', '^', '_', '`', '|', '~' -> true;
            default -> false;
        };
    }
}
