package io.github.izuloom.korda.release.internal.plan;

import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.Resolved;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Pure synchronous release plan resolver implementing four-layer precedence ({@code defaults},
 * {@code annotation}, {@code profile}, {@code override}), mode normalization, per-field origin
 * tracking, floor enforcement, preflight feasibility validation, and canonical plan hashing.
 */
public final class Resolver {

    /** Prevents instantiation of this stateless plan resolver. */
    private Resolver() {}

    /**
     * Resolves a {@link ReleasePlan} for every required scenario in {@code policy}.
     *
     * @param policy protected release policy
     * @param defaults baseline default settings
     * @param annotations annotation layer overrides
     * @param profile profile layer overrides
     * @param overrides local overrides (empty in protected official runs)
     * @return immutable resolved {@link ReleasePlan}
     */
    public static ReleasePlan resolve(
            Policy policy,
            Settings defaults,
            Map<ScenarioKey, Map<String, String>> annotations,
            Map<ScenarioKey, Map<String, String>> profile,
            Map<ScenarioKey, Map<String, String>> overrides) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(defaults, "defaults");
        Objects.requireNonNull(annotations, "annotations");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(overrides, "overrides");

        validateLayerKeys(policy, annotations, "annotations");
        validateLayerKeys(policy, profile, "profile");
        validateLayerKeys(policy, overrides, "overrides");

        List<ScenarioKey> sortedKeys = new ArrayList<>(policy.required());
        sortedKeys.sort(Validation::compareScenarioKey);

        List<Resolved> resolvedList = new ArrayList<>(sortedKeys.size());
        for (ScenarioKey key : sortedKeys) {
            Resolved resolved = resolveOne(
                    policy,
                    key,
                    defaults,
                    annotations.get(key),
                    profile.get(key),
                    overrides.get(key));
            resolvedList.add(resolved);
        }

