package io.github.izuloom.korda.signalr.internal.binding;

import java.util.List;
import java.util.Optional;

/**
 * Immutable server-wide endpoint catalog enforcing path uniqueness and reserved subroute separation.
 */
public final class EndpointCatalog {

    /**
     * Constructs an immutable catalog from a non-empty list of non-colliding endpoint descriptors.
     *
     * @param endpoints non-null, non-empty list of endpoint descriptors
     */
    public EndpointCatalog(List<EndpointDescriptor> endpoints) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Looks up an endpoint descriptor by exact case-sensitive path without invoking host callbacks.
     *
     * @param path non-null exact endpoint path
     * @return matching endpoint descriptor, or empty if unregistered
     */
    public Optional<EndpointDescriptor> findEndpoint(String path) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Looks up a target registration by exact path and ASCII-folded target name without invoking host callbacks.
     *
     * @param path non-null exact endpoint path
     * @param target non-null target name
     * @return matching target registration, or empty if either path or target is unregistered
     */
    public Optional<TargetRegistration> findTarget(String path, String target) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns whether an endpoint is registered at {@code path}.
     *
     * @param path non-null exact endpoint path
     * @return {@code true} if registered
     */
    public boolean containsPath(String path) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns an immutable list of all registered endpoints in registration order.
     *
     * @return immutable list of endpoint descriptors
     */
    public List<EndpointDescriptor> endpoints() {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
