package host.signalr.boot;

import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.SignalRIdentityResolver;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import jakarta.servlet.DispatcherType;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.EnumSet;
import java.util.function.Supplier;
import org.apache.catalina.connector.Connector;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

/**
 * Automatic Spring Boot 4.2.0 servlet configuration relying strictly on {@link EnableAutoConfiguration}
 * and {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports} without
 * importing {@code SignalRMvcConfiguration} directly.
 */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
public class BootApplicationConfiguration {
    /** Creates the automatic Spring Boot acceptance application configuration. */
    public BootApplicationConfiguration() {}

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

    /**
     * Registers the async-enabled {@link LabAuthFilter} ahead of {@code DispatcherServlet} when Spring Security
     * is not managing the filter chain directly.
     *
     * @param config host configuration
     * @param tokens lab token authority
     * @return filter registration bean
     */
    @Bean
    FilterRegistrationBean<LabAuthFilter> labAuthFilterRegistration(HostConfig config, LabTokenService tokens) {
        FilterRegistrationBean<LabAuthFilter> reg = new FilterRegistrationBean<>(new LabAuthFilter(tokens));
        reg.setAsyncSupported(true);
        reg.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR));
        reg.addUrlPatterns("/*");
        reg.setOrder(-100);
        reg.setEnabled(!config.securityEnabled());
        return reg;
    }

    /**
     * Customizes embedded Tomcat 11 for loopback HTTP and/or private-CA HTTPS binding on ephemeral ports.
     *
     * @param config host configuration
     * @return Tomcat web server customizer
     */
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> tomcatTlsCustomizer(HostConfig config) {
        return factory -> {
            if (config.httpsOnly() && config.tlsCertPath() != null) {
                factory.addConnectorCustomizers(connector -> {
                    try {
                        HostTls.configureHttpsConnector(
                            connector, config.tlsCertPath(), config.tlsKeyPath(), config.tlsPassword());
                    } catch (IOException | GeneralSecurityException ex) {
                        throw new IllegalStateException("Failed to configure HTTPS-only Tomcat connector", ex);
                    }
                });
            } else if (config.tlsCertPath() != null) {
                try {
                    Connector httpsConnector = HostTls.createHttpsConnector(
                        config.tlsCertPath(), config.tlsKeyPath(), config.tlsPassword());
                    factory.addAdditionalConnectors(httpsConnector);
                } catch (IOException | GeneralSecurityException ex) {
                    throw new IllegalStateException("Failed to add HTTPS Tomcat connector", ex);
                }
            }
        };
    }
}
