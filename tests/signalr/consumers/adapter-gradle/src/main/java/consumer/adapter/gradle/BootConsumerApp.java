package consumer.adapter.gradle;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.spring.SignalRIdentityResolver;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.context.annotation.Bean;

/**
 * Standalone Spring Boot 4.2.0 consumer application relying strictly on {@link EnableAutoConfiguration}
 * and {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports} to activate
 * {@code SignalRAutoConfiguration} without manually importing {@code SignalRMvcConfiguration}.
 */
@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
public class BootConsumerApp {
    /** Creates the Spring Boot consumer configuration instance. */
    public BootConsumerApp() {}

    /**
     * Registers the {@code /chat} hub endpoint exposing {@code Echo} and {@code Mirror}, requiring
     * authentication for connections and the {@code chat} scope claim for invocations.
     *
     * @return immutable {@code /chat} hub endpoint
     */
    @Bean
    public HubEndpoint chatHub() {
        HubAccess policy = new HubAccess() {
            /**
             * Admits authenticated principals to {@code /chat}.
             *
             * @param path hub path
             * @param identity verified caller identity
             * @return {@code true} when authenticated
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return identity.authenticated();
            }

            /**
             * Admits invocations only when the caller holds the {@code chat} scope claim.
             *
             * @param call current invocation context
             * @param target canonical target name
             * @return {@code true} when {@code scope} contains {@code chat}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return call.identity().claims().getOrDefault("scope", List.of()).contains("chat");
            }
        };
        HubCodec<String> text = HubCodecs.text();
        return HubEndpoint.builder("/chat", policy)
            .method("Echo", a -> a.next(text), text, (call, s) -> CompletableFuture.completedFuture(s))
            .stream("Mirror", a -> a.upload(text), text, (call, input) -> input)
            .build();
    }

    /**
     * Supplies the host-owned {@link SignalRIdentityResolver} mapping static bearer tokens to verified
     * {@link HubIdentity} instances and rejecting missing, unknown, or query-carried credentials.
     *
     * @return bearer-token identity resolver bean
     */
    @Bean
    public SignalRIdentityResolver identities() {
        return (request, queryToken) -> {
            if (queryToken.isPresent()) {
                return Optional.empty();
            }
            String authorization = request.getHeader("Authorization");
            if ("Bearer chat-ok".equals(authorization)) {
                return Optional.of(new HubIdentity(
                    true,
                    "https://issuer.adapter.gradle",
                    "tenant-boot",
                    "subject-chat-ok",
                    Optional.of("user-chat-ok"),
                    Map.of("scope", List.of("chat")),
                    Optional.of(Instant.now().plusSeconds(3600))
                ));
            }
            if ("Bearer no-scope".equals(authorization)) {
                return Optional.of(new HubIdentity(
                    true,
                    "https://issuer.adapter.gradle",
                    "tenant-boot",
                    "subject-no-scope",
                    Optional.of("user-no-scope"),
                    Map.of("scope", List.of("readonly")),
                    Optional.of(Instant.now().plusSeconds(3600))
                ));
            }
            return Optional.empty();
        };
    }

    /**
     * Configures SignalR browser security permitting only {@code https://allowed.example}.
     *
     * @return immutable SignalR security configuration
     */
    @Bean
    public SignalRSecurity security() {
        return new SignalRSecurity(Set.of("https://allowed.example"), false, false);
    }

    /**
     * Configures embedded Tomcat 11 bound strictly to loopback {@code 127.0.0.1} on an ephemeral port.
     *
     * @return loopback-bound Tomcat servlet web server factory
     */
    @Bean
    public TomcatServletWebServerFactory servletWebServerFactory() {
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(0);
        try {
            factory.setAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
        } catch (UnknownHostException ex) {
            throw new IllegalStateException("Failed to construct loopback IPv4 address 127.0.0.1", ex);
        }
        return factory;
    }
}
