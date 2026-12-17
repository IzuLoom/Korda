package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Complete execution settings tuple for a release verification scenario.
 *
 * <p>The initial default tuple is {@link Mode#COUNT}, {@link Level#NORMAL}, absent iterations and
 * duration, 1 worker, absent rate, 0 ppm tolerance, {@code PT30S} operation timeout, {@code PT30M}
 * deadline, seed {@code 0}, and empty resources. Explicit iteration counts override {@code level}.
 * REL-1.2 numeric ranges and mode rules are enforced synchronously at construction, and
 * {@code resources} is defensively copied into an unmodifiable set of distinct REL-1.1 resource
 * identifiers. Instances are immutable and thread-safe, with standard component-based
 * {@code equals}, {@code hashCode}, and {@code toString}.
 *
 * @param mode execution completion mode
 * @param level workload level supplying default count when iterations are absent
 * @param iterations optional explicit cumulative operation target in {@code 1..1_000_000_000}
 * @param duration optional positive target duration with nanosecond precision
 * @param parallelism concurrent worker count in {@code 1..256}
 * @param ratePerSecond optional pacing rate in {@code 1..1_000_000} operations per second
 * @param tolerancePpm allowed bucket shortfall in {@code 0..100_000} ppm; must be 0 without rate
 * @param opTimeout positive per-operation timeout at most {@code deadline}
 * @param deadline total scenario deadline in {@code PT0.001S..PT24H}
 * @param seed deterministic root seed for operation seed derivation
 * @param resources distinct exclusive resource identifiers matching REL-1.1 syntax
 */
public record Settings(
        Mode mode,
        Level level,
        OptionalLong iterations,
        Optional<Duration> duration,
        int parallelism,
        OptionalInt ratePerSecond,
        int tolerancePpm,
        Duration opTimeout,
        Duration deadline,
        long seed,
        Set<String> resources) {

    /**
     * Validates all settings components, enforces REL-1.2 ranges and mode constraints, and copies
     * {@code resources} into an unmodifiable set.
     *
     * @param mode execution completion mode
     * @param level workload level
     * @param iterations optional explicit iteration target
     * @param duration optional target duration
     * @param parallelism concurrent worker count
     * @param ratePerSecond optional pacing rate
     * @param tolerancePpm allowed bucket shortfall in ppm
     * @param opTimeout per-operation timeout
     * @param deadline total scenario deadline
     * @param seed deterministic root seed
     * @param resources exclusive resource identifiers
     * @throws NullPointerException if any reference argument or resource element is null
     * @throws IllegalArgumentException if any range, mode rule, or identifier constraint is violated
     */
    public Settings {
        Validation.validateSettings(
                mode, level, iterations, duration, parallelism, ratePerSecond, tolerancePpm, opTimeout, deadline);
        resources = Validation.copyIdentifierSet(resources, "resources", false);
    }
}
