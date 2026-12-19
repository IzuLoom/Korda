package host.signalr.mvc;

import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.SignalRIdentityResolver;
import io.github.izuloom.korda.signalr.spring.SignalRMvcConfiguration;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * Plain Spring MVC 7.1.0 application configuration importing {@link SignalRMvcConfiguration} directly
 * into an {@link EnableWebMvc} context with zero Spring Boot dependency.
 * Registers all eight SR-I01 and Java-only hub endpoints, host options, security policy, and private controls.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebMvc
@Import(SignalRMvcConfiguration.class)
public class MvcApplicationConfiguration {
    /** Creates the plain MVC application configuration. */
    public MvcApplicationConfiguration() {}

    /**
     * Supplies SignalR server options applying the configured stateful reconnect buffer size.
     *
     * @param config host configuration
     * @return validated server options
     */
    @Bean
    ServerOptions serverOptions(HostConfig config) {
        ServerOptions defaults = ServerOptions.defaults();
        return new ServerOptions(
            defaults.handshakeTimeout(),
            defaults.keepAliveInterval(),
            defaults.clientTimeout(),
            defaults.maximumReceiveMessageBytes(),
            defaults.maximumParallelInvocationsPerClient(),
            defaults.streamBufferCapacity(),
            config.statefulReconnectBufferBytes()
        );
    }

    /**
     * Supplies browser origin, credential, and query-token security policy for the adapter.
     *
     * @param config host configuration
     * @return immutable SignalR security configuration
     */
    @Bean
    SignalRSecurity signalRSecurity(HostConfig config) {
        return new SignalRSecurity(
            config.allowedOrigins(),
            config.allowCredentials(),
            config.enableQueryToken()
        );
    }

    /**
     * Supplies the host-owned {@link SignalRIdentityResolver} verifying request-scoped and query credentials.
     *
     * @param tokens lab token authority
     * @param config host configuration
     * @return identity resolver bean
     */
    @Bean
    SignalRIdentityResolver signalRIdentityResolver(LabTokenService tokens, HostConfig config) {
        return new LabIdentityResolver(tokens, config.controlToken());
    }

    /**
     * Registers the {@code /default} hub endpoint.
     *
     * @param state shared observation state
     * @return {@code /default} hub endpoint
     */
    @Bean
    HubEndpoint defaultHub(LabState state) {
        return LabEndpoints.defaultHub(state);
    }

    /**
     * Registers the {@code /default-nowebsockets} hub endpoint.
     *
     * @param state shared observation state
     * @return {@code /default-nowebsockets} hub endpoint
     */
    @Bean
    HubEndpoint defaultNoWebSocketsHub(LabState state) {
        return LabEndpoints.defaultNoWebSocketsHub(state);
    }

    /**
     * Registers the {@code /authRefreshHub} hub endpoint.
     *
     * @param state shared observation state
     * @return {@code /authRefreshHub} hub endpoint
     */
    @Bean
    HubEndpoint authRefreshHub(LabState state) {
        return LabEndpoints.authRefreshHub(state);
    }

    /**
     * Registers the {@code /testhub} hub endpoint.
     *
     * @param state shared observation state
     * @return {@code /testhub} hub endpoint
     */
    @Bean
    HubEndpoint testHub(LabState state) {
        return LabEndpoints.testHub(state);
    }

    /**
     * Registers the {@code /lab} hub endpoint.
     *
     * @param state shared observation state
     * @return {@code /lab} hub endpoint
     */
    @Bean
    HubEndpoint labHub(LabState state) {
        return LabEndpoints.labHub(state);
    }

    /**
     * Registers the {@code /lab2} hub endpoint.
     *
     * @param state shared observation state
     * @return {@code /lab2} hub endpoint
     */
    @Bean
    HubEndpoint lab2Hub(LabState state) {
        return LabEndpoints.lab2Hub(state);
    }

    /**
     * Registers the Java-only {@code /chat} hub endpoint.
     *
     * @param state shared observation state
     * @param config host configuration selecting normal or extended mode
     * @return {@code /chat} hub endpoint
     */
    @Bean
    HubEndpoint chatHub(LabState state, HostConfig config) {
        return LabEndpoints.chatHub(state, config.chatExtended());
    }

    /**
     * Registers the Java-only {@code /anonymous} hub endpoint.
     *
     * @param state shared observation state
     * @return {@code /anonymous} hub endpoint
     */
    @Bean
    HubEndpoint anonymousHub(LabState state) {
        return LabEndpoints.anonymousHub(state);
    }

    /**
     * Registers the lab control and {@code /health} MVC controller.
     *
     * @param config host configuration
     * @param state shared observation state
     * @param tokens lab token authority
     * @param provenance startup provenance report
     * @param serverProvider lazy provider for {@link SignalRServer}
     * @param addressesSupplier supplier of bound listener addresses
     * @param shutdownAction asynchronous shutdown callback
     * @return control controller bean
     */
    @Bean
    LabControlController labControlController(
            HostConfig config,
            LabState state,
            LabTokenService tokens,
            HostProvenance.Report provenance,
            ObjectProvider<SignalRServer> serverProvider,
            Supplier<LabControlController.BoundAddresses> addressesSupplier,
            Runnable shutdownAction) {
        return new LabControlController(
            config, state, tokens, provenance, serverProvider, addressesSupplier, shutdownAction);
    }
}
