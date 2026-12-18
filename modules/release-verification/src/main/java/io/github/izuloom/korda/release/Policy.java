package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Protected release verification policy pinning required scenarios, minimum settings floors,
 * required evidence producers, freshness bound, and worker ceiling.
 *
 * <p>The protected host verifies the original policy bytes before supplying {@code digest}. No job
 * parameter may supply a replacement digest. The runner and gate recompute SHA-256 over compact
 * UTF-8 JSON in component order, excluding {@code digest}. Encode floors as a sorted array of
 * {@code {"key":...,"value":...}} pairs, sort sets by unsigned UTF-8 order, use ISO durations,
 * and omit absent optional fields. Collections are defensively copied into unmodifiable
 * snapshots. Instances are immutable and thread-safe, with standard component-based
 * {@code equals}, {@code hashCode}, and {@code toString}.
 *
 * @param digest verified lowercase 64-hex SHA-256 of the canonical policy payload
 * @param required nonempty set of required target-specific scenario keys
 * @param floors minimum settings per required key; key set must equal {@code required}
 * @param requiredProducers nonempty set of required producer identifiers
 * @param maxAge strictly positive maximum observation age
 * @param maxWorkers global worker limit in {@code 1..256}
 */
public record Policy(
        String digest,
        Set<ScenarioKey> required,
        Map<ScenarioKey, Settings> floors,
        Set<String> requiredProducers,
        Duration maxAge,
        int maxWorkers) {

    /**
     * Validates all policy fields and copies collections into unmodifiable snapshots.
     *
     * @param digest verified lowercase 64-hex SHA-256 of the protected policy
     * @param required nonempty set of required scenario keys
     * @param floors floor settings keyed exactly by {@code required}
     * @param requiredProducers nonempty set of required producer identifiers
     * @param maxAge strictly positive freshness limit
     * @param maxWorkers worker ceiling in {@code 1..256}
     * @throws NullPointerException if any argument or collection element is null
     * @throws IllegalArgumentException if any invariant, range, or key correspondence fails
     */
    public Policy {
        Validation.requireSha256(digest, "digest");
        Objects.requireNonNull(required, "required");
        required = Set.copyOf(required);
        if (required.isEmpty()) {
            throw new IllegalArgumentException("required scenarios must not be empty");
        }
        floors = Validation.copyMap(floors, "floors");
        if (!floors.keySet().equals(required)) {
            throw new IllegalArgumentException("floors keys must exactly match required scenarios");
        }
        requiredProducers = Validation.copyIdentifierSet(requiredProducers, "requiredProducers", true);
        if ((long) required.size() * requiredProducers.size() > 10_000) {
            throw new IllegalArgumentException("Policy exceeds 10000 matrix cells");
        }
        Objects.requireNonNull(maxAge, "maxAge");
        if (maxAge.isNegative() || maxAge.isZero()) {
            throw new IllegalArgumentException("maxAge must be strictly positive");
        }
        if (maxWorkers < 1 || maxWorkers > Validation.MAX_WORKERS) {
            throw new IllegalArgumentException("maxWorkers out of range 1..256: " + maxWorkers);
        }
        for (Map.Entry<ScenarioKey, Settings> entry : floors.entrySet()) {
            if (entry.getValue().parallelism() > maxWorkers) {
                throw new IllegalArgumentException(
                        "Floor parallelism exceeds maxWorkers for " + entry.getKey());
            }
        }
    }
}
