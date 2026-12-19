package host.signalr.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.SignalRMvcConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Standalone Spring Boot 4.2.0 auto-configuration, back-off, precedence, security, and lifecycle tests
 * covering SR-S01 against the sealed {@code signalr-spring} artifact.
 */
public final class BootHostContextTest {
    /** Creates the Spring Boot context verification test class. */
    public BootHostContextTest() {}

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
        var validated = tokens.validate(minted.token());
        assertTrue(validated.isPresent());
        assertEquals("userA", validated.get().subject());
        assertEquals("tenant1", validated.get().tenant());
        assertEquals(List.of("protected", "chat"), validated.get().claims().get("scope"));
    }

    /**
     * Verifies Boot auto-configuration activates solely via {@code AutoConfiguration.imports} (without
     * {@code @Import(SignalRMvcConfiguration.class)}) at root and {@code /app} with Security 7.2.0 active.
     *
     * @throws Exception if startup or HTTP verification fails
     */
    @Test
    void bootAutoConfigSecuredRootAndSubContextAndShutdown() throws Exception {
        for (String contextPath : List.of("", "/app")) {
            HostConfig cfg = new HostConfig(
                "0123456789abcdef0123456789abcdef",
                "abcdef0123456789abcdef0123456789",
                "ctrl-boot-secret-0001",
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8),
                null, null, null, false, 100_000,
                contextPath, false, true, false, false, Set.of(), false);
            HostProvenance.Report provenance = HostProvenance.verify(true, false);
            assertEquals("4.2.0", provenance.runtimeVersions().get("springBoot"));
            assertEquals("7.1.0", provenance.runtimeVersions().get("spring"));
            assertEquals("7.2.0", provenance.runtimeVersions().get("springSecurity"));
            assertEquals("3.1.8", provenance.runtimeVersions().get("jacksonCore"));

            LabState state = new LabState();
            LabTokenService tokens = new LabTokenService(cfg.authSecret());
            BootHostServer server = new BootHostServer(cfg, state, tokens, provenance);
            try {
                LabControlController.BoundAddresses bound = server.start();
                ConfigurableApplicationContext ctx = server.applicationContext();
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

                HttpResponse<String> unauth = http.send(
                    HttpRequest.newBuilder(URI.create(bound.primaryUri() + "/__lab/challenge")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(401, unauth.statusCode());

                HttpResponse<String> challenge = http.send(
                    HttpRequest.newBuilder(URI.create(bound.primaryUri() + "/__lab/challenge"))
                        .header("X-Lab-Control-Token", cfg.controlToken())
                        .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(200, challenge.statusCode());
                Map<String, Object> body = HostJson.parseObject(challenge.body());
                assertEquals("java-host", body.get("role"));
                assertEquals("boot", body.get("profile"));
                assertEquals(cfg.challenge(), body.get("challenge"));
            } finally {
                server.close();
                server.close();
            }
        }
    }

    /**
     * Verifies Boot auto-configuration backs off cleanly when zero endpoints exist, when
     * {@code korda.signalr.enabled=false}, in a non-servlet context, when a user supplies a {@link SignalRServer},
     * and avoids duplication alongside manual {@link SignalRMvcConfiguration} import.
     */
    @Test
    void bootAutoConfigBackoffAndPrecedenceConditions() {
        // 1. Zero endpoints -> backs off cleanly.
        try (ConfigurableApplicationContext ctx = runBoot(ZeroEndpointsApp.class, WebApplicationType.SERVLET, Map.of())) {
            assertEquals(0, ctx.getBeansOfType(SignalRServer.class).size());
            assertFalse(ctx.containsBean("signalRHandlerMapping"));
        }

        // 2. korda.signalr.enabled=false -> backs off cleanly even when endpoints exist.
        try (ConfigurableApplicationContext ctx = runBoot(
                SingleEndpointApp.class, WebApplicationType.SERVLET, Map.of("korda.signalr.enabled", "false"))) {
            assertEquals(0, ctx.getBeansOfType(SignalRServer.class).size());
            assertFalse(ctx.containsBean("signalRHandlerMapping"));
        }

        // 3. Non-servlet context -> backs off cleanly.
        try (ConfigurableApplicationContext ctx = runBoot(SingleEndpointApp.class, WebApplicationType.NONE, Map.of())) {
            assertEquals(0, ctx.getBeansOfType(SignalRServer.class).size());
            assertFalse(ctx.containsBean("signalRHandlerMapping"));
        }

        // 4. Manual @Import(SignalRMvcConfiguration.class) alongside Boot -> single server, even with switch off.
        try (ConfigurableApplicationContext ctx = runBoot(
                ManualImportApp.class, WebApplicationType.SERVLET, Map.of("korda.signalr.enabled", "false"))) {
            assertEquals(1, ctx.getBeansOfType(SignalRServer.class).size());
            assertTrue(ctx.containsBean("signalRHandlerMapping"));
        }

        // 5. User-supplied SignalRServer -> Boot backs off and user server survives context destruction.
        ExecutorService appExec = Executors.newFixedThreadPool(2);
        ScheduledExecutorService sched = Executors.newScheduledThreadPool(1);
        SignalRServer userServer = SignalRServer.create(
            List.of(minimalEndpoint("/user")), ServerOptions.defaults(), appExec, sched);
        try {
            UserSuppliedServerApp.USER_SERVER = userServer;
            try (ConfigurableApplicationContext ctx = runBoot(
                    UserSuppliedServerApp.class, WebApplicationType.SERVLET, Map.of())) {
                assertEquals(1, ctx.getBeansOfType(SignalRServer.class).size());
                assertSame(userServer, ctx.getBean(SignalRServer.class));
                assertFalse(ctx.containsBean("signalRHandlerMapping"));
            }
            // User-supplied server remains usable after Boot context closes (adapter did not destroy it).
            assertNotNull(userServer.clients("/user"));
        } finally {
            UserSuppliedServerApp.USER_SERVER = null;
            userServer.shutdown().toCompletableFuture().join();
            appExec.shutdownNow();
            sched.shutdownNow();
        }
    }

    /**
     * Launches a quiet loopback Spring Boot context with bean overriding disabled.
     *
     * @param source root Boot configuration class
     * @param webType servlet or non-servlet web type
     * @param extraProps extra property overrides
     * @return started configurable application context
     */
    private static ConfigurableApplicationContext runBoot(
            Class<?> source,
            WebApplicationType webType,
            Map<String, Object> extraProps) {
        SpringApplication app = new SpringApplication(source);
        app.setBannerMode(Banner.Mode.OFF);
        app.setWebApplicationType(webType);
        app.setAllowBeanDefinitionOverriding(false);
        app.setRegisterShutdownHook(false);
        Map<String, Object> props = new java.util.LinkedHashMap<>();
        props.put("server.address", "127.0.0.1");
        props.put("server.port", "0");
        props.put("logging.level.root", "WARN");
        props.put("spring.main.log-startup-info", "false");
        props.putAll(extraProps);
        app.setDefaultProperties(props);
        return app.run();
    }

    /**
     * Creates a minimal hub endpoint for Boot condition testing.
     *
     * @param path endpoint path
     * @return hub endpoint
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

    /** Boot test configuration with zero endpoints. */
    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class ZeroEndpointsApp {
        /** Creates the zero-endpoint Boot test configuration. */
        ZeroEndpointsApp() {}
    }

    /** Boot test configuration with one endpoint and automatic configuration only. */
    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class SingleEndpointApp {
        /** Creates the single-endpoint Boot test configuration. */
        SingleEndpointApp() {}

        /**
         * Registers one endpoint at {@code /one}.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint oneHub() {
            return minimalEndpoint("/one");
        }
    }

    /** Boot test configuration explicitly importing {@link SignalRMvcConfiguration} alongside auto-config. */
    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(SignalRMvcConfiguration.class)
    static class ManualImportApp {
        /** Creates the manual-import Boot test configuration. */
        ManualImportApp() {}

        /**
         * Registers one endpoint at {@code /manual}.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint manualHub() {
            return minimalEndpoint("/manual");
        }
    }

    /** Boot test configuration exposing a pre-existing user-owned {@link SignalRServer}. */
    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class UserSuppliedServerApp {
        /** Holder for the externally managed server instance during the test. */
        static volatile SignalRServer USER_SERVER;

        /** Creates the user-supplied server Boot test configuration. */
        UserSuppliedServerApp() {}

        /**
         * Registers a hub endpoint bean.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint userHub() {
            return minimalEndpoint("/user");
        }

        /**
         * Exposes the externally managed {@link SignalRServer} without container-triggered destroy.
         *
         * @return user-owned server
         */
        @Bean(destroyMethod = "")
        SignalRServer customServer() {
            return USER_SERVER;
        }
    }
}