        String planDigest = CanonicalDigest.planDigest(resolvedList, policy.digest());
        return new ReleasePlan(resolvedList, policy.digest(), planDigest);
    }

    /**
     * Validates that every scenario key and every nested setting key/value in a layer map is
     * non-null and authorized by {@code policy.required()} and {@link Validation#SETTINGS_KEYS}.
     *
     * @param policy protected policy
     * @param layer layer map
     * @param layerName layer name for diagnostics
     */
    private static void validateLayerKeys(
            Policy policy, Map<ScenarioKey, Map<String, String>> layer, String layerName) {
        for (Map.Entry<ScenarioKey, Map<String, String>> entry : layer.entrySet()) {
            ScenarioKey key = Objects.requireNonNull(entry.getKey(), layerName + " key");
            Map<String, String> settingsMap = Objects.requireNonNull(entry.getValue(), layerName + " value");
            if (!policy.required().contains(key)) {
                throw new IllegalArgumentException(
                        "Unknown scenario key in " + layerName + ": " + key);
            }
            for (Map.Entry<String, String> field : settingsMap.entrySet()) {
                String fieldName = Objects.requireNonNull(field.getKey(), layerName + " field name");
                Objects.requireNonNull(field.getValue(), layerName + " field value for " + fieldName);
                if (!Validation.SETTINGS_KEYS.contains(fieldName)) {
                    throw new IllegalArgumentException(
                            "Unsupported setting key in " + layerName + ": " + fieldName);
                }
            }
        }
    }

    /**
     * Resolves one scenario key across all four precedence layers, normalizes mode-dependent
     * fields and origins, validates floor compliance, and returns the immutable {@link Resolved}.
     *
     * @param policy protected policy
     * @param key scenario key
     * @param defaults baseline defaults
     * @param annotationMap annotation overrides or null
     * @param profileMap profile overrides or null
     * @param overrideMap local overrides or null
     * @return immutable resolved scenario entry
     */
    private static Resolved resolveOne(
            Policy policy,
            ScenarioKey key,
            Settings defaults,
            Map<String, String> annotationMap,
            Map<String, String> profileMap,
            Map<String, String> overrideMap) {
        MutableState state = new MutableState(defaults);
        if (annotationMap != null && !annotationMap.isEmpty()) {
            applyLayer(state, "annotation", annotationMap);
        }
        if (profileMap != null && !profileMap.isEmpty()) {
            applyLayer(state, "profile", profileMap);
        }
        if (overrideMap != null && !overrideMap.isEmpty()) {
            applyLayer(state, "override", overrideMap);
        }

        // Normalize final mode-specific fields and origin suffixes per Rehearsal Decision #2.
        switch (state.mode) {
            case ONCE -> {
                state.iterations = OptionalLong.of(1L);
                state.iterationsOrigin = state.modeOrigin + "/once";
                state.duration = Optional.empty();
                state.durationOrigin = state.modeOrigin + "/absent";
                if (state.parallelism != 1) {
                    state.parallelism = 1;
                    state.parallelismOrigin = state.modeOrigin;
                }
                state.ratePerSecond = OptionalInt.empty();
                state.rateOrigin = state.modeOrigin + "/absent";
                if (state.tolerancePpm != 0) {
                    state.tolerancePpm = 0;
                    state.toleranceOrigin = state.modeOrigin;
                }
            }
            case COUNT -> {
                state.duration = Optional.empty();
                state.durationOrigin = state.modeOrigin + "/absent";
                if (state.iterations.isEmpty()) {
                    state.iterations = OptionalLong.of(Validation.levelCount(state.level));
                    state.iterationsOrigin = state.levelOrigin + "/level";
                }
                if (state.ratePerSecond.isEmpty()) {
                    state.rateOrigin = state.rateClearedByMode ? state.rateOrigin : "defaults/absent";
                }
            }
            case DURATION -> {
                state.iterations = OptionalLong.empty();
                state.iterationsOrigin = state.modeOrigin + "/absent";
                if (state.duration.isEmpty()) {
                    throw new IllegalArgumentException("DURATION mode requires duration for " + key);
                }
                if (state.ratePerSecond.isEmpty()) {
                    state.rateOrigin = state.rateClearedByMode ? state.rateOrigin : "defaults/absent";
                }
            }
            case BOTH -> {
                if (state.duration.isEmpty()) {
                    throw new IllegalArgumentException("BOTH mode requires duration for " + key);
                }
                if (state.iterations.isEmpty()) {
                    state.iterations = OptionalLong.of(Validation.levelCount(state.level));
                    state.iterationsOrigin = state.levelOrigin + "/level";
                }
                if (state.ratePerSecond.isEmpty()) {
                    state.rateOrigin = state.rateClearedByMode ? state.rateOrigin : "defaults/absent";
                }
            }
        }

        Settings effective = new Settings(
                state.mode,
                state.level,
                state.iterations,
                state.duration,
                state.parallelism,
                state.ratePerSecond,
                state.tolerancePpm,
                state.opTimeout,
                state.deadline,
                state.seed,
                state.resources);

        FloorValidator.validateAgainstFloor(policy, key, effective);

        Map<String, String> origins = new LinkedHashMap<>(16);
        origins.put("mode", state.modeOrigin);
        origins.put("level", state.levelOrigin);
        origins.put("iterations", state.iterationsOrigin);
        origins.put("duration", state.durationOrigin);
        origins.put("parallelism", state.parallelismOrigin);
        origins.put("ratePerSecond", state.rateOrigin);
        origins.put("tolerancePpm", state.toleranceOrigin);
        origins.put("opTimeout", state.opTimeoutOrigin);
        origins.put("deadline", state.deadlineOrigin);
        origins.put("seed", state.seedOrigin);
        origins.put("resources", state.resourcesOrigin);

        return new Resolved(key, effective, Collections.unmodifiableMap(origins));
    }

    /**
     * Applies one setting overlay layer onto transient state, clearing incompatible inherited
     * fields on mode change and rejecting contradictory explicit fields in the same layer.
     *
     * @param state mutable transient resolution state
     * @param source layer origin token ({@code annotation}, {@code profile}, or {@code override})
     * @param layer map of setting names to string values
     */
    private static void applyLayer(MutableState state, String source, Map<String, String> layer) {
        Mode targetMode = state.mode;
        boolean modeChanged = false;
        if (layer.containsKey("mode")) {
            Mode parsed = parseMode(layer.get("mode"));
            modeChanged = (parsed != state.mode);
            targetMode = parsed;
            state.mode = parsed;
            state.modeOrigin = source;
        }

        // Clear incompatible inherited fields when mode changes before applying this layer's fields.
        if (modeChanged) {
            switch (targetMode) {
                case ONCE -> {
                    state.iterations = OptionalLong.of(1L);
                    state.iterationsOrigin = source + "/once";
                    state.duration = Optional.empty();
                    state.durationOrigin = source + "/absent";
                    if (state.parallelism != 1) {
                        state.parallelism = 1;
                        state.parallelismOrigin = source;
                    }
                    state.ratePerSecond = OptionalInt.empty();
                    state.rateOrigin = source + "/absent";
                    state.rateClearedByMode = true;
                    if (state.tolerancePpm != 0) {
                        state.tolerancePpm = 0;
                        state.toleranceOrigin = source;
                    }
                }
                case COUNT -> {
                    state.duration = Optional.empty();
                    state.durationOrigin = source + "/absent";
                }
                case DURATION -> {
                    state.iterations = OptionalLong.empty();
                    state.iterationsOrigin = source + "/absent";
                }
                case BOTH -> {
                    // BOTH accepts both iterations and duration.
                }
            }
        }

        // Reject contradictory fields explicitly supplied in this layer for the effective mode.
        switch (targetMode) {
            case ONCE -> {
                if (layer.containsKey("duration")) {
                    throw new IllegalArgumentException("Contradictory duration in ONCE layer " + source);
                }
                if (layer.containsKey("ratePerSecond")) {
                    throw new IllegalArgumentException("Contradictory ratePerSecond in ONCE layer " + source);
                }
            }
            case COUNT -> {
                if (layer.containsKey("duration")) {
                    throw new IllegalArgumentException("Contradictory duration in COUNT layer " + source);
                }
            }
            case DURATION -> {
                if (layer.containsKey("iterations")) {
                    throw new IllegalArgumentException("Contradictory iterations in DURATION layer " + source);
                }
            }
            case BOTH -> {
                // Both iterations and duration allowed.
            }
        }

        if (layer.containsKey("level")) {
            state.level = parseLevel(layer.get("level"));
            state.levelOrigin = source;
        }
        if (layer.containsKey("iterations")) {
            long it = parseStrictLong(layer.get("iterations"), "iterations");
            if (it < 1L || it > Validation.MAX_OPERATIONS) {
                throw new IllegalArgumentException("iterations out of range: " + it);
            }
            if (targetMode == Mode.ONCE && it != 1L) {
                throw new IllegalArgumentException("ONCE mode forbids iterations != 1: " + it);
            }
            state.iterations = OptionalLong.of(it);
            state.iterationsOrigin = source;
        }
        if (layer.containsKey("duration")) {
            Duration d = parseStrictDuration(layer.get("duration"), "duration");
            if (d.isNegative() || d.isZero()) {
                throw new IllegalArgumentException("duration must be positive: " + d);
            }
            state.duration = Optional.of(d);
            state.durationOrigin = source;
        }
        if (layer.containsKey("parallelism")) {
            int p = parseStrictInt(layer.get("parallelism"), "parallelism");
            if (p < 1 || p > Validation.MAX_WORKERS) {
                throw new IllegalArgumentException("parallelism out of range: " + p);
            }
            if (targetMode == Mode.ONCE && p != 1) {
                throw new IllegalArgumentException("ONCE mode forbids parallelism != 1: " + p);
            }
            state.parallelism = p;
            state.parallelismOrigin = source;
        }
        if (layer.containsKey("ratePerSecond")) {
            int r = parseStrictInt(layer.get("ratePerSecond"), "ratePerSecond");
            if (r < 1 || r > Validation.MAX_RATE_PER_SECOND) {
                throw new IllegalArgumentException("ratePerSecond out of range: " + r);
            }
            state.ratePerSecond = OptionalInt.of(r);
            state.rateOrigin = source;
            state.rateClearedByMode = false;
        }
        if (layer.containsKey("tolerancePpm")) {
            int tol = parseStrictInt(layer.get("tolerancePpm"), "tolerancePpm");
            if (tol < 0 || tol > Validation.MAX_TOLERANCE_PPM) {
                throw new IllegalArgumentException("tolerancePpm out of range: " + tol);
            }
            if (targetMode == Mode.ONCE && tol != 0) {
                throw new IllegalArgumentException("ONCE mode forbids nonzero tolerancePpm: " + tol);
            }
            state.tolerancePpm = tol;
            state.toleranceOrigin = source;
        }
        if (layer.containsKey("opTimeout")) {
            Duration d = parseStrictDuration(layer.get("opTimeout"), "opTimeout");
            if (d.isNegative() || d.isZero()) {
                throw new IllegalArgumentException("opTimeout must be positive: " + d);
            }
            state.opTimeout = d;
            state.opTimeoutOrigin = source;
        }
        if (layer.containsKey("deadline")) {
            Duration d = parseStrictDuration(layer.get("deadline"), "deadline");
            if (d.compareTo(Validation.MIN_DEADLINE) < 0 || d.compareTo(Validation.MAX_DEADLINE) > 0) {
                throw new IllegalArgumentException("deadline out of range: " + d);
            }
            state.deadline = d;
            state.deadlineOrigin = source;
        }
        if (layer.containsKey("seed")) {
            state.seed = parseStrictLong(layer.get("seed"), "seed");
            state.seedOrigin = source;
        }
        if (layer.containsKey("resources")) {
            state.resources = parseResources(layer.get("resources"));
            state.resourcesOrigin = source;
        }
    }

    /**
     * Parses an exact uppercase {@link Mode} constant name.
     *
     * @param raw string value
     * @return parsed mode
     */
    private static Mode parseMode(String raw) {
        return switch (raw) {
            case "ONCE" -> Mode.ONCE;
            case "COUNT" -> Mode.COUNT;
            case "DURATION" -> Mode.DURATION;
            case "BOTH" -> Mode.BOTH;
            default -> throw new IllegalArgumentException("Invalid mode: " + raw);
        };
    }

    /**
     * Parses an exact uppercase {@link Level} constant name.
     *
     * @param raw string value
     * @return parsed level
     */
    private static Level parseLevel(String raw) {
        return switch (raw) {
            case "VERY_LOW" -> Level.VERY_LOW;
            case "LOW" -> Level.LOW;
            case "NORMAL" -> Level.NORMAL;
            case "HIGH" -> Level.HIGH;
            case "VERY_HIGH" -> Level.VERY_HIGH;
            default -> throw new IllegalArgumentException("Invalid level: " + raw);
        };
    }

    /**
     * Parses a canonical decimal integer (rejecting whitespace, leading {@code +}, leading zeros,
     * {@code -0}, exponents, and non-ASCII digits).
     *
     * @param raw string value
     * @param name field name for diagnostics
     * @return parsed signed 32-bit integer
     */
    private static int parseStrictInt(String raw, String name) {
        long v = parseStrictLong(raw, name);
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Integer overflow for " + name + ": " + raw);
        }
        return (int) v;
    }

    /**
     * Parses a canonical decimal signed 64-bit integer.
     *
     * @param raw string value
     * @param name field name for diagnostics
     * @return parsed signed 64-bit integer
     */
    private static long parseStrictLong(String raw, String name) {
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("Empty integer for " + name);
        }
        int start = 0;
        if (raw.charAt(0) == '-') {
            if (raw.length() == 1 || raw.equals("-0")) {
                throw new IllegalArgumentException("Invalid integer for " + name + ": " + raw);
            }
            start = 1;
        }
        if (raw.length() - start > 1 && raw.charAt(start) == '0') {
            throw new IllegalArgumentException("Leading zero forbidden for " + name + ": " + raw);
        }
        for (int i = start; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("Non-decimal character in " + name + ": " + raw);
            }
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid long for " + name + ": " + raw, ex);
        }
    }

    /**
     * Parses a strict ISO-8601 duration string with no surrounding whitespace.
     *
     * @param raw string value
     * @param name field name for diagnostics
     * @return parsed duration
     */
    private static Duration parseStrictDuration(String raw, String name) {
        if (raw.isEmpty() || !raw.equals(raw.trim())) {
            throw new IllegalArgumentException("Invalid duration for " + name + ": " + raw);
        }
        try {
            return Duration.parse(raw);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Malformed ISO-8601 duration for " + name + ": " + raw, ex);
        }
    }

    /**
     * Parses a comma-separated list of distinct REL-1.1 resource identifiers. Empty string yields
     * the empty set; whitespace, empty elements, and duplicates are rejected.
     *
     * @param raw resource list string
     * @return unmodifiable set of distinct resource identifiers
     */
    private static Set<String> parseResources(String raw) {
        if (raw.isEmpty()) {
            return Set.of();
        }
        String[] parts = raw.split(",", -1);
        Set<String> set = new LinkedHashSet<>(parts.length);
        for (String part : parts) {
            String id = Validation.requireIdentifier(part, "resources element");
            if (!set.add(id)) {
                throw new IllegalArgumentException("Duplicate resource identifier: " + id);
            }
        }
        return Collections.unmodifiableSet(set);
    }

    /** Transient mutable field holder used during four-layer setting resolution. */
    private static final class MutableState {
        Mode mode;
        String modeOrigin = "defaults";
        Level level;
        String levelOrigin = "defaults";
        OptionalLong iterations;
        String iterationsOrigin = "defaults";
        Optional<Duration> duration;
        String durationOrigin = "defaults";
        int parallelism;
        String parallelismOrigin = "defaults";
        OptionalInt ratePerSecond;
        String rateOrigin = "defaults";
        boolean rateClearedByMode;
        int tolerancePpm;
        String toleranceOrigin = "defaults";
        Duration opTimeout;
        String opTimeoutOrigin = "defaults";
        Duration deadline;
        String deadlineOrigin = "defaults";
        long seed;
        String seedOrigin = "defaults";
        Set<String> resources;
        String resourcesOrigin = "defaults";

        /**
         * Initializes transient state from the baseline defaults tuple.
         *
         * @param defaults baseline defaults
         */
        MutableState(Settings defaults) {
            this.mode = defaults.mode();
            this.level = defaults.level();
            this.iterations = defaults.iterations();
            this.duration = defaults.duration();
            this.parallelism = defaults.parallelism();
            this.ratePerSecond = defaults.ratePerSecond();
            this.tolerancePpm = defaults.tolerancePpm();
            this.opTimeout = defaults.opTimeout();
            this.deadline = defaults.deadline();
            this.seed = defaults.seed();
            this.resources = defaults.resources();
        }
    }
}
