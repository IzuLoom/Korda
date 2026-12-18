package consumer;

import io.github.izuloom.korda.device.Ack;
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
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptInbox;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.RouteResolver;
import io.github.izuloom.korda.device.Selection;
import io.github.izuloom.korda.device.ServiceCatalog;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.Verdict;
import io.github.izuloom.korda.device.spring.DeviceGateway;
import io.github.izuloom.korda.device.spring.DeviceGatewayAutoConfiguration;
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
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;

/**
 * Standalone Spring Boot 4.2 servlet consumer exercising
 * {@code io.github.izuloom.korda:device-spring-boot-starter} in disabled and enabled modes.
 */
@SpringBootApplication
public class DeviceSpringStarterIntegration {

    /** Default constructor for Spring Boot configuration instantiation. */
    public DeviceSpringStarterIntegration() {}

    /**
     * Boots both disabled and enabled Spring Boot 4.2 servlet contexts, verifies zero gateway
     * beans when disabled, verifies single gateway and WebSocket route when enabled, exercises
     * {@link DeviceGateway#accept}, {@link DeviceGateway#register}, {@link DeviceGateway#disconnect},
     * and shuts down cleanly.
     *
     * @param args unused CLI arguments
     * @throws Exception if any Spring Boot or gateway assertion fails
     */
    public static void main(String[] args) throws Exception {
        // 1. Disabled by default: zero DeviceGateway beans and zero Korda routes.
        SpringApplication disabledApp = new SpringApplication(DeviceSpringStarterIntegration.class);
        disabledApp.setDefaultProperties(Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "false"));
        try (ConfigurableApplicationContext ctx = disabledApp.run()) {
            require(ctx.getBeansOfType(DeviceGateway.class).isEmpty(), "Disabled context must expose zero DeviceGateway beans");
            require(!ctx.containsBean("kordaDeviceRoutes"), "Disabled context must expose zero Korda routes");
        }

