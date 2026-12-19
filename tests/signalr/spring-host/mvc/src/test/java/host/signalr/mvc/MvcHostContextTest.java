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
import jakarta.servlet.ServletContext;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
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
     * Verifies {@link HostJson} preserves {@link Long} vs {@link Double} types and {@link LabTokenService}
     * round-trips signed tokens with expiry and scopes cleanly.
     */
    @Test
    void hostJsonNumberTypesAndTokenRoundTrip() {
        Map<String, Object> parsed = HostJson.parseObject("{\"i\":1797688092,\"f\":1.5}");
        assertEquals(Long.class, parsed.get("i").getClass());
        assertEquals(1797688092L, parsed.get("i"));
        assertEquals(Double.class, parsed.get("f").getClass());
        LabTokenService tokens = new LabTokenService("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
        LabTokenService.MintedToken minted = tokens.mint("userA", "tenant1", List.of("protected", "chat"), 300L, null, null);
        Optional<HubIdentity> validated = tokens.validate(minted.token());
        assertTrue(validated.isPresent());
        assertEquals("userA", validated.get().subject());
        assertEquals("tenant1", validated.get().tenant());
        assertEquals(List.of("protected", "chat"), validated.get().claims().get("scope"));
    }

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
     * Verifies SR-S01 negative startup controls: after proving the isolated {@link ServletContext} refresh helper
     * succeeds on a valid single-hub configuration, asserts that zero endpoints, duplicate paths, reserved child
     * path collisions, multiple optional beans, and query token mode without a custom resolver each fail with
     * their intended SignalR cause rather than unrelated wiring or linkage errors.
     */
    @Test
    void negativeStartupControlsFailClosed() {
        // Positive control proving refreshContext() succeeds on a valid configuration with the ServletContext proxy.
        refreshContext(ValidSingleHubConfig.class);

        assertStartupFailure(ZeroEndpointsConfig.class, "endpoint");
        assertStartupFailure(DuplicatePathConfig.class, "duplicate", "collid", "path", "/dup");
        assertStartupFailure(ReservedChildPathConfig.class, "negotiate", "reserved", "collid", "subroute", "path");
        assertStartupFailure(MultipleOptionsConfig.class, "serveroptions", "multiple", "at most one", "unique", "expected single");
        assertStartupFailure(MultipleSecurityConfig.class, "signalrsecurity", "multiple", "at most one", "unique", "expected single");
        assertStartupFailure(MultipleResolversConfig.class, "signalridentityresolver", "multiple", "at most one", "unique", "expected single");
        assertStartupFailure(QueryTokenWithoutResolverConfig.class, "query", "resolver");
    }

    /**
     * Refreshes an isolated non-overriding Spring MVC context bound to a minimal {@link ServletContext} proxy
     * and asserts it fails with a cause matching at least one expected diagnostic token (and never a LinkageError).
     *
     * @param configClass negative configuration class to load
     * @param expectedTokens case-insensitive substrings identifying the intended SignalR rejection cause
     */
    private static void assertStartupFailure(Class<?> configClass, String... expectedTokens) {
        Exception thrown = assertThrows(Exception.class, () -> refreshContext(configClass),
            "Expected startup rejection for " + configClass.getSimpleName());
        StringBuilder chain = new StringBuilder();
        Throwable cur = thrown;
        while (cur != null) {
            if (cur instanceof LinkageError) {
                throw new AssertionError("Startup failure for " + configClass.getSimpleName()
                    + " caused by unexpected LinkageError: " + cur, cur);
            }
            if (cur.getMessage() != null) {
                chain.append(cur.getMessage()).append(' ');
            }
            cur = cur.getCause();
        }
        String lower = chain.toString().toLowerCase(Locale.ROOT);
        boolean matched = false;
        for (String token : expectedTokens) {
            if (lower.contains(token.toLowerCase(Locale.ROOT))) {
                matched = true;
                break;
            }
        }
        assertTrue(matched, "Unexpected startup failure cause for " + configClass.getSimpleName()
            + " (expected one of " + List.of(expectedTokens) + "): " + chain);
    }

    /**
     * Refreshes an isolated non-overriding Spring MVC context with a minimal {@link ServletContext} proxy
     * and closes it cleanly.
     *
     * @param configClass configuration class to load
     */
    private static void refreshContext(Class<?> configClass) {
        AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext();
        ctx.setAllowBeanDefinitionOverriding(false);
        ctx.setServletContext(minimalServletContext());
        ctx.register(configClass);
        try {
            ctx.refresh();
            assertEquals(1, ctx.getBeansOfType(SignalRServer.class).size());
            assertNotNull(ctx.getBean("signalRHandlerMapping", HandlerMapping.class));
        } finally {
            ctx.close();
        }
    }

    /**
     * Builds a minimal {@link ServletContext} dynamic proxy sufficient for {@link EnableWebMvc} context refresh
     * without starting a full container.
     *
     * @return minimal servlet context proxy
     */
    private static ServletContext minimalServletContext() {
        Map<String, Object> attrs = new java.util.concurrent.ConcurrentHashMap<>();
        return (ServletContext) Proxy.newProxyInstance(
            ServletContext.class.getClassLoader(),
            new Class<?>[] { ServletContext.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getContextPath" -> "";
                case "getMajorVersion" -> 6;
                case "getMinorVersion" -> 1;
                case "getEffectiveMajorVersion" -> 6;
                case "getEffectiveMinorVersion" -> 1;
                case "getServletContextName" -> "mvc-negative-test";
                case "getClassLoader" -> MvcHostContextTest.class.getClassLoader();
                case "getAttribute" -> attrs.get(args[0]);
                case "setAttribute" -> {
                    attrs.put((String) args[0], args[1]);
                    yield null;
                }
                case "removeAttribute" -> {
                    attrs.remove(args[0]);
                    yield null;
                }
                case "getAttributeNames" -> Collections.enumeration(attrs.keySet());
                case "getInitParameterNames" -> Collections.emptyEnumeration();
                case "getResourcePaths" -> Set.of();
                case "getVirtualServerName" -> "localhost";
                default -> {
                    Class<?> ret = method.getReturnType();
                    if (ret == boolean.class) {
                        yield false;
                    }
                    if (ret == int.class) {
                        yield 0;
                    }
                    if (ret == long.class) {
                        yield 0L;
                    }
                    yield null;
                }
            });
    }

    /** Positive control fixture registering one valid endpoint at {@code /valid}. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class ValidSingleHubConfig {
        /** Creates the valid single-hub positive control fixture. */
        ValidSingleHubConfig() {}

        /**
         * Registers one valid hub endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint validHub() {
            return minimalEndpoint("/valid");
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
