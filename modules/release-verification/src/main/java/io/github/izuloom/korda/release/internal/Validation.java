package io.github.izuloom.korda.release.internal;

import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.ScenarioKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shared validation, ordering, and arithmetic helpers for the release verification domain types.
 */
public final class Validation {

    /** Maximum permitted UTF-8 byte length of a bounded scalar string. */
    public static final int MAX_SCALAR_BYTES = 65_536;

    /** Maximum permitted path segment depth. */
    public static final int MAX_PATH_DEPTH = 64;

    /** Maximum permitted cumulative iteration or admitted operation count. */
    public static final long MAX_OPERATIONS = 1_000_000_000L;

    /** Maximum permitted operations per second rate. */
    public static final int MAX_RATE_PER_SECOND = 1_000_000;

    /** Maximum permitted worker parallelism. */
    public static final int MAX_WORKERS = 256;

    /** Maximum permitted rate shortfall tolerance in parts per million. */
    public static final int MAX_TOLERANCE_PPM = 100_000;

    /** Minimum permitted total run deadline (1 millisecond). */
    public static final Duration MIN_DEADLINE = Duration.ofMillis(1);

    /** Maximum permitted total run deadline (24 hours). */
    public static final Duration MAX_DEADLINE = Duration.ofHours(24);

    /** Maximum number of retained findings per Evidence record. */
    public static final int MAX_EVIDENCE_FINDINGS = 100;

