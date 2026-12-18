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
import io.github.izuloom.korda.device.ServiceCatalog;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.Verdict;
import io.github.izuloom.korda.device.spring.DeviceGateway;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;

/**
 * Spring Boot 4.2 AOT Native Image enabled consumer for {@code DEV-NATIVE}.
 *
 * <p>Boots an AOT-compiled servlet Tomcat application with {@code korda.device.gateway.enabled=true},
 * validates single {@link DeviceGateway} and {@link WebSocketConfigurer} wiring, probes real HTTP
 * origin rejection and authenticated WebSocket handshake against the live servlet endpoint,
 * verifies {@link DeviceGateway} lifecycle, and shuts down cleanly without an ambient JDK.
 */
@SpringBootConfiguration
@EnableAutoConfiguration
public class DeviceSpringStarterNativeConsumer {

    /** Default constructor for Spring AOT configuration instantiation. */
    public DeviceSpringStarterNativeConsumer() {}

    /**
     * Entry point executed both by {@code SpringApplicationAotProcessor} and inside the compiled
     * GraalVM Native Image with {@code -Dspring.aot.enabled=true}.
     *
     * @param args CLI arguments forwarded to SpringApplication
     * @throws Exception if startup, WebSocket handshake or shutdown fails
     */
    public static void main(String[] args) throws Exception {
        SpringApplication app = new SpringApplication(DeviceSpringStarterNativeConsumer.class);
        app.setDefaultProperties(Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "true",
                "korda.device.gateway.allow-native", "true",
                "korda.device.gateway.allowed-origins[0]", "https://trusted.example",
                "korda.device.gateway.node-id", "node-aot-enabled"));
        try (ConfigurableApplicationContext ctx = app.run(args)) {
            require(ctx.getBeansOfType(DeviceGateway.class).size() == 1,
                    "Expected exactly one DeviceGateway bean in enabled AOT image");
            require(ctx.containsBean("kordaDeviceRoutes"), "Expected kordaDeviceRoutes bean");
            require(ctx.getBean("kordaDeviceRoutes") instanceof WebSocketConfigurer,
                    "kordaDeviceRoutes must implement WebSocketConfigurer");

            String portStr = ctx.getEnvironment().getProperty("local.server.port");
            require(portStr != null && !portStr.isBlank(), "Embedded servlet port must be bound");
            int port = Integer.parseInt(portStr);

            // Verify evil Origin is rejected with HTTP 403 prior to upgrade.
            HttpClient http = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            HttpRequest badOrigin = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/korda/device/v1"))
                    .header("Origin", "https://evil.example")
                    .header("Authorization", "Bearer valid-aot-token")
                    .GET()
                    .build();
            HttpResponse<Void> rejected = http.send(badOrigin, HttpResponse.BodyHandlers.discarding());
            require(rejected.statusCode() == 403, "Expected 403 for disallowed Origin, got " + rejected.statusCode());

            // Verify authenticated native WebSocket upgrade and Register -> Registered round trip.
            CompletableFuture<String> firstText = new CompletableFuture<>();
            StringBuilder textBuf = new StringBuilder();
            WebSocket ws = http.newWebSocketBuilder()
                    .header("Authorization", "Bearer valid-aot-token")
                    .subprotocols("korda.device.v1")
                    .connectTimeout(Duration.ofSeconds(5))
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/korda/device/v1"), new WebSocket.Listener() {
                        /** Accumulates text frames until end-of-message. */
                        @Override
                        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            textBuf.append(data);
                            if (last) {
                                firstText.complete(textBuf.toString());
                            }
                            webSocket.request(1);
                            return null;
                        }
                    })
                    .get(5, TimeUnit.SECONDS);

            require("korda.device.v1".equals(ws.getSubprotocol()),
                    "Expected negotiated subprotocol korda.device.v1, got: " + ws.getSubprotocol());
            String registerFrame = "{\"kind\":\"Register\",\"min\":1,\"max\":1,"
                    + "\"instance\":{\"deviceId\":\"pc-2\",\"applicationId\":\"worker\",\"instanceId\":\"i-4\"},"
                    + "\"maxBytes\":65536,\"revision\":\"1\",\"methods\":[],\"resume\":[]}";
            ws.sendText(registerFrame, true).get(5, TimeUnit.SECONDS);
            String reply = firstText.get(5, TimeUnit.SECONDS);
            require(reply.contains("\"kind\":\"Registered\"") && reply.contains("\"ownerNode\":\"node-aot-enabled\""),
                    "Expected Registered frame with ownerNode, got: " + reply);
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);

            // Verify DeviceGateway programmatic accept/register/disconnect/drain lifecycle.
            DeviceGateway gateway = ctx.getBean(DeviceGateway.class);
            Principal p = gateway.accept(new Evidence("c-aot", "tok".getBytes(StandardCharsets.UTF_8)))
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            require("tenant1".equals(p.tenant()), "Expected tenant1 principal");
            Lease lease = gateway.register(p, new Manifest(new Endpoint("pc-2", "worker", "i-5"), List.of(), 1L), "c-aot")
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            require("node-aot-enabled".equals(lease.node()), "Expected node-aot-enabled lease");
            gateway.disconnect("c-aot").toCompletableFuture().get(5, TimeUnit.SECONDS);
            gateway.drain(Duration.ofSeconds(1)).toCompletableFuture().get(5, TimeUnit.SECONDS);
            System.out.println("DEVICE_SPRING_STARTER_NATIVE_ENABLED_OK:port=" + port + ":node=" + lease.node());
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
        AtomicLong epochs = new AtomicLong();
        return new ConnectionRegistry() {
            /** Claims a new epoch lease. */
            @Override
            public CompletionStage<Lease> claim(
                    String tenant, Endpoint instance, String node, String connectionId, long ttlMs) {
                return CompletableFuture.completedFuture(
                        new Lease(instance, node, connectionId, epochs.incrementAndGet(), 1_800_000_000_000L + ttlMs));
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
                return CompletableFuture.completedFuture(new Reservation(
                        "1111111111111111111111111111111111111111111111111111111111111111",
                        downstream.digest(), owner.epoch(), Reservation.State.NEW, Optional.empty()));
            }

            /** Observes dispatch. */
            @Override
            public CompletionStage<Reservation> observe(Dispatch request) {
                return CompletableFuture.completedFuture(new Reservation(
                        "1111111111111111111111111111111111111111111111111111111111111111",
                        request.digest(), 1L, Reservation.State.IN_FLIGHT, Optional.empty()));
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
        return Executors.newScheduledThreadPool(2);
    }

    /** Fails fast with AssertionError when an invariant is violated. */
    private static void require(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }
}
