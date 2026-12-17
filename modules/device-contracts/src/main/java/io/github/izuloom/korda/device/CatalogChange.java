package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Objects;
import java.util.Optional;

/**
 * Ordered catalog watch notification for a single visible endpoint transition.
 *
 * <p>A withdrawal ({@code withdrawn == true}) requires {@code current} to be empty. An active
 * publication ({@code withdrawn == false}) requires {@code current} to be present with a matching
 * endpoint identity.
 *
 * @param revision positive monotonic per-subscription change revision starting at 1
 * @param instance endpoint affected by this visible catalog change
 * @param withdrawn whether the endpoint publication was withdrawn from visibility
 * @param current current filtered manifest when {@code withdrawn} is {@code false}, else empty
 */
public record CatalogChange(long revision, Endpoint instance, boolean withdrawn, Optional<Manifest> current) {
    /**
     * Validates revision positivity, non-null references and withdrawal/manifest consistency.
     *
     * @throws NullPointerException if {@code instance} or {@code current} is null
     * @throws IllegalArgumentException if {@code revision <= 0} or {@code withdrawn} disagrees
     *     with {@code current} presence or endpoint identity
     */
    public CatalogChange {
        FieldLimits.requirePositiveLong(revision, "revision");
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(current, "current");
        if (withdrawn) {
            if (current.isPresent()) {
                throw new IllegalArgumentException("Withdrawn catalog change must not include a manifest");
            }
        } else {
            if (current.isEmpty()) {
                throw new IllegalArgumentException("Active catalog change must include a current manifest");
            }
            if (!current.get().instance().equals(instance)) {
                throw new IllegalArgumentException("CatalogChange manifest instance must match change instance");
            }
        }
    }

    /**
     * Returns a sanitized type-name representation omitting endpoint and manifest details.
     *
     * @return {@code "CatalogChange"}
     */
    @Override
    public final String toString() {
        return "CatalogChange";
    }
}
