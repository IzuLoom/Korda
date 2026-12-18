package io.github.izuloom.korda.device.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.CatalogChange;
import io.github.izuloom.korda.device.CatalogPage;
import io.github.izuloom.korda.device.ConnectionRegistry;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.GatewayRelay;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptInbox;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.RouteResolver;
import io.github.izuloom.korda.device.ServiceCatalog;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.TransferBroker;
import io.github.izuloom.korda.device.Verdict;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;

/**
 * Spring Boot 4.2 servlet auto-configuration contract tests covering DEV-G01, DEV-D13,
 * mandatory annotations, {@code AutoConfiguration.imports}, strict {@link GatewayProperties}
 * validation, replacement gateway wiring, optional unique {@link TransferBroker}, and lifecycle
 * shutdown.
 */
final class AutoConfigurationTest {

    /** Verifies all six mandatory annotations and exact AutoConfiguration.imports entry. */
    @Test
    void verifiesMandatoryAnnotationsAndImportsResource() throws Exception {
        Class<?> cls = DeviceGatewayAutoConfiguration.class;
        assertTrue(cls.isAnnotationPresent(AutoConfiguration.class));
        assertTrue(cls.isAnnotationPresent(ConditionalOnClass.class));
        assertTrue(cls.isAnnotationPresent(ConditionalOnWebApplication.class));
        assertTrue(cls.isAnnotationPresent(ConditionalOnProperty.class));
        assertTrue(cls.isAnnotationPresent(EnableConfigurationProperties.class));
        assertTrue(cls.isAnnotationPresent(EnableWebSocket.class));

        try (InputStream in = cls.getClassLoader().getResourceAsStream(
                "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports")) {
            assertNotNull(in);
            assertEquals(
                    "io.github.izuloom.korda.device.spring.DeviceGatewayAutoConfiguration\n",
                    new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertNotNull(new DeviceGatewayAutoConfiguration());
    }

    /** Verifies strict GatewayProperties validation for origins, paths, drainTimeout and nodeId. */
    @Test
    void validatesGatewayPropertiesStrictly() {
        GatewayProperties valid = new GatewayProperties(
                true, "/custom/v1", List.of("https://app.example.com"), false, false, Duration.ofSeconds(5), "node-1");
        assertEquals("GatewayProperties", valid.toString());
        assertEquals("/custom/v1", valid.path());

        assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                true, "/korda/device/v1", List.of(), false, false, Duration.ofSeconds(10), "n1"));
        assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                true, "/korda/device/v1", List.of("https://*.example.com"), false, false, Duration.ofSeconds(10), "n1"));
        assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                true, "/korda/device/v1", List.of("http://example.com"), false, false, Duration.ofSeconds(10), "n1"));
        assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                true, "/korda/device/v1", List.of("https://example.com/path"), false, false, Duration.ofSeconds(10), "n1"));
        assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                true, "/korda/*/v1", List.of(), true, false, Duration.ofSeconds(10), "n1"));
        assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                true, "/korda/device/v1", List.of(), true, false, Duration.ofMillis(60_001), "n1"));
        assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                true, "/korda/device/v1", List.of(), true, false, Duration.ofSeconds(10), null));
        assertThrows(IllegalArgumentException.class, () -> new GatewayProperties(
                true, "/korda/device/v1", List.of(), true, false, Duration.ofSeconds(10), "bad/node"));
    }

    /** Covers DEV-G01 disabled, non-servlet, valid enabled, replacement gateway, and invalid configs. */
    @Test
    void devG01AndD13ServletContextMatrix() {
        // 1. Disabled by default: zero gateway beans and zero routes.
        try (ConfigurableApplicationContext ctx = runServlet(FullHostConfig.class, Map.of(
                "server.port", "0"))) {
            assertTrue(ctx.getBeansOfType(DeviceGateway.class).isEmpty());
            assertFalse(ctx.containsBean("kordaDeviceRoutes"));
            assertFalse(ctx.containsBean("kordaDeviceLifecycle"));
        }

        // 2. Non-servlet context does not activate even if enabled=true.
        SpringApplication nonServlet = new SpringApplication(FullHostConfig.class);
        nonServlet.setWebApplicationType(WebApplicationType.NONE);
        nonServlet.setDefaultProperties(Map.of(
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allow-native", "true",
                "korda.device.gateway.node-id", "n1"));
        try (ConfigurableApplicationContext ctx = nonServlet.run()) {
            assertTrue(ctx.getBeansOfType(DeviceGateway.class).isEmpty());
        }

        // 3. Valid enabled servlet context creates exact 1 gateway, 1 route, 1 lifecycle.
        try (ConfigurableApplicationContext ctx = runServlet(FullHostConfig.class, Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allow-native", "true",
                "korda.device.gateway.path", "/custom/device/v1",
                "korda.device.gateway.node-id", "node-valid"))) {
            assertEquals(1, ctx.getBeansOfType(DeviceGateway.class).size());
            assertTrue(ctx.getBean("kordaDeviceRoutes") instanceof WebSocketConfigurer);
            SmartLifecycle lc = ctx.getBean("kordaDeviceLifecycle", SmartLifecycle.class);
            assertTrue(lc.isRunning());
            assertEquals(0, lc.getPhase());
            AtomicInteger stopCalls = new AtomicInteger();
            lc.stop(stopCalls::incrementAndGet);
            assertEquals(1, stopCalls.get());
        }

        // 4. Unknown property under korda.device.gateway fails startup (ignoreUnknownFields=false).
        assertThrows(Exception.class, () -> runServlet(FullHostConfig.class, Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allow-native", "true",
                "korda.device.gateway.node-id", "node-1",
                "korda.device.gateway.unknown-option", "boom")).close());

        // 5. Wildcard origin fails startup.
        assertThrows(Exception.class, () -> runServlet(FullHostConfig.class, Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allowed-origins[0]", "https://*.example.com",
                "korda.device.gateway.node-id", "node-1")).close());

        // 6. Missing mandatory host SPI fails startup.
        assertThrows(Exception.class, () -> runServlet(MissingServicesConfig.class, Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allow-native", "true",
                "korda.device.gateway.node-id", "node-1")).close());

        // 7. multi-node=true without GatewayRelay fails startup.
        assertThrows(Exception.class, () -> runServlet(FullHostConfig.class, Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allow-native", "true",
                "korda.device.gateway.multi-node", "true",
                "korda.device.gateway.node-id", "node-1")).close());

        // 8. Two TransferBroker beans fail startup; one succeeds (DEV-R06).
        try (ConfigurableApplicationContext ctx = runServlet(SingleBrokerConfig.class, Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allow-native", "true",
                "korda.device.gateway.node-id", "node-broker"))) {
            assertEquals(1, ctx.getBeansOfType(DeviceGateway.class).size());
        }
        assertThrows(Exception.class, () -> runServlet(DuplicateBrokerConfig.class, Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allow-native", "true",
                "korda.device.gateway.node-id", "node-dup")).close());

        // 9. Replacement DeviceGateway bean is preserved with exactly one route.
        try (ConfigurableApplicationContext ctx = runServlet(ReplacementGatewayConfig.class, Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allow-native", "true",
                "korda.device.gateway.node-id", "node-repl"))) {
            assertEquals(1, ctx.getBeansOfType(DeviceGateway.class).size());
            assertSame(ReplacementGatewayConfig.REPLACEMENT, ctx.getBean(DeviceGateway.class));
            assertTrue(ctx.containsBean("kordaDeviceRoutes"));
        }
    }

    /** Helper booting a Spring Boot servlet context with the given primary config and properties. */
    private static ConfigurableApplicationContext runServlet(Class<?> configClass, Map<String, Object> props) {
        SpringApplication app = new SpringApplication(configClass);
        app.setWebApplicationType(WebApplicationType.SERVLET);
        app.setDefaultProperties(props);
        return app.run();
    }

    /** Complete valid host SPI configuration for Spring Boot tests. */
    @Configuration
    @EnableAutoConfiguration
    static class FullHostConfig {
        /** Supplies Services bean. */
        @Bean
        Services services() {
            return new Services();
        }

        /** Supplies DeviceAuthenticator bean. */
        @Bean
        DeviceAuthenticator authenticator() {
            return new DeviceAuthenticator() {
                /** Authenticates proof. */
                @Override
                public CompletionStage<Principal> authenticate(Evidence evidence) {
                    evidence.close();
                    return CompletableFuture.completedFuture(new Principal("t1", "s1", 1_900_000_000_000L, 0L));
                }

                /** Resolves grant. */
                @Override
                public CompletionStage<Principal> resolve(String grantRef, Endpoint target, Capability method) {
                    return CompletableFuture.completedFuture(new Principal("t1", "s1", 1_900_000_000_000L, 0L));
                }

                /** Revokes principal. */
                @Override
                public CompletionStage<Void> revoke(Principal principal) {
                    return CompletableFuture.completedFuture(null);
                }
            };
        }

        /** Supplies DeviceAuthorizer bean. */
        @Bean
        DeviceAuthorizer authorizer() {
            return new DeviceAuthorizer() {
                /** Allows call. */
                @Override
                public CompletionStage<Decision> decide(
                        Principal principal, Capability method, Endpoint target, CallOptions options, String digest) {
                    return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_900_000_000_000L, "d1"));
                }

                /** Issues downstream options. */
                @Override
                public CompletionStage<CallOptions> issueDownstream(
                        Dispatch original, Lease owner, Reservation reservation, Decision decision, String downstreamRequestId) {
                    return CompletableFuture.completedFuture(original.options());
                }

                /** Allows cancel. */
                @Override
                public CompletionStage<Decision> decideCancellation(Dispatch original, String reason) {
                    return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_900_000_000_000L, "dc1"));
                }
            };
        }

        /** Supplies ConnectionRegistry bean. */
        @Bean
        ConnectionRegistry registry() {
            return new ConnectionRegistry() {
                /** Claims lease. */
                @Override
                public CompletionStage<Lease> claim(
                        String tenant, Endpoint instance, String node, String connectionId, long ttlMs) {
                    return CompletableFuture.completedFuture(new Lease(instance, node, connectionId, 1L, 1_900_000_000_000L));
                }

                /** Renews lease. */
                @Override
                public CompletionStage<Lease> renew(String tenant, Lease observed, long ttlMs) {
                    return CompletableFuture.completedFuture(observed);
                }

                /** Returns absent owner. */
                @Override
                public CompletionStage<Optional<Lease>> ownerOf(String tenant, Endpoint instance) {
                    return CompletableFuture.completedFuture(Optional.empty());
                }

                /** Releases lease. */
                @Override
                public CompletionStage<Boolean> releaseIfOwner(String tenant, Lease observed) {
                    return CompletableFuture.completedFuture(Boolean.TRUE);
                }
            };
        }

        /** Supplies ServiceCatalog bean. */
        @Bean
        ServiceCatalog catalog() {
            return new ServiceCatalog() {
                /** Publishes manifest. */
                @Override
                public CompletionStage<Void> publish(Principal owner, Lease lease, Manifest approved) {
                    return CompletableFuture.completedFuture(null);
                }

                /** Returns empty page. */
                @Override
                public CompletionStage<CatalogPage> discover(
                        Principal caller, String service, Optional<String> after, int limit) {
                    return CompletableFuture.completedFuture(new CatalogPage(List.of(), Optional.empty(), Optional.of("w1")));
                }

                /** Returns empty watch publisher. */
                @Override
                public Flow.Publisher<CatalogChange> watch(Principal caller, String cursor) {
                    return sub -> sub.onSubscribe(new Flow.Subscription() {
                        /** Completes immediately. */
                        @Override
                        public void request(long n) {
                            sub.onComplete();
                        }

                        /** Ignores cancel. */
                        @Override
                        public void cancel() {}
                    });
                }

                /** Withdraws manifest. */
                @Override
                public CompletionStage<Boolean> withdraw(String tenant, Lease observed) {
                    return CompletableFuture.completedFuture(Boolean.TRUE);
                }
            };
        }

        /** Supplies RouteResolver bean. */
        @Bean
        RouteResolver resolver() {
            return (caller, origin, choice, requirement) -> CompletableFuture.completedFuture(
                    choice.fixed().orElse(new Endpoint("d", "a", "i")));
        }

        /** Supplies DispatchJournal bean. */
        @Bean
        DispatchJournal journal() {
            return new DispatchJournal() {
                /** Joins delivery. */
                @Override
                public CompletionStage<Reservation> joinDelivery(Lease owner, Dispatch downstream) {
                    return CompletableFuture.completedFuture(
                            new Reservation("1111111111111111111111111111111111111111111111111111111111111111", downstream.digest(), owner.epoch(), Reservation.State.NEW, Optional.empty()));
                }

                /** Observes reservation. */
                @Override
                public CompletionStage<Reservation> observe(Dispatch request) {
                    return CompletableFuture.completedFuture(
                            new Reservation("1111111111111111111111111111111111111111111111111111111111111111", request.digest(), 1L, Reservation.State.IN_FLIGHT, Optional.empty()));
                }

                /** Reserves dispatch. */
                @Override
                public CompletionStage<Reservation> reserve(Lease owner, Dispatch request) {
                    return joinDelivery(owner, request);
                }

                /** Consumes once. */
                @Override
                public CompletionStage<Boolean> consume(Reservation reservation, Lease owner, Decision decision) {
                    return CompletableFuture.completedFuture(Boolean.TRUE);
                }

                /** Completes reservation. */
                @Override
                public CompletionStage<Void> complete(Reservation reservation, DispatchResult result) {
                    return CompletableFuture.completedFuture(null);
                }

                /** Rejects before consume. */
                @Override
                public CompletionStage<Boolean> rejectBeforeConsume(Reservation reservation, Lease owner, Problem failure) {
                    return CompletableFuture.completedFuture(Boolean.TRUE);
                }
            };
        }

        /** Supplies ReceiptInbox bean. */
        @Bean
        ReceiptInbox inbox() {
            return new ReceiptInbox() {
                /** Accepts receipt. */
                @Override
                public CompletionStage<Ack> accept(Principal sender, Lease delivery, Receipt receipt) {
                    return CompletableFuture.completedFuture(new Ack(receipt.streamId(), receipt.seq()));
                }

                /** Returns requested positions. */
                @Override
                public CompletionStage<List<Ack>> positions(Principal sender, Lease delivery, List<Ack> requested) {
                    return CompletableFuture.completedFuture(requested);
                }
            };
        }

        /** Supplies UTC clock. */
        @Bean
        Clock clock() {
            return Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);
        }

        /** Supplies qualified workers executor. */
        @Bean(name = "kordaDeviceWorkers", destroyMethod = "shutdownNow")
        ExecutorService workers() {
            return Executors.newFixedThreadPool(2);
        }

        /** Supplies qualified timers scheduler. */
        @Bean(name = "kordaDeviceTimers", destroyMethod = "shutdownNow")
        ScheduledExecutorService timers() {
            return Executors.newScheduledThreadPool(1);
        }
    }

    /** Host configuration deliberately omitting Services bean. */
    @Configuration
    @EnableAutoConfiguration
    static class MissingServicesConfig {
        /** Supplies UTC clock only. */
        @Bean
        Clock clock() {
            return Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);
        }
    }

    /** Valid configuration adding one TransferBroker bean. */
    @Configuration
    static class SingleBrokerConfig extends FullHostConfig {
        /** Supplies single TransferBroker bean. */
        @Bean
        TransferBroker brokerOne() {
            return (caller, delivery, offer) -> CompletableFuture.completedFuture(4_194_304L);
        }
    }

    /** Invalid configuration supplying two TransferBroker beans. */
    @Configuration
    static class DuplicateBrokerConfig extends SingleBrokerConfig {
        /** Supplies conflicting second TransferBroker bean. */
        @Bean
        TransferBroker brokerTwo() {
            return (caller, delivery, offer) -> CompletableFuture.completedFuture(4_194_304L);
        }
    }

    /** Host configuration supplying an explicit replacement DeviceGateway bean. */
    @Configuration
    static class ReplacementGatewayConfig extends FullHostConfig {
        static final DeviceGateway REPLACEMENT = new DeviceGateway() {
            /** Accepts proof. */
            @Override
            public CompletionStage<Principal> accept(Evidence proof) {
                proof.close();
                return CompletableFuture.completedFuture(new Principal("t", "s", 1_900_000_000_000L, 0L));
            }

            /** Registers manifest. */
            @Override
            public CompletionStage<Lease> register(Principal owner, Manifest manifest, String connectionId) {
                return CompletableFuture.completedFuture(
                        new Lease(manifest.instance(), "repl", connectionId, 1L, 1_900_000_000_000L));
            }

            /** Unsupported relay stub. */
            @Override
            public GatewayRelay.Forward receiveRelay(Lease owner, Dispatch request) {
                throw new UnsupportedOperationException();
            }

            /** Disconnects idempotently. */
            @Override
            public CompletionStage<Void> disconnect(String connectionId) {
                return CompletableFuture.completedFuture(null);
            }

            /** Drains cleanly. */
            @Override
            public CompletionStage<Void> drain(Duration grace) {
                return CompletableFuture.completedFuture(null);
            }

            /** Unsupported call stub. */
            @Override
            public <I, O> CallHandle<O> call(Endpoint target, Method<I, O> method, I input, CallOptions options) {
                throw new UnsupportedOperationException();
            }
        };

        /** Supplies replacement DeviceGateway bean. */
        @Bean
        DeviceGateway customGateway() {
            return REPLACEMENT;
        }
    }
}
