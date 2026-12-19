package io.github.izuloom.korda.signalr;

import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.TargetRegistration;
import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable descriptor of a registered SignalR hub endpoint, its options, access policy, lifecycle, and methods.
 */
public final class HubEndpoint {

    private final EndpointDescriptor descriptor;

    /**
     * Wraps a frozen {@link EndpointDescriptor} snapshot produced by {@link Builder#build()}.
     *
     * @param descriptor immutable endpoint descriptor
     */
    private HubEndpoint(EndpointDescriptor descriptor) {
        this.descriptor = descriptor;
    }

    /**
     * Creates a thread-confined builder for a hub endpoint at {@code path}.
     *
     * @param path non-null canonical application-relative ASCII path
     * @param access non-null authorization policy callback
     * @return new endpoint builder
     * @throws NullPointerException if {@code path} or {@code access} is null
     * @throws IllegalArgumentException if {@code path} does not match the required segment grammar
     */
    public static Builder builder(String path, HubAccess access) {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(access, "access");
        return new Builder(ValueChecks.requireEndpointPath(path), access);
    }

    /**
     * Returns the canonical exact-case path of this endpoint.
     *
     * @return registered endpoint path
     */
    public String path() {
        return descriptor.path();
    }

    /**
     * Returns whether negotiated WebSocket stateful reconnect is enabled on this endpoint.
     *
     * @return {@code true} if stateful reconnect is enabled
     */
    public boolean statefulReconnect() {
        return descriptor.statefulReconnect();
    }

    /**
     * Returns whether opt-in authentication refresh is enabled on this endpoint.
     *
     * @return {@code true} if authentication refresh is enabled
     */
    public boolean authenticationRefresh() {
        return descriptor.authenticationRefresh();
    }

    /**
     * Returns whether active connections close upon authentication expiration.
     *
     * @return {@code true} if connections close on authentication expiration
     */
    public boolean closeOnAuthenticationExpiration() {
        return descriptor.closeOnAuthenticationExpiration();
    }

    /**
     * Package-private accessor exposing the frozen descriptor to {@link SignalRServer}.
     *
     * @return frozen endpoint descriptor
     */
    EndpointDescriptor descriptor() {
        return descriptor;
    }

    /**
     * Thread-confined builder for assembling an immutable {@link HubEndpoint}.
     */
    public static final class Builder {

        private final String path;
        private final HubAccess access;
        private boolean statefulReconnect;
        private boolean authenticationRefresh;
        private boolean closeOnAuthenticationExpiration;
        private HubLifecycle lifecycle = ValueChecks.noOpLifecycle();
        private final Map<String, TargetRegistration> targets = new LinkedHashMap<>();

        /**
         * Initializes a thread-confined builder for the validated endpoint path and access policy.
         *
         * @param path validated canonical endpoint path
         * @param access validated authorization policy
         */
        private Builder(String path, HubAccess access) {
            this.path = path;
            this.access = access;
        }

        /**
         * Configures whether negotiated WebSocket stateful reconnect is enabled.
         *
         * @param enabled {@code true} to enable stateful reconnect
         * @return this builder
         */
        public Builder statefulReconnect(boolean enabled) {
            this.statefulReconnect = enabled;
            return this;
        }

        /**
         * Configures whether opt-in authentication refresh is enabled.
         *
         * @param enabled {@code true} to enable authentication refresh
         * @return this builder
         */
        public Builder authenticationRefresh(boolean enabled) {
            this.authenticationRefresh = enabled;
            return this;
        }

        /**
         * Configures whether active connections close when credentials expire.
         *
         * @param enabled {@code true} to close on authentication expiration
         * @return this builder
         */
        public Builder closeOnAuthenticationExpiration(boolean enabled) {
            this.closeOnAuthenticationExpiration = enabled;
            return this;
        }

        /**
         * Sets the lifecycle callback handler for logical connections on this endpoint.
         *
         * @param lifecycle non-null lifecycle handler
         * @return this builder
         * @throws NullPointerException if {@code lifecycle} is null
         */
        public Builder lifecycle(HubLifecycle lifecycle) {
            this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
            return this;
        }

        /**
         * Registers a unary hub method returning a typed encoded result.
         *
         * @param <A> decoded arguments type
         * @param <R> result value type
         * @param target non-null canonical ASCII target name
         * @param args non-null explicit argument decoder
         * @param result non-null result codec
         * @param method non-null method handler
         * @return this builder
         * @throws NullPointerException if any argument is null
         * @throws IllegalArgumentException if {@code target} is malformed or duplicates a folded target name
         */
        public <A, R> Builder method(String target, Arguments<A> args, HubCodec<R> result, HubMethod<A, R> method) {
            TargetRegistration registration = TargetRegistration.method(target, args, result, method);
            addTarget(registration);
            return this;
        }

        /**
         * Registers a void-returning hub action.
         *
         * @param <A> decoded arguments type
         * @param target non-null canonical ASCII target name
         * @param args non-null explicit argument decoder
         * @param method non-null action handler
         * @return this builder
         * @throws NullPointerException if any argument is null
         * @throws IllegalArgumentException if {@code target} is malformed or duplicates a folded target name
         */
        public <A> Builder action(String target, Arguments<A> args, HubMethod<A, Void> method) {
            TargetRegistration registration = TargetRegistration.action(target, args, method);
            addTarget(registration);
            return this;
        }

        /**
         * Registers a server-to-client streaming hub method.
         *
         * @param <A> decoded arguments type
         * @param <T> stream item type
         * @param target non-null canonical ASCII target name
         * @param args non-null explicit argument decoder
         * @param element non-null stream item codec
         * @param method non-null stream handler
         * @return this builder
         * @throws NullPointerException if any argument is null
         * @throws IllegalArgumentException if {@code target} is malformed or duplicates a folded target name
         */
        public <A, T> Builder stream(String target, Arguments<A> args, HubCodec<T> element, HubStream<A, T> method) {
            TargetRegistration registration = TargetRegistration.stream(target, args, element, method);
            addTarget(registration);
            return this;
        }

        /**
         * Takes an immutable snapshot of this builder's current configuration. Subsequent mutations to this builder
         * do not affect previously built endpoints.
         *
         * @return immutable hub endpoint
         */
        public HubEndpoint build() {
            EndpointDescriptor snapshot = new EndpointDescriptor(
                    path,
                    access,
                    lifecycle,
                    statefulReconnect,
                    authenticationRefresh,
                    closeOnAuthenticationExpiration,
                    targets);
            return new HubEndpoint(snapshot);
        }

        /**
         * Permanently adds a target registration to this builder, rejecting folded duplicates across all method kinds.
         *
         * @param registration validated target registration
         */
        private void addTarget(TargetRegistration registration) {
            if (targets.containsKey(registration.foldedTarget())) {
                throw new IllegalArgumentException("Duplicate hub target name under ASCII case folding");
            }
            targets.put(registration.foldedTarget(), registration);
        }
    }
}
