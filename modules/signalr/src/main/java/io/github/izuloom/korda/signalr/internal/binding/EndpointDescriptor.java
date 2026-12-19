package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubLifecycle;
import java.util.Map;
import java.util.Optional;

/**
 * Immutable frozen descriptor for one hub endpoint and its ASCII-folded target table.
 */
public final class EndpointDescriptor {

    /**
     * Creates an immutable endpoint descriptor snapshot.
     *
     * @param path canonical exact-case endpoint path
     * @param access authorization policy
     * @param lifecycle lifecycle handler
     * @param statefulReconnect whether stateful reconnect is enabled
     * @param authenticationRefresh whether authentication refresh is enabled
     * @param closeOnAuthenticationExpiration whether connections close on credential expiry
     * @param targets map of ASCII-folded target names to registrations
     */
    public EndpointDescriptor(
            String path,
            HubAccess access,
            HubLifecycle lifecycle,
            boolean statefulReconnect,
            boolean authenticationRefresh,
            boolean closeOnAuthenticationExpiration,
            Map<String, TargetRegistration> targets) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns the canonical exact-case endpoint path.
     *
     * @return endpoint path
     */
    public String path() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns the endpoint authorization policy.
     *
     * @return hub access policy
     */
    public HubAccess access() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns the endpoint lifecycle handler.
     *
     * @return hub lifecycle handler
     */
    public HubLifecycle lifecycle() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns whether stateful reconnect is enabled.
     *
     * @return {@code true} if stateful reconnect is enabled
     */
    public boolean statefulReconnect() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns whether authentication refresh is enabled.
     *
     * @return {@code true} if authentication refresh is enabled
     */
    public boolean authenticationRefresh() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns whether connections close on authentication expiration.
     *
     * @return {@code true} if connections close on credential expiry
     */
    public boolean closeOnAuthenticationExpiration() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Looks up a registered target using ASCII-only case folding without invoking any host callback.
     *
     * @param target non-null wire target name
     * @return matching target registration, or empty if absent
     */
    public Optional<TargetRegistration> findTarget(String target) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns an unmodifiable view of all registered targets keyed by ASCII-folded name.
     *
     * @return unmodifiable target map
     */
    public Map<String, TargetRegistration> targets() {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
