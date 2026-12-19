package io.github.izuloom.korda.signalr.internal.binding;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable server-wide endpoint catalog enforcing path uniqueness and reserved subroute separation
 * ({@code /negotiate} and {@code /refresh}) across all registered endpoints.
 */
public final class EndpointCatalog {

    private final List<EndpointDescriptor> orderedEndpoints;
    private final Map<String, EndpointDescriptor> endpointsByPath;

    /**
     * Constructs an immutable catalog from a non-empty list of non-colliding endpoint descriptors.
     *
     * @param endpoints non-null, non-empty list of endpoint descriptors
     * @throws NullPointerException if {@code endpoints} or any element is null
     * @throws IllegalArgumentException if {@code endpoints} is empty or any paths or reserved subroutes collide
     */
    public EndpointCatalog(List<EndpointDescriptor> endpoints) {
        List<EndpointDescriptor> snapshot = List.copyOf(Objects.requireNonNull(endpoints, "endpoints"));
        if (snapshot.isEmpty()) {
            throw new IllegalArgumentException("At least one HubEndpoint is required");
        }
        LinkedHashMap<String, EndpointDescriptor> byPath = new LinkedHashMap<>(snapshot.size());
        for (EndpointDescriptor descriptor : snapshot) {
            if (byPath.put(descriptor.path(), descriptor) != null) {
                throw new IllegalArgumentException("Duplicate hub endpoint path");
            }
        }
        for (String path : byPath.keySet()) {
            if (byPath.containsKey(path + "/negotiate") || byPath.containsKey(path + "/refresh")) {
                throw new IllegalArgumentException("Hub endpoint path collides with a reserved subroute");
            }
        }
        this.orderedEndpoints = snapshot;
        this.endpointsByPath = Collections.unmodifiableMap(byPath);
    }

    /**
     * Looks up an endpoint descriptor by exact case-sensitive path without invoking host callbacks.
     *
     * @param path non-null exact endpoint path
     * @return matching endpoint descriptor, or empty if unregistered
     */
    public Optional<EndpointDescriptor> findEndpoint(String path) {
        Objects.requireNonNull(path, "path");
        return Optional.ofNullable(endpointsByPath.get(path));
    }

    /**
     * Looks up a target registration by exact path and ASCII-folded target name without invoking host callbacks.
     *
     * @param path non-null exact endpoint path
     * @param target non-null target name
     * @return matching target registration, or empty if either path or target is unregistered
     */
    public Optional<TargetRegistration> findTarget(String path, String target) {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(target, "target");
        EndpointDescriptor descriptor = endpointsByPath.get(path);
        if (descriptor == null) {
            return Optional.empty();
        }
        return descriptor.findTarget(target);
    }

    /**
     * Returns whether an endpoint is registered at {@code path}.
     *
     * @param path non-null exact endpoint path
     * @return {@code true} if registered
     */
    public boolean containsPath(String path) {
        Objects.requireNonNull(path, "path");
        return endpointsByPath.containsKey(path);
    }

    /**
     * Returns an immutable list of all registered endpoints in registration order.
     *
     * @return immutable list of endpoint descriptors
     */
    public List<EndpointDescriptor> endpoints() {
        return orderedEndpoints;
    }
}
