package io.github.izuloom.korda.release.internal.plan;

import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Policy floor normalization, compliance validation, preflight timing feasibility checks, and
 * canonical policy digest verification.
 */
public final class FloorValidator {

    /** Prevents instantiation of this stateless floor validation utility. */
    private FloorValidator() {}

    /**
     * Normalizes a {@link Settings} instance according to REL-1.2 rules so that explicit counts
     * are populated for {@link Mode#ONCE}, {@link Mode#COUNT}, and {@link Mode#BOTH} and omitted
     * for {@link Mode#DURATION}.
     *
     * @param settings raw settings value
     * @return normalized settings value
     */
    public static Settings normalize(Settings settings) {
        Objects.requireNonNull(settings, "settings");
        return switch (settings.mode()) {
            case ONCE -> new Settings(
                    Mode.ONCE,
                    settings.level(),
                    OptionalLong.of(1L),
                    Optional.empty(),
                    1,
                    OptionalInt.empty(),
                    0,
                    settings.opTimeout(),
                    settings.deadline(),
                    settings.seed(),
                    settings.resources());
            case COUNT -> new Settings(
                    Mode.COUNT,
                    settings.level(),
                    OptionalLong.of(settings.iterations().orElse(Validation.levelCount(settings.level()))),
                    Optional.empty(),
                    settings.parallelism(),
                    settings.ratePerSecond(),
                    settings.tolerancePpm(),
                    settings.opTimeout(),
                    settings.deadline(),
                    settings.seed(),
                    settings.resources());
            case DURATION -> new Settings(
                    Mode.DURATION,
                    settings.level(),
                    OptionalLong.empty(),
                    settings.duration(),
                    settings.parallelism(),
                    settings.ratePerSecond(),
                    settings.tolerancePpm(),
                    settings.opTimeout(),
                    settings.deadline(),
                    settings.seed(),
                    settings.resources());
            case BOTH -> new Settings(
                    Mode.BOTH,
                    settings.level(),
                    OptionalLong.of(settings.iterations().orElse(Validation.levelCount(settings.level()))),
                    settings.duration(),
                    settings.parallelism(),
                    settings.ratePerSecond(),
                    settings.tolerancePpm(),
                    settings.opTimeout(),
                    settings.deadline(),
                    settings.seed(),
                    settings.resources());
        };
    }

    /**
     * Validates that normalized {@code effective} settings satisfy the protected {@code policy}
     * floor for {@code key}, worker cap, and REL-1.2 preflight timing feasibility.
     *
     * <p>Per v1 rehearsal decisions, {@code mode}, {@code level}, {@code parallelism},
     * {@code seed}, {@code resources}, {@code ratePerSecond}, {@code tolerancePpm},
     * {@code opTimeout}, and {@code deadline} must exactly match the floor; only applicable count
     * and duration may increase.
     *
     * @param policy protected release policy
     * @param key required scenario key
     * @param effective normalized effective settings
     */
    public static void validateAgainstFloor(Policy policy, ScenarioKey key, Settings effective) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(effective, "effective");
        Settings rawFloor = policy.floors().get(key);
        if (rawFloor == null) {
            throw new IllegalArgumentException("Missing policy floor for scenario key: " + key);
        }
        Settings floor = normalize(rawFloor);
        Settings normEffective = normalize(effective);

