package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.plan.Resolver;
import java.util.List;
import java.util.Map;

/**
 * Immutable normalized verification plan binding ordered resolved scenarios to the protected
 * policy digest and canonical plan digest.
 *
 * <p>Scenarios are nonempty, distinct, and strictly sorted by {@link ScenarioKey#id()} then
 * {@link ScenarioKey#target()} in unsigned UTF-8 byte order. Instances are immutable and
 * thread-safe, with standard component-based {@code equals}, {@code hashCode}, and
 * {@code toString}.
 *
 * @param scenarios nonempty, strictly sorted, unmodifiable list of resolved scenarios
 * @param policyDigest lowercase 64-hex SHA-256 of the protected policy
 * @param planDigest lowercase 64-hex SHA-256 of the canonical plan excluding itself
 */
public record ReleasePlan(List<Resolved> scenarios, String policyDigest, String planDigest) {

    /**
     * Validates scenario ordering, uniqueness, non-emptiness, and both SHA-256 digests, copying
     * {@code scenarios} into an unmodifiable list.
     *
     * @param scenarios nonempty, strictly sorted list of resolved scenarios
     * @param policyDigest lowercase 64-hex policy digest
     * @param planDigest lowercase 64-hex plan digest
     * @throws NullPointerException if any argument or list element is null
     * @throws IllegalArgumentException if {@code scenarios} is empty, unsorted, or contains
     *     duplicate keys, or if either digest is malformed
     */
    public ReleasePlan {
        scenarios = Validation.copyList(scenarios, "scenarios");
        if (scenarios.isEmpty()) {
            throw new IllegalArgumentException("scenarios must not be empty");
        }
        for (int i = 1; i < scenarios.size(); i++) {
            ScenarioKey prev = scenarios.get(i - 1).key();
            ScenarioKey cur = scenarios.get(i).key();
            if (Validation.compareScenarioKey(prev, cur) >= 0) {
                throw new IllegalArgumentException(
                        "scenarios must be strictly sorted with distinct keys: " + prev + " vs " + cur);
            }
        }
        Validation.requireSha256(policyDigest, "policyDigest");
        Validation.requireSha256(planDigest, "planDigest");
    }

    /**
     * Pure synchronous plan resolver that overlays exact setting keys in precedence order
     * ({@code defaults}, {@code annotations}, {@code profile}, {@code overrides}) for every
     * required scenario in {@code policy}, validates floors and preflight feasibility, sorts
     * scenarios in unsigned UTF-8 order, and computes the canonical plan digest.
     *
     * <p>Missing map entries inherit from earlier layers. Unknown scenario keys, unsupported
     * setting keys, malformed numbers, duplicate resources, weaker floors, or infeasible deadlines
     * are rejected before acquiring any permit. Protected official callers pass an empty
     * {@code overrides} map.
     *
     * @param policy protected release policy with required keys and floors
     * @param defaults baseline default settings applied to every required scenario
     * @param annotations per-scenario annotation overrides keyed by required scenario keys
     * @param profile per-scenario profile overrides keyed by required scenario keys
     * @param overrides per-scenario local overrides keyed by required scenario keys (empty in
     *     official runs)
     * @return immutable resolved release plan with canonical plan digest
     * @throws NullPointerException if any argument or nested map key/value is null
     * @throws IllegalArgumentException if any key, setting value, floor, worker limit, or deadline
     *     preflight fails validation
     */
    public static ReleasePlan resolve(
            Policy policy,
            Settings defaults,
            Map<ScenarioKey, Map<String, String>> annotations,
            Map<ScenarioKey, Map<String, String>> profile,
            Map<ScenarioKey, Map<String, String>> overrides) {
        return Resolver.resolve(policy, defaults, annotations, profile, overrides);
    }
}