    /** Exact set of the eleven Settings component names. */
    public static final Set<String> SETTINGS_KEYS = Set.of(
            "mode",
            "level",
            "iterations",
            "duration",
            "parallelism",
            "ratePerSecond",
            "tolerancePpm",
            "opTimeout",
            "deadline",
            "seed",
            "resources");

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}");
    private static final Pattern SHA256_PATTERN = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern COMMIT_PATTERN = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");
    private static final Pattern TOOL_VERSION_PATTERN = Pattern.compile("[!-~]{1,128}");
    private static final Pattern ORIGIN_PATTERN =
            Pattern.compile("(defaults|annotation|profile|override)(/(level|once|absent))?");
    private static final Pattern UNIT_PATTERN = Pattern.compile("[!-~]{1,128}");

    /** Prevents instantiation of this stateless validation utility. */
    private Validation() {}

    /**
     * Returns the fixed cumulative operation count defined by REL-1.2 for the given level.
     *
     * @param level non-null level constant
     * @return cumulative operation count
     */
    public static long levelCount(Level level) {
        Objects.requireNonNull(level, "level");
        return switch (level) {
            case VERY_LOW -> 5_000L;
            case LOW -> 10_000L;
            case NORMAL -> 50_000L;
            case HIGH -> 100_000L;
            case VERY_HIGH -> 1_000_000L;
        };
    }

    /**
     * Validates that a string matches the REL-1.1 identifier syntax {@code [a-zA-Z0-9][a-zA-Z0-9._-]{0,127}}.
     *
     * @param value candidate identifier
     * @param name field name for diagnostics
     * @return the validated identifier
     */
    public static String requireIdentifier(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!IDENTIFIER_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid identifier for " + name);
        }
        return value;
    }

    /**
     * Validates that a string is a lowercase 64-character hexadecimal SHA-256 digest.
     *
     * @param value candidate digest
     * @param name field name for diagnostics
     * @return the validated digest
     */
    public static String requireSha256(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!SHA256_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid SHA-256 digest for " + name);
        }
        return value;
    }

    /**
     * Validates that a string is a lowercase 40- or 64-character hexadecimal Git commit identifier.
     *
     * @param value candidate commit hash
     * @param name field name for diagnostics
     * @return the validated commit hash
     */
    public static String requireCommit(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!COMMIT_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid commit identifier for " + name);
        }
        return value;
    }

    /**
     * Validates that a string is a 1 to 128 character printable ASCII tool version excluding spaces.
     *
     * @param value candidate tool version
     * @param name field name for diagnostics
     * @return the validated tool version
     */
    public static String requireToolVersion(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!TOOL_VERSION_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid toolVersion for " + name);
        }
        return value;
    }

    /**
     * Validates a unit identifier token (1 to 128 printable ASCII characters excluding spaces).
     *
     * @param value candidate unit token
     * @param name field name for diagnostics
     * @return the validated unit token
     */
    public static String requireUnit(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!UNIT_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid unit for " + name);
        }
        return value;
    }

    /**
     * Validates a bounded Unicode string free of unpaired surrogates and within {@link #MAX_SCALAR_BYTES}.
     *
     * @param value candidate string
     * @param name field name for diagnostics
     * @return the validated string
     */
    public static String requireBoundedUnicode(String value, String name) {
        Objects.requireNonNull(value, name);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException("Unpaired high surrogate in " + name);
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException("Unpaired low surrogate in " + name);
            }
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_SCALAR_BYTES) {
            throw new IllegalArgumentException("Scalar exceeds 64 KiB UTF-8 limit for " + name);
        }
        return value;
    }

    /**
     * Validates a normalized, nonempty relative POSIX path with no traversal, empty, dot, parent, or
     * backslash segments and depth within {@link #MAX_PATH_DEPTH}.
     *
     * @param path candidate path
     * @param name field name for diagnostics
     * @return the validated relative POSIX path
     */
    public static String requireRelativePosixPath(String path, String name) {
        requireBoundedUnicode(path, name);
        if (path.isEmpty() || path.startsWith("/") || path.endsWith("/") || path.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Invalid relative POSIX path for " + name);
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Control character in path for " + name);
            }
        }
        if (path.contains("${")) {
            throw new IllegalArgumentException("Property substitution forbidden in " + name);
        }
        String[] segments = path.split("/", -1);
        if (segments.length > MAX_PATH_DEPTH) {
            throw new IllegalArgumentException("Path exceeds maximum depth 64 for " + name);
        }
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new IllegalArgumentException("Invalid path segment in " + name);
            }
        }
        return path;
    }

    /**
     * Validates an immutable three-part Maven coordinate {@code group:artifact:version}, rejecting
     * substitutions, dynamic versions, and snapshots.
     *
     * @param gav candidate coordinate string
     * @return the validated coordinate string
     */
    public static String requireImmutableGav(String gav) {
        requireBoundedUnicode(gav, "gav");
        if (gav.contains("${") || gav.indexOf('\\') >= 0 || gav.indexOf('/') >= 0) {
            throw new IllegalArgumentException("Invalid characters or substitution in gav");
        }
        String[] parts = gav.split(":", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("GAV must have exactly three colon-separated parts");
        }
        for (String part : parts) {
            if (part.isEmpty()) {
                throw new IllegalArgumentException("Empty coordinate component in gav");
            }
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c <= 0x20 || c >= 0x7F || c == '$' || c == '*' || c == '?') {
                    throw new IllegalArgumentException("Invalid character in gav component");
                }
            }
        }
        String version = parts[2];
        String upper = version.toUpperCase(Locale.ROOT);
        if (upper.endsWith("-SNAPSHOT")
                || upper.equals("LATEST")
                || upper.equals("RELEASE")
                || upper.startsWith("LATEST.")
                || version.indexOf('+') >= 0
                || version.indexOf('[') >= 0
                || version.indexOf(']') >= 0
                || version.indexOf('(') >= 0
                || version.indexOf(')') >= 0
                || version.indexOf(',') >= 0) {
            throw new IllegalArgumentException("Dynamic or snapshot version forbidden in gav");
        }
        return gav;
    }

    /**
     * Validates an optional artifact classifier (either empty string or REL-1.1 identifier).
     *
     * @param classifier candidate classifier string
     * @return the validated classifier
     */
    public static String requireClassifier(String classifier) {
        Objects.requireNonNull(classifier, "classifier");
        if (classifier.isEmpty()) {
            return classifier;
        }
        return requireIdentifier(classifier, "classifier");
    }

    /**
     * Validates an origin token string in {@link io.github.izuloom.korda.release.Resolved}.
     *
     * @param token candidate origin token
     * @param fieldName Settings field name
     * @return the validated token
     */
    public static String requireOriginToken(String token, String fieldName) {
        Objects.requireNonNull(token, "origin[" + fieldName + "]");
        if (!ORIGIN_PATTERN.matcher(token).matches()) {
            throw new IllegalArgumentException("Invalid origin token for " + fieldName + ": " + token);
        }
        return token;
    }

    /**
     * Compares two strings in unsigned UTF-8 byte lexicographic order.
     *
     * @param a first non-null string
     * @param b second non-null string
     * @return negative, zero, or positive integer per unsigned UTF-8 byte order
     */
    public static int compareUtf8(String a, String b) {
        Objects.requireNonNull(a, "a");
        Objects.requireNonNull(b, "b");
        return Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Compares two scenario keys by {@code id} then {@code target} in unsigned UTF-8 byte order.
     *
     * @param a first scenario key
     * @param b second scenario key
     * @return negative, zero, or positive integer per unsigned UTF-8 byte order
     */
    public static int compareScenarioKey(ScenarioKey a, ScenarioKey b) {
        int cmp = compareUtf8(a.id(), b.id());
        return cmp != 0 ? cmp : compareUtf8(a.target(), b.target());
    }

    /**
     * Copies a set of identifiers into an unmodifiable snapshot, validating every element.
     *
     * @param input source set
     * @param name field name for diagnostics
     * @param requireNonEmpty whether an empty set must be rejected
     * @return unmodifiable copy of validated identifiers
     */
    public static Set<String> copyIdentifierSet(Set<String> input, String name, boolean requireNonEmpty) {
        Objects.requireNonNull(input, name);
        LinkedHashSet<String> copy = new LinkedHashSet<>(input.size());
        for (String item : input) {
            copy.add(requireIdentifier(item, name + " element"));
        }
        if (requireNonEmpty && copy.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
        return Collections.unmodifiableSet(copy);
    }

    /**
     * Copies a list into an unmodifiable snapshot, rejecting null list or null elements with
     * {@link NullPointerException}.
     *
     * @param input source list
     * @param name field name for diagnostics
     * @param <T> element type
     * @return unmodifiable copy preserving element order
     */
    public static <T> List<T> copyList(List<T> input, String name) {
        Objects.requireNonNull(input, name);
        return List.copyOf(input);
    }

    /**
     * Copies a map into an unmodifiable snapshot, rejecting null map, null keys, or null values with
     * {@link NullPointerException}.
     *
     * @param input source map
     * @param name field name for diagnostics
     * @param <K> key type
     * @param <V> value type
     * @return unmodifiable copy preserving entry iteration order
     */
    public static <K, V> Map<K, V> copyMap(Map<K, V> input, String name) {
        Objects.requireNonNull(input, name);
        LinkedHashMap<K, V> copy = new LinkedHashMap<>(input.size());
        for (Map.Entry<K, V> entry : input.entrySet()) {
            K k = Objects.requireNonNull(entry.getKey(), name + " key");
            V v = Objects.requireNonNull(entry.getValue(), name + " value");
            copy.put(k, v);
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Converts a nonnegative duration to exact nanoseconds, throwing {@link IllegalArgumentException}
     * on arithmetic overflow.
     *
     * @param duration nonnegative duration
     * @param name field name for diagnostics
     * @return duration in nanoseconds
     */
    public static long toNanosChecked(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isNegative()) {
            throw new IllegalArgumentException("Negative duration for " + name);
        }
        try {
            return Math.addExact(Math.multiplyExact(duration.getSeconds(), 1_000_000_000L), duration.getNano());
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("Duration overflow for " + name, ex);
        }
    }

    /**
     * Computes {@code ceil(count * 1_000_000_000 / rate)} without intermediate overflow.
     *
     * @param count positive operation count
     * @param rate positive rate in operations per second
     * @return minimum duration in nanoseconds
     */
    public static long ceilCountNanos(long count, int rate) {
        if (count <= 0 || rate <= 0) {
            throw new IllegalArgumentException("PLAN_RANGE: non-positive count or rate");
        }
        try {
            long q = count / rate;
            long r = count % rate;
            long secNanos = Math.multiplyExact(q, 1_000_000_000L);
            long remNum = Math.multiplyExact(r, 1_000_000_000L);
            long remNanos = Math.addExact(remNum, rate - 1L) / rate;
            return Math.addExact(secNanos, remNanos);
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("PLAN_RANGE: duration overflow for count and rate", ex);
        }
    }

    /**
     * Computes {@code ceil(durationNanos * rate / 1_000_000_000)} using exact quotient and remainder
     * arithmetic without multiplying nanoseconds directly by rate.
     *
     * @param duration positive duration
     * @param rate positive rate in operations per second
     * @return upper bound on admitted operations
     */
    public static long ceilDurationCount(Duration duration, int rate) {
        Objects.requireNonNull(duration, "duration");
        if (duration.isNegative() || duration.isZero() || rate <= 0) {
            throw new IllegalArgumentException("PLAN_RANGE: non-positive duration or rate");
        }
        try {
            long fromSeconds = Math.multiplyExact(duration.getSeconds(), (long) rate);
            long nanoProd = Math.multiplyExact((long) duration.getNano(), (long) rate);
            long fromNanos = Math.addExact(nanoProd, 999_999_999L) / 1_000_000_000L;
            return Math.addExact(fromSeconds, fromNanos);
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("PLAN_RANGE: operation count overflow for duration and rate", ex);
        }
    }

    /**
     * Validates mode-specific invariants and numeric ranges for a Settings tuple.
     *
     * @param mode execution mode
     * @param level workload level
     * @param iterations optional explicit iteration target
     * @param duration optional duration target
     * @param parallelism worker count
     * @param ratePerSecond optional pacing rate
     * @param tolerancePpm bucket tolerance in ppm
     * @param opTimeout per-operation timeout
     * @param deadline total run deadline
     */
    public static void validateSettings(
            Mode mode,
            Level level,
            java.util.OptionalLong iterations,
            java.util.Optional<Duration> duration,
            int parallelism,
            java.util.OptionalInt ratePerSecond,
            int tolerancePpm,
            Duration opTimeout,
            Duration deadline) {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(iterations, "iterations");
        Objects.requireNonNull(duration, "duration");
        Objects.requireNonNull(ratePerSecond, "ratePerSecond");
        Objects.requireNonNull(opTimeout, "opTimeout");
        Objects.requireNonNull(deadline, "deadline");

        if (parallelism < 1 || parallelism > MAX_WORKERS) {
            throw new IllegalArgumentException("parallelism out of range 1..256: " + parallelism);
        }
        if (tolerancePpm < 0 || tolerancePpm > MAX_TOLERANCE_PPM) {
            throw new IllegalArgumentException("tolerancePpm out of range 0..100000: " + tolerancePpm);
        }
        if (deadline.compareTo(MIN_DEADLINE) < 0 || deadline.compareTo(MAX_DEADLINE) > 0) {
            throw new IllegalArgumentException("deadline out of range PT0.001S..PT24H: " + deadline);
        }
        if (opTimeout.isNegative() || opTimeout.isZero() || opTimeout.compareTo(deadline) > 0) {
            throw new IllegalArgumentException("opTimeout must be positive and at most deadline");
        }
        if (ratePerSecond.isPresent()) {
            int r = ratePerSecond.getAsInt();
            if (r < 1 || r > MAX_RATE_PER_SECOND) {
                throw new IllegalArgumentException("ratePerSecond out of range 1..1000000: " + r);
            }
        } else if (tolerancePpm != 0) {
            throw new IllegalArgumentException("tolerancePpm must be 0 when ratePerSecond is absent");
        }
        if (iterations.isPresent()) {
            long it = iterations.getAsLong();
            if (it < 1L || it > MAX_OPERATIONS) {
                throw new IllegalArgumentException("iterations out of range 1..1000000000: " + it);
            }
        }
        if (duration.isPresent()) {
            Duration d = duration.get();
            if (d.isNegative() || d.isZero() || d.compareTo(MAX_DEADLINE) > 0) {
                throw new IllegalArgumentException("duration must be positive and at most 24h: " + d);
            }
            if (d.compareTo(deadline) > 0) {
                throw new IllegalArgumentException("duration must not exceed deadline");
            }
        }

        switch (mode) {
            case ONCE -> {
                if (duration.isPresent()) {
                    throw new IllegalArgumentException("ONCE mode forbids duration");
                }
                if (parallelism != 1) {
                    throw new IllegalArgumentException("ONCE mode requires parallelism 1");
                }
                if (ratePerSecond.isPresent()) {
                    throw new IllegalArgumentException("ONCE mode forbids ratePerSecond");
                }
                if (iterations.isPresent() && iterations.getAsLong() != 1L) {
                    throw new IllegalArgumentException("ONCE mode requires iterations 1 when present");
                }
            }
            case COUNT -> {
                if (duration.isPresent()) {
                    throw new IllegalArgumentException("COUNT mode forbids duration");
                }
            }
            case DURATION -> {
                if (iterations.isPresent()) {
                    throw new IllegalArgumentException("DURATION mode forbids iterations");
                }
                if (duration.isEmpty()) {
                    throw new IllegalArgumentException("DURATION mode requires duration");
                }
            }
            case BOTH -> {
                if (duration.isEmpty()) {
                    throw new IllegalArgumentException("BOTH mode requires duration");
                }
            }
        }
    }

    /**
     * Sanitizes a diagnostic detail string by collapsing control characters and bounding length to
     * {@link #MAX_SCALAR_BYTES}.
     *
     * @param value raw text
     * @return sanitized bounded text
     */
    public static String sanitizeTokenText(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(value.length(), 256));
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 0x20 && c < 0x7F) {
                sb.append(c);
            } else if (c == '\n' || c == '\r' || c == '\t') {
                sb.append(' ');
            }
            if (sb.length() >= 1024) {
                break;
            }
        }
        return sb.toString().trim();
    }
}
