package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable capability advertisement for an endpoint incarnation containing 0..64 distinct
 * {@code (service, methodId, version)} tuples in registration order.
 *
 * @param instance endpoint publishing this manifest
 * @param methods immutable list of 0..64 capabilities with unique {@code (service, methodId, version)}
 * @param revision strictly positive manifest revision
 */
public record Manifest(Endpoint instance, List<Capability> methods, long revision) {
    /**
     * Snapshots capabilities immutably, verifies size ceiling, rejects duplicate capability tuples
     * and validates positive revision.
     *
     * @throws NullPointerException if {@code instance}, {@code methods} or any capability is null
     * @throws IllegalArgumentException if {@code methods} exceeds 64 entries, duplicates a
     *     {@code (service, methodId, version)} tuple, or {@code revision <= 0}
     */
    public Manifest {
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(methods, "methods");
        FieldLimits.requirePositiveLong(revision, "revision");
        methods = List.copyOf(methods);
        if (methods.size() > FieldLimits.MAX_CAPABILITIES) {
            throw new IllegalArgumentException("Manifest cannot advertise more than 64 capabilities");
        }
        Set<String> seen = new HashSet<>(methods.size());
        for (Capability cap : methods) {
            String key = cap.service() + "\0" + cap.methodId() + "\0" + cap.version();
            if (!seen.add(key)) {
                throw new IllegalArgumentException("Duplicate capability tuple in manifest");
            }
        }
    }

    /**
     * Returns a sanitized type-name representation omitting endpoint and capability details.
     *
     * @return {@code "Manifest"}
     */
    @Override
    public final String toString() {
        return "Manifest";
    }
}
