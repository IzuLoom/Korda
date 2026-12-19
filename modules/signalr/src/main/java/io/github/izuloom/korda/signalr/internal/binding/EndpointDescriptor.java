package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubLifecycle;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable frozen descriptor for one hub endpoint and its ASCII-folded target table.
 */
public final class EndpointDescriptor {

    private final String path;
    private final HubAccess access;
    private final HubLifecycle lifecycle;
    private final boolean statefulReconnect;
    private final boolean authenticationRefresh;
    private final boolean closeOnAuthenticationExpiration;
    private final Map<String, TargetRegistration> targets;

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
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(access, "access");
        Objects.requireNonNull(lifecycle, "lifecycle");
        Objects.requireNonNull(targets, "targets");
        LinkedHashMap<String, TargetRegistration> copy = new LinkedHashMap<>(targets.size());
        for (Map.Entry<String, TargetRegistration> entry : targets.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), "targets key");
            TargetRegistration reg = Objects.requireNonNull(entry.getValue(), "targets value");
            if (!key.equals(reg.foldedTarget())) {
                throw new IllegalArgumentException("Target map key does not match folded target name");
            }
            copy.put(key, reg);
        }
        this.path = ValueChecks.requireEndpointPath(path);
        this.access = access;
        this.lifecycle = lifecycle;
        this.statefulReconnect = statefulReconnect;
        this.authenticationRefresh = authenticationRefresh;
        this.closeOnAuthenticationExpiration = closeOnAuthenticationExpiration;
        this.targets = Collections.unmodifiableMap(copy);
    }

    /**
     * Returns the canonical exact-case endpoint path.
     *
     * @return endpoint path
     */
    public String path() {
        return path;
    }

    /**
     * Returns the endpoint authorization policy.
     *
     * @return hub access policy
     */
    public HubAccess access() {
        return access;
    }

    /**
     * Returns the endpoint lifecycle handler.
     *
     * @return hub lifecycle handler
     */
    public HubLifecycle lifecycle() {
        return lifecycle;
    }

    /**
     * Returns whether stateful reconnect is enabled.
     *
     * @return {@code true} if stateful reconnect is enabled
     */
    public boolean statefulReconnect() {
        return statefulReconnect;
    }

    /**
     * Returns whether authentication refresh is enabled.
     *
     * @return {@code true} if authentication refresh is enabled
     */
    public boolean authenticationRefresh() {
        return authenticationRefresh;
    }

    /**
     * Returns whether connections close on authentication expiration.
     *
     * @return {@code true} if connections close on credential expiry
     */
    public boolean closeOnAuthenticationExpiration() {
        return closeOnAuthenticationExpiration;
    }

    /**
     * Looks up a registered target using ASCII-only case folding without invoking any host callback.
     *
     * @param target non-null wire target name
     * @return matching target registration, or empty if absent
     */
    public Optional<TargetRegistration> findTarget(String target) {
        Objects.requireNonNull(target, "target");
        return Optional.ofNullable(targets.get(ValueChecks.foldAscii(target)));
    }

    /**
     * Returns an unmodifiable view of all registered targets keyed by ASCII-folded name.
     *
     * @return unmodifiable target map
     */
    public Map<String, TargetRegistration> targets() {
        return targets;
    }
}
