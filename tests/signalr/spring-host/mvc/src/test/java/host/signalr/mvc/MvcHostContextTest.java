package host.signalr.mvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.SignalRIdentityResolver;
import io.github.izuloom.korda.signalr.spring.SignalRMvcConfiguration;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * Standalone plain MVC 7.1.0 + embedded Tomcat 11.0.27 context, wiring, negative-startup, and lifecycle tests
 * covering SR-S01 against the sealed {@code signalr-spring} artifact with zero Spring Boot on classpath.
 */
public final class MvcHostContextTest {
    /** Creates the plain MVC context verification test class. */
    public MvcHostContextTest() {}

    /**
     * Verifies startup provenance checks pass, Boot cannot load, single {@code signalRServer} and
     * {@code signalRHandlerMapping} (order -1) activate at root and {@code /app}, unrelated {@code /health}
     * keeps working, and double-close shuts down cleanly.
     *
     * @throws Exception if server startup or HTTP verification fails
     */
    @Test
    void mvcSecuredRootAndSubContextWiringAndShutdown() throws Exception {
        for (String contextPath : List.of("", "/app")) {
            HostConfig cfg = new HostConfig(
                "0123456789abcdef0123456789abcdef",
                "abcdef0123456789abcdef0123456789",
                "ctrl-secret-value-0001",
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8),
                null, null, null, false, 100_000,
                contextPath, false, true, false, false, Set.of(), false);
            HostProvenance.Report provenance = HostProvenance.verify(true, false);
            assertEquals("7.1.0", provenance.runtimeVersions().get("spring"));
            assertEquals("7.2.0", provenance.runtimeVersions().get("springSecurity"));
            assertEquals("3.1.8", provenance.runtimeVersions().get("jacksonCore"));
            assertTrue(provenance.libraryHashes().get("signalr").matches("^[0-9a-f]{64}$"));
            assertTrue(provenance.libraryHashes().get("signalr-spring").matches("^[0-9a-f]{64}$"));

            LabState state = new LabState();
            LabTokenService tokens = new LabTokenService(cfg.authSecret());
            MvcHostServer server = new MvcHostServer(cfg, state, tokens, provenance);
            try {
                LabControlController.BoundAddresses bound = server.start();
                AnnotationConfigWebApplicationContext ctx = server.applicationContext();
                assertEquals(1, ctx.getBeansOfType(SignalRServer.class).size());
                HandlerMapping mapping = ctx.getBean("signalRHandlerMapping", HandlerMapping.class);
                assertNotNull(mapping);
                if (mapping instanceof Ordered ordered) {
                    assertEquals(-1, ordered.getOrder());
                }

                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
                HttpResponse<String> health = http.send(
                    HttpRequest.newBuilder(URI.create(bound.primaryUri() + "/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(200, health.statusCode());
                assertEquals("ok", health.body());

                HttpResponse<String> unauthChallenge = http.send(
                    HttpRequest.newBuilder(URI.create(bound.primaryUri() + "/__lab/challenge")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(401, unauthChallenge.statusCode());

                HttpResponse<String> challenge = http.send(
                    HttpRequest.newBuilder(URI.create(bound.primaryUri() + "/__lab/challenge"))
                        .header("X-Lab-Control-Token", cfg.controlToken())
                        .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(200, challenge.statusCode());
                Map<String, Object> body = HostJson.parseObject(challenge.body());
                assertEquals("java-host", body.get("role"));
                assertEquals("mvc", body.get("profile"));
                assertEquals(cfg.challenge(), body.get("challenge"));
            } finally {
                server.close();
                server.close();
            }
        }
    }

    /**
     * Verifies SR-S01 negative startup controls: explicit import with zero endpoints, duplicate paths,
     * reserved child path collisions, multiple optional beans, and query token mode without a custom resolver.
     */
    @Test
    void negativeStartupControlsFailClosed() {
        assertThrows(Exception.class, () -> refreshContext(ZeroEndpointsConfig.class));
        assertThrows(Exception.class, () -> refreshContext(DuplicatePathConfig.class));
        assertThrows(Exception.class, () -> refreshContext(ReservedChildPathConfig.class));
        assertThrows(Exception.class, () -> refreshContext(MultipleOptionsConfig.class));
        assertThrows(Exception.class, () -> refreshContext(MultipleSecurityConfig.class));
        assertThrows(Exception.class, () -> refreshContext(MultipleResolversConfig.class));
        assertThrows(Exception.class, () -> refreshContext(QueryTokenWithoutResolverConfig.class));
    }

    /**
     * Refreshes an isolated non-overriding Spring MVC context and closes it immediately.
     *
     * @param configClass configuration class to load
     */
    private static void refreshContext(Class<?> configClass) {
        AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext();
        ctx.setAllowBeanDefinitionOverriding(false);
        ctx.register(configClass);
        try {
            ctx.refresh();
        } finally {
            ctx.close();
        }
    }

    /**
     * Creates a minimal endpoint at {@code path} for negative startup configuration trials.
     *
     * @param path hub endpoint path
     * @return minimal hub endpoint
     */
    private static HubEndpoint minimalEndpoint(String path) {
        return HubEndpoint.builder(path, new HubAccess() {
            /**
             * Admits authenticated connections.
             *
             * @param p path
             * @param id identity
             * @return true if authenticated
             */
            @Override
            public boolean allowConnection(String p, HubIdentity id) {
                return id.authenticated();
            }

            /**
             * Admits authenticated invocations.
             *
             * @param call call context
             * @param target target name
             * @return true if authenticated
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return call.identity().authenticated();
            }
        }).build();
    }

    /** Negative fixture importing {@link SignalRMvcConfiguration} with zero endpoints. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class ZeroEndpointsConfig {
        /** Creates the zero-endpoint negative fixture. */
        ZeroEndpointsConfig() {}
    }

    /** Negative fixture registering two endpoints with identical path {@code /dup}. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class DuplicatePathConfig {
        /** Creates the duplicate-path negative fixture. */
        DuplicatePathConfig() {}

        /**
         * First {@code /dup} endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint first() {
            return minimalEndpoint("/dup");
        }

        /**
         * Second colliding {@code /dup} endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint second() {
            return minimalEndpoint("/dup");
        }
    }

    /** Negative fixture registering an endpoint under another endpoint's reserved {@code /negotiate} child path. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class ReservedChildPathConfig {
        /** Creates the reserved-child negative fixture. */
        ReservedChildPathConfig() {}

        /**
         * Parent {@code /hub} endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint parent() {
            return minimalEndpoint("/hub");
        }

        /**
         * Colliding {@code /hub/negotiate} endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint child() {
            return minimalEndpoint("/hub/negotiate");
        }
    }

    /** Negative fixture registering two {@link ServerOptions} beans. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class MultipleOptionsConfig {
        /** Creates the duplicate-options negative fixture. */
        MultipleOptionsConfig() {}

        /**
         * Valid endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint hub() {
            return minimalEndpoint("/one");
        }

        /**
         * First options bean.
         *
         * @return default options
         */
        @Bean
        ServerOptions optionsA() {
            return ServerOptions.defaults();
        }

        /**
         * Second options bean causing ambiguity failure.
         *
         * @return default options
         */
        @Bean
        ServerOptions optionsB() {
            return ServerOptions.defaults();
        }
    }

    /** Negative fixture registering two {@link SignalRSecurity} beans. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class MultipleSecurityConfig {
        /** Creates the duplicate-security negative fixture. */
        MultipleSecurityConfig() {}

        /**
         * Valid endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint hub() {
            return minimalEndpoint("/one");
        }

        /**
         * First security bean.
         *
         * @return security config
         */
        @Bean
        SignalRSecurity secA() {
            return new SignalRSecurity(Set.of(), false, false);
        }

        /**
         * Second security bean causing ambiguity failure.
         *
         * @return security config
         */
        @Bean
        SignalRSecurity secB() {
            return new SignalRSecurity(Set.of(), false, false);
        }
    }

    /** Negative fixture registering two {@link SignalRIdentityResolver} beans. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class MultipleResolversConfig {
        /** Creates the duplicate-resolver negative fixture. */
        MultipleResolversConfig() {}

        /**
         * Valid endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint hub() {
            return minimalEndpoint("/one");
        }

        /**
         * First resolver bean.
         *
         * @return identity resolver
         */
        @Bean
        SignalRIdentityResolver resA() {
            return (req, tok) -> Optional.empty();
        }

        /**
         * Second resolver bean causing ambiguity failure.
         *
         * @return identity resolver
         */
        @Bean
        SignalRIdentityResolver resB() {
            return (req, tok) -> Optional.empty();
        }
    }

    /** Negative fixture enabling query access tokens without supplying a custom {@link SignalRIdentityResolver}. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class QueryTokenWithoutResolverConfig {
        /** Creates the query-token-without-resolver negative fixture. */
        QueryTokenWithoutResolverConfig() {}

        /**
         * Valid endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint hub() {
            return minimalEndpoint("/one");
        }

        /**
         * Security policy enabling query tokens without a host resolver bean.
         *
         * @return query-enabled security policy
         */
        @Bean
        SignalRSecurity querySecurity() {
            return new SignalRSecurity(Set.of(), false, true);
        }
    }
}