        if (normEffective.parallelism() > policy.maxWorkers()) {
            throw new IllegalArgumentException(
                    "Effective parallelism (" + normEffective.parallelism() + ") exceeds policy maxWorkers ("
                            + policy.maxWorkers() + ") for " + key);
        }
        if (normEffective.mode() != floor.mode()) {
            throw new IllegalArgumentException("Mode differs from policy floor for " + key);
        }
        if (normEffective.level() != floor.level()) {
            throw new IllegalArgumentException("Level differs from policy floor for " + key);
        }
        if (normEffective.parallelism() != floor.parallelism()) {
            throw new IllegalArgumentException("Parallelism differs from policy floor for " + key);
        }
        if (normEffective.seed() != floor.seed()) {
            throw new IllegalArgumentException("Seed differs from policy floor for " + key);
        }
        if (!normEffective.resources().equals(floor.resources())) {
            throw new IllegalArgumentException("Resources differ from policy floor for " + key);
        }
        if (!normEffective.ratePerSecond().equals(floor.ratePerSecond())) {
            throw new IllegalArgumentException("ratePerSecond differs from policy floor for " + key);
        }
        if (normEffective.tolerancePpm() != floor.tolerancePpm()) {
            throw new IllegalArgumentException("tolerancePpm differs from policy floor for " + key);
        }
        if (!normEffective.opTimeout().equals(floor.opTimeout())) {
            throw new IllegalArgumentException("opTimeout differs from policy floor for " + key);
        }
        if (!normEffective.deadline().equals(floor.deadline())) {
            throw new IllegalArgumentException("deadline differs from policy floor for " + key);
        }

        if (normEffective.mode() == Mode.COUNT || normEffective.mode() == Mode.BOTH) {
            long effCount = normEffective.iterations().orElseThrow();
            long floorCount = floor.iterations().orElseThrow();
            if (effCount < floorCount) {
                throw new IllegalArgumentException(
                        "Effective iterations (" + effCount + ") weaker than policy floor (" + floorCount + ") for " + key);
            }
        }
        if (normEffective.mode() == Mode.DURATION || normEffective.mode() == Mode.BOTH) {
            Duration effDur = normEffective.duration().orElseThrow();
            Duration floorDur = floor.duration().orElseThrow();
            if (effDur.compareTo(floorDur) < 0) {
                throw new IllegalArgumentException(
                        "Effective duration (" + effDur + ") weaker than policy floor (" + floorDur + ") for " + key);
            }
        }

        validatePreflight(normEffective, key);
    }

    /**
     * Validates preflight timing feasibility and the 1,000,000,000 maximum admitted operation cap
     * using checked quotient/remainder integer arithmetic.
     *
     * @param effective normalized settings
     * @param key scenario key for diagnostics
     */
    public static void validatePreflight(Settings effective, ScenarioKey key) {
        long deadlineNanos = Validation.toNanosChecked(effective.deadline(), "deadline");
        if (effective.duration().isPresent()) {
            long durNanos = Validation.toNanosChecked(effective.duration().get(), "duration");
            if (durNanos > deadlineNanos) {
                throw new IllegalArgumentException(
                        "PLAN_RANGE: duration exceeds deadline for " + key);
            }
        }
        if (effective.ratePerSecond().isPresent()) {
            int rate = effective.ratePerSecond().getAsInt();
            if (effective.mode() == Mode.COUNT || effective.mode() == Mode.BOTH) {
                long count = effective.iterations().orElse(Validation.levelCount(effective.level()));
                long minNanos = Validation.ceilCountNanos(count, rate);
                if (minNanos > deadlineNanos) {
                    throw new IllegalArgumentException(
                            "PLAN_RANGE: infeasible deadline (" + deadlineNanos + " ns) for count "
                                    + count + " at " + rate + "/s (requires " + minNanos + " ns) for " + key);
                }
            }
            if (effective.mode() == Mode.DURATION || effective.mode() == Mode.BOTH) {
                Duration duration = effective.duration().orElseThrow();
                long maxAdmitted = Validation.ceilDurationCount(duration, rate);
                if (maxAdmitted > Validation.MAX_OPERATIONS) {
                    throw new IllegalArgumentException(
                            "PLAN_RANGE: rate-duration combination (" + maxAdmitted
                                    + ") exceeds maximum 1,000,000,000 admitted operations for " + key);
                }
            }
        }
    }

    /**
     * Computes the canonical SHA-256 digest of {@code policy} and verifies it equals
     * {@link Policy#digest()}.
     *
     * @param policy policy to verify
     * @return true when {@code policy.digest()} matches the canonical policy hash
     */
    public static boolean matchesCanonicalDigest(Policy policy) {
        Objects.requireNonNull(policy, "policy");
        return policy.digest().equals(CanonicalDigest.policyDigest(policy));
    }
}
