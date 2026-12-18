package io.github.izuloom.korda.device.spring.internal;

import io.github.izuloom.korda.device.ConnectionRegistry;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.GatewayRelay;
import io.github.izuloom.korda.device.ReceiptInbox;
import io.github.izuloom.korda.device.RouteResolver;
import io.github.izuloom.korda.device.ServiceCatalog;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.TransferBroker;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Immutable validated bundle of gateway configuration, local node identity, host SPIs, optional
 * transfer broker and multi-node relay, and borrowed executors.
 *
 * @param path validated literal WebSocket route path
 * @param allowedOrigins immutable allowlist of exact HTTPS browser origins
 * @param allowNative whether absent-Origin authenticated native upgrades are allowed
 * @param multiNode whether cross-node relay mode is enabled
 * @param drainTimeout validated drain ceiling in 0..60000 whole ms
 * @param nodeId mandatory DEV-C01 gateway node identifier
 * @param services host local service table
 * @param authenticator host upgrade and grant authenticator
 * @param authorizer host dispatch and cancellation authorizer
 * @param registry host authoritative lease registry
 * @param catalog host service catalog
 * @param resolver host route resolver
 * @param journal host authoritative dispatch journal
 * @param inbox host durable receipt inbox
 * @param clock host UTC clock
 * @param transferBroker optional unique transfer broker
 * @param relay optional unique gateway relay (present whenever {@code multiNode} is true)
 * @param workers borrowed worker executor qualified {@code kordaDeviceWorkers}
 * @param timers borrowed scheduler qualified {@code kordaDeviceTimers}
 * @param localEndpoint generated local gateway service endpoint {@code (nodeId, "gateway", runId)}
 */
public record GatewayBindings(
        String path,
        List<String> allowedOrigins,
        boolean allowNative,
        boolean multiNode,
        Duration drainTimeout,
        String nodeId,
        Services services,
        DeviceAuthenticator authenticator,
        DeviceAuthorizer authorizer,
        ConnectionRegistry registry,
        ServiceCatalog catalog,
        RouteResolver resolver,
        DispatchJournal journal,
        ReceiptInbox inbox,
        Clock clock,
        Optional<TransferBroker> transferBroker,
        Optional<GatewayRelay> relay,
        Executor workers,
        ScheduledExecutorService timers,
        Endpoint localEndpoint) {

    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Convenience constructor generating the per-process gateway {@code runId} endpoint
     * {@code Endpoint(nodeId, "gateway", runId)}.
     *
     * @param path literal WebSocket path
     * @param allowedOrigins exact HTTPS origins
     * @param allowNative native absent-Origin flag
     * @param multiNode multi-node relay flag
     * @param drainTimeout drain ceiling
     * @param nodeId gateway node ID
     * @param services local service table
     * @param authenticator host authenticator
     * @param authorizer host authorizer
     * @param registry host connection registry
     * @param catalog host service catalog
     * @param resolver host route resolver
     * @param journal host dispatch journal
     * @param inbox host receipt inbox
     * @param clock host UTC clock
     * @param transferBroker optional transfer broker
     * @param relay optional gateway relay
     * @param workers borrowed worker executor
     * @param timers borrowed timer scheduler
     */
    public GatewayBindings(
            String path,
            List<String> allowedOrigins,
            boolean allowNative,
            boolean multiNode,
            Duration drainTimeout,
            String nodeId,
            Services services,
            DeviceAuthenticator authenticator,
            DeviceAuthorizer authorizer,
            ConnectionRegistry registry,
            ServiceCatalog catalog,
            RouteResolver resolver,
            DispatchJournal journal,
            ReceiptInbox inbox,
            Clock clock,
            Optional<TransferBroker> transferBroker,
            Optional<GatewayRelay> relay,
            Executor workers,
            ScheduledExecutorService timers) {
        this(
                path,
                List.copyOf(Objects.requireNonNull(allowedOrigins, "allowedOrigins")),
                allowNative,
                multiNode,
                drainTimeout,
                nodeId,
                services,
                authenticator,
                authorizer,
                registry,
                catalog,
                resolver,
                journal,
                inbox,
                clock,
                transferBroker,
                relay,
                workers,
                timers,
                new Endpoint(Objects.requireNonNull(nodeId, "nodeId"), "gateway", randomHex128()));
    }

    /**
     * Validates that every mandatory host dependency is non-null and multi-node relay invariant holds.
     */
    public GatewayBindings {
        Objects.requireNonNull(path, "path");
        allowedOrigins = List.copyOf(Objects.requireNonNull(allowedOrigins, "allowedOrigins"));
        Objects.requireNonNull(drainTimeout, "drainTimeout");
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(services, "services");
        Objects.requireNonNull(authenticator, "authenticator");
        Objects.requireNonNull(authorizer, "authorizer");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(journal, "journal");
        Objects.requireNonNull(inbox, "inbox");
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(transferBroker, "transferBroker");
        Objects.requireNonNull(relay, "relay");
        Objects.requireNonNull(workers, "workers");
        Objects.requireNonNull(timers, "timers");
        Objects.requireNonNull(localEndpoint, "localEndpoint");
        if (multiNode && relay.isEmpty()) {
            throw new IllegalStateException("multiNode=true requires a GatewayRelay");
        }
    }

    /**
     * Generates a fresh 128-bit lowercase hexadecimal identifier.
     *
     * @return 32-character lowercase hex identifier
     */
    public static String randomHex128() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * Returns only the simple type name to prevent host details from leaking into logs.
     *
     * @return the constant string {@code "GatewayBindings"}
     */
    @Override
    public final String toString() {
        return "GatewayBindings";
    }
}