        // 2. Enabled servlet context: exactly one DeviceGateway and one kordaDeviceRoutes bean.
        SpringApplication enabledApp = new SpringApplication(DeviceSpringStarterIntegration.class);
        enabledApp.setDefaultProperties(Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allow-native", "true",
                "korda.device.gateway.node-id", "node-consumer-1"));
        try (ConfigurableApplicationContext ctx = enabledApp.run()) {
            require(ctx.getBeansOfType(DeviceGateway.class).size() == 1, "Expected exactly one DeviceGateway bean");
            require(ctx.containsBean("kordaDeviceRoutes"), "Expected kordaDeviceRoutes bean");
            require(ctx.getBean("kordaDeviceRoutes") instanceof WebSocketConfigurer, "kordaDeviceRoutes must be WebSocketConfigurer");
            DeviceGateway gateway = ctx.getBean(DeviceGateway.class);

            Evidence proof = new Evidence("c1", "synthetic".getBytes(StandardCharsets.UTF_8));
            Principal principal = gateway.accept(proof).toCompletableFuture().get(5, TimeUnit.SECONDS);
            require("tenant1".equals(principal.tenant()), "Expected tenant1 principal");

            Manifest manifest = new Manifest(new Endpoint("pc-2", "worker", "i-4"), List.of(), 1L);
            Lease lease = gateway.register(principal, manifest, "c1").toCompletableFuture().get(5, TimeUnit.SECONDS);
            require("node-consumer-1".equals(lease.node()) && lease.epoch() == 1L, "Expected claimed epoch 1 lease");

            gateway.disconnect("c1").toCompletableFuture().get(5, TimeUnit.SECONDS);
            gateway.drain(Duration.ofSeconds(1)).toCompletableFuture().get(5, TimeUnit.SECONDS);
            System.out.println("DEVICE_SPRING_STARTER_INTEGRATION_OK:node=" + lease.node() + ":epoch=" + lease.epoch());
        }
    }

    /** Supplies the host local {@link Services} table. */
    @Bean
    Services kordaServices() {
        return new Services();
    }

    /** Supplies the host {@link DeviceAuthenticator}. */
    @Bean
    DeviceAuthenticator kordaAuthenticator() {
        return new DeviceAuthenticator() {
            /** Authenticates handshake proof. */
            @Override
            public CompletionStage<Principal> authenticate(Evidence evidence) {
                evidence.close();
                return CompletableFuture.completedFuture(new Principal("tenant1", "s1", 1_900_000_000_000L, 0L));
            }

            /** Resolves grant reference. */
            @Override
            public CompletionStage<Principal> resolve(String grantRef, Endpoint target, Capability method) {
                return CompletableFuture.completedFuture(new Principal("tenant1", "s1", 1_900_000_000_000L, 0L));
            }

            /** Revokes principal. */
            @Override
            public CompletionStage<Void> revoke(Principal principal) {
                return CompletableFuture.completedFuture(null);
            }
        };
    }

    /** Supplies the host {@link DeviceAuthorizer}. */
    @Bean
    DeviceAuthorizer kordaAuthorizer() {
        return new DeviceAuthorizer() {
            /** Authorizes invocation. */
            @Override
            public CompletionStage<Decision> decide(
                    Principal principal, Capability method, Endpoint target, CallOptions options, String digest) {
                return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_900_000_000_000L, "d1"));
            }

            /** Issues downstream call options. */
            @Override
            public CompletionStage<CallOptions> issueDownstream(
                    Dispatch original, Lease owner, Reservation reservation, Decision decision, String downstreamRequestId) {
                return CompletableFuture.completedFuture(new CallOptions(
                        downstreamRequestId, original.options().idempotencyKey(),
                        original.options().deadlineMs(), original.options().traceId(), "g-down"));
            }

            /** Authorizes cancellation. */
            @Override
            public CompletionStage<Decision> decideCancellation(Dispatch original, String reason) {
                return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_900_000_000_000L, "dc1"));
            }
        };
    }

    /** Supplies the host {@link ConnectionRegistry}. */
    @Bean
    ConnectionRegistry kordaRegistry() {
        return new ConnectionRegistry() {
            /** Claims lease at epoch 1. */
            @Override
            public CompletionStage<Lease> claim(
                    String tenant, Endpoint instance, String node, String connectionId, long ttlMs) {
                return CompletableFuture.completedFuture(
                        new Lease(instance, node, connectionId, 1L, 1_800_000_000_000L + ttlMs));
            }

            /** Renews lease. */
            @Override
            public CompletionStage<Lease> renew(String tenant, Lease observed, long ttlMs) {
                return CompletableFuture.completedFuture(new Lease(
                        observed.instance(), observed.node(), observed.connectionId(),
                        observed.epoch(), 1_800_000_000_000L + ttlMs));
            }

            /** Queries owner lease. */
            @Override
            public CompletionStage<Optional<Lease>> ownerOf(String tenant, Endpoint instance) {
                return CompletableFuture.completedFuture(Optional.empty());
            }

            /** Releases lease conditionally. */
            @Override
            public CompletionStage<Boolean> releaseIfOwner(String tenant, Lease observed) {
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }
        };
    }

    /** Supplies the host {@link ServiceCatalog}. */
    @Bean
    ServiceCatalog kordaCatalog() {
        return new ServiceCatalog() {
            /** Publishes manifest. */
            @Override
            public CompletionStage<Void> publish(Principal owner, Lease lease, Manifest approved) {
                return CompletableFuture.completedFuture(null);
            }

            /** Returns empty discovery page. */
            @Override
            public CompletionStage<CatalogPage> discover(
                    Principal caller, String service, Optional<String> after, int limit) {
                return CompletableFuture.completedFuture(new CatalogPage(List.of(), Optional.empty(), Optional.of("w1")));
            }

            /** Returns empty watch publisher. */
            @Override
            public Flow.Publisher<CatalogChange> watch(Principal caller, String cursor) {
                return sub -> sub.onSubscribe(new Flow.Subscription() {
                    /** Completes immediately on positive demand. */
                    @Override
                    public void request(long n) {
                        sub.onComplete();
                    }

                    /** Ignores cancel. */
                    @Override
                    public void cancel() {}
                });
            }

            /** Withdraws lease publication. */
            @Override
            public CompletionStage<Boolean> withdraw(String tenant, Lease observed) {
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }
        };
    }

    /** Supplies the host {@link RouteResolver}. */
    @Bean
    RouteResolver kordaResolver() {
        return (caller, origin, choice, requirement) -> CompletableFuture.completedFuture(
                choice.fixed().orElse(new Endpoint("pc-2", "worker", "i-4")));
    }

    /** Supplies the host {@link DispatchJournal}. */
    @Bean
    DispatchJournal kordaJournal() {
        return new DispatchJournal() {
            /** Joins delivery. */
            @Override
            public CompletionStage<Reservation> joinDelivery(Lease owner, Dispatch downstream) {
                return CompletableFuture.completedFuture(
                        new Reservation("1111111111111111111111111111111111111111111111111111111111111111", downstream.digest(), owner.epoch(), Reservation.State.NEW, Optional.empty()));
            }

            /** Observes dispatch. */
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

    /** Supplies the host {@link ReceiptInbox}. */
    @Bean
    ReceiptInbox kordaInbox() {
        return new ReceiptInbox() {
            /** Accepts receipt. */
            @Override
            public CompletionStage<Ack> accept(Principal sender, Lease delivery, Receipt receipt) {
                return CompletableFuture.completedFuture(new Ack(receipt.streamId(), receipt.seq()));
            }

            /** Echoes positions. */
            @Override
            public CompletionStage<List<Ack>> positions(Principal sender, Lease delivery, List<Ack> requested) {
                return CompletableFuture.completedFuture(requested);
            }
        };
    }

    /** Supplies the host UTC {@link Clock}. */
    @Bean
    Clock kordaClock() {
        return Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);
    }

    /** Supplies the qualified {@code kordaDeviceWorkers} executor. */
    @Bean(name = "kordaDeviceWorkers", destroyMethod = "shutdownNow")
    ExecutorService kordaDeviceWorkers() {
        return Executors.newFixedThreadPool(2);
    }

    /** Supplies the qualified {@code kordaDeviceTimers} scheduler. */
    @Bean(name = "kordaDeviceTimers", destroyMethod = "shutdownNow")
    ScheduledExecutorService kordaDeviceTimers() {
        return Executors.newScheduledThreadPool(1);
    }

    /** Fails fast with AssertionError if condition is false. */
    private static void require(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }
}
