package io.github.izuloom.korda.device.spring;

import io.github.izuloom.korda.device.ConnectionRegistry;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.GatewayRelay;
import io.github.izuloom.korda.device.ReceiptInbox;
import io.github.izuloom.korda.device.RouteResolver;
import io.github.izuloom.korda.device.ServiceCatalog;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.TransferBroker;
import io.github.izuloom.korda.device.spring.internal.DispatchCoordinator;
import io.github.izuloom.korda.device.spring.internal.GatewayBindings;
import io.github.izuloom.korda.device.spring.internal.GatewayLifecycle;
import io.github.izuloom.korda.device.spring.internal.HandshakeGuard;
import io.github.izuloom.korda.device.spring.internal.SessionHandler;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;

/**
 * Spring Boot 4.2 servlet WebSocket auto-configuration for the DEV-C01 {@link DeviceGateway}.
 *
 * <p>Activates only in servlet web applications when servlet WebSocket classes are present and
 * {@code korda.device.gateway.enabled=true}. Manual construction is inert and starts no listener.
 * All runtime bean factory methods keep package visibility so Spring handler and property types
 * remain outside the public Java ABI.
 */
@AutoConfiguration
@ConditionalOnClass(name = {
    "org.springframework.web.socket.WebSocketHandler",
    "jakarta.servlet.Servlet",
    "jakarta.websocket.Session"
})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(
        prefix = "korda.device.gateway",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false)
@EnableConfigurationProperties(GatewayProperties.class)
@EnableWebSocket
public final class DeviceGatewayAutoConfiguration {

    /**
     * Inert zero-argument constructor used by Spring auto-configuration; starts no network
     * listener or background tasks.
     */
    public DeviceGatewayAutoConfiguration() {}

    /**
     * Validates and freezes all mandatory DEV-C01 host SPIs, optional {@link TransferBroker},
     * multi-node {@link GatewayRelay}, and qualified executors prior to route publication.
     *
     * @param properties validated externalized gateway properties
     * @param services host-registered local service table
     * @param authenticator host upgrade and grant authenticator
     * @param authorizer host dispatch and cancellation authorizer
     * @param registry host authoritative lease registry
     * @param catalog host service catalog
     * @param resolver host route resolver
     * @param journal host authoritative dispatch journal
     * @param inbox host durable receipt inbox
     * @param clock host UTC clock
     * @param transferBrokers optional unique transfer broker provider (0 or 1 bean)
     * @param relays optional unique relay provider (required unique when {@code multiNode=true})
     * @param workers borrowed bounded worker executor qualified {@code kordaDeviceWorkers}
     * @param timers borrowed bounded scheduler qualified {@code kordaDeviceTimers}
     * @return immutable validated gateway bindings
     */
    @Bean
    GatewayBindings kordaDeviceBindings(
            GatewayProperties properties,
            Services services,
            DeviceAuthenticator authenticator,
            DeviceAuthorizer authorizer,
            ConnectionRegistry registry,
            ServiceCatalog catalog,
            RouteResolver resolver,
            DispatchJournal journal,
            ReceiptInbox inbox,
            Clock clock,
            ObjectProvider<TransferBroker> transferBrokers,
            ObjectProvider<GatewayRelay> relays,
            @Qualifier("kordaDeviceWorkers") Executor workers,
            @Qualifier("kordaDeviceTimers") ScheduledExecutorService timers) {
        Objects.requireNonNull(properties, "properties");
        List<TransferBroker> brokers = transferBrokers.orderedStream().toList();
        if (brokers.size() > 1) {
            throw new IllegalStateException("Expected at most one TransferBroker bean, found " + brokers.size());
        }
        Optional<TransferBroker> broker = brokers.isEmpty() ? Optional.empty() : Optional.of(brokers.get(0));

        List<GatewayRelay> relayList = relays.orderedStream().toList();
        Optional<GatewayRelay> relay;
        if (properties.multiNode()) {
            if (relayList.size() != 1) {
                throw new IllegalStateException(
                        "multi-node=true requires exactly one GatewayRelay bean, found " + relayList.size());
            }
            relay = Optional.of(relayList.get(0));
        } else {
            if (relayList.size() > 1) {
                throw new IllegalStateException("Ambiguous GatewayRelay beans: " + relayList.size());
            }
            relay = relayList.isEmpty() ? Optional.empty() : Optional.of(relayList.get(0));
        }

        return new GatewayBindings(
                properties.path(),
                properties.allowedOrigins(),
                properties.allowNative(),
                properties.multiNode(),
                properties.drainTimeout(),
                properties.nodeId(),
                services,
                authenticator,
                authorizer,
                registry,
                catalog,
                resolver,
                journal,
                inbox,
                clock,
                broker,
                relay,
                workers,
                timers);
    }

    /**
     * Instantiates the default {@link DeviceGateway} implementation when the host has not
     * supplied a replacement {@link DeviceGateway} bean.
     *
     * @param bindings validated immutable host bindings
     * @return default {@link DeviceGateway} coordinator
     */
    @Bean
    @ConditionalOnMissingBean(value = DeviceGateway.class)
    DeviceGateway kordaDeviceGateway(GatewayBindings bindings) {
        return new DispatchCoordinator(bindings);
    }

    /**
     * Registers exactly one {@link org.springframework.web.socket.handler.TextWebSocketHandler}
     * behind {@link HandshakeGuard} at the configured literal path without wildcards or implicit
     * same-origin access.
     *
     * @param bindings validated immutable host bindings
     * @param gateway active {@link DeviceGateway} (default or host replacement)
     * @return Spring {@link WebSocketConfigurer} mapping the single DEV-C01 route
     */
    @Bean
    WebSocketConfigurer kordaDeviceRoutes(GatewayBindings bindings, DeviceGateway gateway) {
        Objects.requireNonNull(bindings, "bindings");
        Objects.requireNonNull(gateway, "gateway");
        HandshakeGuard guard = new HandshakeGuard(bindings, gateway);
        SessionHandler handler = new SessionHandler(bindings, gateway, guard);
        return registry -> {
            var registration = registry.addHandler(handler, bindings.path())
                    .addInterceptors(guard);
            if (!bindings.allowedOrigins().isEmpty()) {
                registration.setAllowedOrigins(bindings.allowedOrigins().toArray(String[]::new));
            }
        };
    }

    /**
     * Manages gateway startup and graceful shutdown at phase 0, sealing admission, invoking
     * {@link DeviceGateway#drain} once with the configured timeout, and invoking the lifecycle
     * callback exactly once after disposal.
     *
     * @param bindings validated immutable host bindings
     * @param gateway active {@link DeviceGateway}
     * @return auto-starting {@link SmartLifecycle} controller
     */
    @Bean
    SmartLifecycle kordaDeviceLifecycle(GatewayBindings bindings, DeviceGateway gateway) {
        Objects.requireNonNull(bindings, "bindings");
        Objects.requireNonNull(gateway, "gateway");
        return new GatewayLifecycle(bindings, gateway);
    }
}
