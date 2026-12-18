package io.github.izuloom.korda.release.junit;

import io.github.izuloom.korda.release.junit.internal.LaunchConfigCodec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable manifest binding every protected scenario identifier of a launch target to its exact
 * binary JVM method descriptor.
 *
 * <p>Each entry maps one validated scenario identifier to a unique descriptor of the form
 * {@code pkg.BinaryClass#method(Lio/github/izuloom/korda/release/ReleaseContext;)V}. The key set
 * of {@code methodsById} must match {@code requiredIds} exactly, with both collections stored in
 * deterministic unsigned UTF-8 key order.
 *
 * @param methodsById immutable map from required scenario identifier to exact JVM method descriptor
 * @param requiredIds immutable non-empty set of protected scenario identifiers for the launch
 */
public record ScenarioManifest(
        Map<String, String> methodsById, Set<String> requiredIds) {

    /**
     * Validates non-null, non-empty scenario identifiers, exact one-to-one descriptor bindings,
     * absence of duplicate aliases, and stores immutable unsigned UTF-8 ordered snapshots.
     *
     * @param methodsById map from scenario identifier to binary method descriptor
     * @param requiredIds non-empty set of required scenario identifiers
     * @throws NullPointerException if either collection or any element/key/value is null
     * @throws IllegalArgumentException if {@code requiredIds} is empty, keys mismatch, identifiers
     *     or descriptors are malformed, or two identifiers alias the same method descriptor
     */
    public ScenarioManifest {
        Objects.requireNonNull(methodsById, "methodsById");
        Objects.requireNonNull(requiredIds, "requiredIds");

        List<String> sortedRequired = new ArrayList<>(requiredIds.size());
        for (String id : requiredIds) {
            Objects.requireNonNull(id, "requiredIds element");
            LaunchConfigCodec.requireIdentifier(id, "requiredId");
            sortedRequired.add(id);
        }
        if (sortedRequired.isEmpty()) {
            throw new IllegalArgumentException("requiredIds must not be empty");
        }
        sortedRequired.sort(LaunchConfigCodec::compareUtf8);
        Set<String> reqCopy = new LinkedHashSet<>(sortedRequired);

        List<String> sortedKeys = new ArrayList<>(methodsById.size());
        for (Map.Entry<String, String> entry : methodsById.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), "methodsById key");
            String desc = Objects.requireNonNull(entry.getValue(), "methodsById value");
            LaunchConfigCodec.requireIdentifier(key, "scenarioId");
            LaunchConfigCodec.requireMethodDescriptor(desc);
            sortedKeys.add(key);
        }
        sortedKeys.sort(LaunchConfigCodec::compareUtf8);

        if (!reqCopy.equals(new HashSet<>(sortedKeys))) {
            throw new IllegalArgumentException(
                    "methodsById key set must exactly match requiredIds");
        }

        Map<String, String> mapCopy = new LinkedHashMap<>(sortedKeys.size());
        Set<String> seenDescriptors = new HashSet<>(sortedKeys.size());
        for (String key : sortedKeys) {
            String desc = methodsById.get(key);
            if (!seenDescriptors.add(desc)) {
                throw new IllegalArgumentException(
                        "Duplicate method descriptor alias in ScenarioManifest: " + desc);
            }
            mapCopy.put(key, desc);
        }

        methodsById = Collections.unmodifiableMap(mapCopy);
        requiredIds = Collections.unmodifiableSet(reqCopy);
    }
}
