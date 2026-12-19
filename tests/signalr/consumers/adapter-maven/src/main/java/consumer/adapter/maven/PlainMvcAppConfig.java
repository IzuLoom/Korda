package consumer.adapter.maven;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.spring.SignalRIdentityResolver;
import io.github.izuloom.korda.signalr.spring.SignalRMvcConfiguration;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * Plain Spring MVC configuration importing {@link SignalRMvcConfiguration} without Spring Boot,
 * registering the {@code /chat} hub endpoint, bearer-token identity resolver, and default security policy.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebMvc
@Import(SignalRMvcConfiguration.class)
public class PlainMvcAppConfig {

    /** Creates the plain Spring MVC consumer configuration instance. */
    public PlainMvcAppConfig() {}

    /**
     * Registers the {@code /chat} hub endpoint with {@code Echo} and {@code Mirror} targets protected
     * by authenticated connection admission and {@code scope=chat} invocation checks.
     *
     * @return immutable {@code /chat} hub endpoint bean
     */
    @Bean
    public HubEndpoint chatHub() {
        HubAccess policy = new HubAccess() {
            /**
             * Admits only authenticated identities to {@code /chat}.
             *
             * @param path registered hub path
             * @param id verified caller identity
             * @return {@code true} when authenticated
             */
            @Override
            public boolean allowConnection(String path, HubIdentity id) {
                return id.authenticated();
            }

            /**
             * Permits invocations only when the verified identity carries {@code scope=chat}.
             *
             * @param call active invocation context
             * @param target canonical target name
             * @return {@code true} when {@code scope} contains {@code "chat"}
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
     * Resolves {@code Authorization: Bearer chat-ok} into an authenticated {@link HubIdentity} carrying
     * {@code scope=["chat"]}, returning {@link Optional#empty()} for missing or invalid credentials.
     *
     * @return synchronous servlet identity resolver bean
     */
    @Bean
    public SignalRIdentityResolver identities() {
        return (request, queryAccessToken) -> {
            String auth = request.getHeader("Authorization");
            if (!"Bearer chat-ok".equals(auth)) {
                return Optional.empty();
            }
            return Optional.of(new HubIdentity(
                    true,
                    "https://issuer.example",
                    "tenant-a",
                    "mvc-user",
                    Optional.of("mvc-user"),
                    Map.of("scope", List.of("chat")),
                    Optional.empty()));
        };
    }

    /**
     * Supplies a strict default {@link SignalRSecurity} policy denying cross-origin requests and query tokens.
     *
     * @return immutable security policy bean
     */
    @Bean
    public SignalRSecurity security() {
        return new SignalRSecurity(Set.of(), false, false);
    }
}
