package io.github.izuloom.korda.signalr.internal.binding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubClients;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubException;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubGroups;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link ServerOptions}, {@link HubIdentity}, {@link HubAccess}, {@link HubAudience}, {@link HubException},
 * {@link HubFailure}, and {@link SignalRServer} preconditions, redaction, shutdown, and observation-only stages.
 */
final class OptionsIdentityAudienceServerTest {

    /** Checks that segment count alone cannot exhaust the stack during endpoint registration. */
    @Test
    void validatesDeepEndpointPathsIteratively() {
        String path = "/a".repeat(16_384);
        assertEquals(path, HubEndpoint.builder(path, allowAllAccess()).build().path());
        assertThrows(IllegalArgumentException.class, () -> HubEndpoint.builder(path + "/", allowAllAccess()));
    }

    /**
     * Verifies {@link ServerOptions} defaults, exact boundary validation, sub-millisecond rejection, and null precedence.
     */
    @Test
    void serverOptionsDefaultsAndBounds() {
        ServerOptions defaults = ServerOptions.defaults();
        assertEquals(Duration.ofSeconds(15), defaults.handshakeTimeout());
        assertEquals(Duration.ofSeconds(15), defaults.keepAliveInterval());
        assertEquals(Duration.ofSeconds(30), defaults.clientTimeout());
        assertEquals(32_768, defaults.maximumReceiveMessageBytes());
        assertEquals(1, defaults.maximumParallelInvocationsPerClient());
        assertEquals(10, defaults.streamBufferCapacity());
        assertEquals(100_000, defaults.statefulReconnectBufferBytes());

        ServerOptions min = new ServerOptions(
                Duration.ofMillis(1), Duration.ofMillis(1), Duration.ofMillis(2), 1, 1, 1, 1);
        assertEquals(1, min.maximumReceiveMessageBytes());
        ServerOptions max = new ServerOptions(
                Duration.ofMillis(86_400_000), Duration.ofMillis(43_200_000), Duration.ofMillis(86_400_000),
                1_048_576, 64, 1_024, 16_777_216);
        assertEquals(16_777_216, max.statefulReconnectBufferBytes());

        assertThrows(NullPointerException.class, () -> new ServerOptions(
                null, Duration.ofSeconds(1), Duration.ofSeconds(2), 0, 0, 0, 0));
        assertThrows(NullPointerException.class, () -> new ServerOptions(
                Duration.ofSeconds(1), null, Duration.ofSeconds(2), 0, 0, 0, 0));
        assertThrows(NullPointerException.class, () -> new ServerOptions(
                Duration.ofSeconds(1), Duration.ofSeconds(1), null, 0, 0, 0, 0));

        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ZERO, Duration.ofMillis(1), Duration.ofMillis(2), 1, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofNanos(1_500_000), Duration.ofMillis(1), Duration.ofMillis(2), 1, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofMillis(86_400_001), Duration.ofMillis(1), Duration.ofMillis(2), 1, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofMillis(1), Duration.ofMillis(10), Duration.ofMillis(19), 1, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofMillis(1), Duration.ofMillis(1), Duration.ofMillis(2), 0, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofMillis(1), Duration.ofMillis(1), Duration.ofMillis(2), 1_048_577, 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofMillis(1), Duration.ofMillis(1), Duration.ofMillis(2), 1, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofMillis(1), Duration.ofMillis(1), Duration.ofMillis(2), 1, 65, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofMillis(1), Duration.ofMillis(1), Duration.ofMillis(2), 1, 1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofMillis(1), Duration.ofMillis(1), Duration.ofMillis(2), 1, 1, 1_025, 1));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofMillis(1), Duration.ofMillis(1), Duration.ofMillis(2), 1, 1, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new ServerOptions(
                Duration.ofMillis(1), Duration.ofMillis(1), Duration.ofMillis(2), 1, 1, 1, 16_777_217));
    }

    /**
     * Verifies {@link HubIdentity} validation, deep copying, redaction, and {@link HubAccess#allowRefresh} defaults.
     */
    @Test
    void hubIdentityAndDefaultRefreshPolicy() {
        HubIdentity anon = HubIdentity.anonymous();
        assertFalse(anon.authenticated());
        assertEquals("", anon.issuer());
        assertEquals("", anon.tenant());
        assertEquals("", anon.subject());
        assertTrue(anon.userId().isEmpty());
        assertTrue(anon.claims().isEmpty());
        assertTrue(anon.expiresAt().isEmpty());

        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                false, "iss", "", "", Optional.empty(), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                false, "", "t", "", Optional.empty(), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                false, "", "", "sub", Optional.empty(), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                false, "", "", "", Optional.of("u"), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                false, "", "", "", Optional.empty(), Map.of("k", List.of("v")), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                false, "", "", "", Optional.empty(), Map.of(), Optional.of(Instant.now())));

        assertThrows(NullPointerException.class, () -> new HubIdentity(
                false, "bad", "", "", Optional.empty(), null, Optional.empty()));

        Map<String, List<String>> claimsInput = new LinkedHashMap<>();
        List<String> scopes = new ArrayList<>(List.of("chat", "admin"));
        claimsInput.put("scope", scopes);
        claimsInput.put("role", List.of("member"));
        Instant exp1 = Instant.parse("2030-01-01T00:00:00Z");
        HubIdentity auth = new HubIdentity(
                true, "issuer-secret", "tenant-secret", "subject-secret",
                Optional.of("user-secret"), claimsInput, Optional.of(exp1));
        scopes.add("mutated");
        claimsInput.put("injected", List.of("yes"));
        assertEquals(List.of("chat", "admin"), auth.claims().get("scope"));
        assertEquals(List.of("scope", "role"), new ArrayList<>(auth.claims().keySet()));
        assertThrows(UnsupportedOperationException.class, () -> auth.claims().put("x", List.of("y")));
        assertThrows(UnsupportedOperationException.class, () -> auth.claims().get("scope").add("z"));

        String rendered = auth.toString();
        assertFalse(rendered.contains("issuer-secret"));
        assertFalse(rendered.contains("tenant-secret"));
        assertFalse(rendered.contains("subject-secret"));
        assertFalse(rendered.contains("user-secret"));
        assertFalse(rendered.contains("scope"));
        assertFalse(rendered.contains("admin"));

        String maxUtf8User = "a".repeat(256);
        String overUtf8User = "a".repeat(257);
        String twoByteOver = "\u00E9".repeat(129); // 258 UTF-8 bytes
        HubIdentity maxUser = new HubIdentity(
                true, "iss", "", "sub", Optional.of(maxUtf8User), Map.of(), Optional.empty());
        assertEquals(Optional.of(maxUtf8User), maxUser.userId());
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "iss", "", "sub", Optional.of(overUtf8User), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "iss", "", "sub", Optional.of(twoByteOver), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "", "", "sub", Optional.empty(), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "iss", "", "", Optional.empty(), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "iss\uD800", "", "sub", Optional.empty(), Map.of(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "iss", "", "sub", Optional.empty(), Map.of("", List.of("v")), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new HubIdentity(
                true, "iss", "", "sub", Optional.empty(), Map.of("k", List.of()), Optional.empty()));

        HubAccess policy = allowAllAccess();
        HubIdentity refreshed = new HubIdentity(
                true, "issuer-secret", "tenant-secret", "subject-secret",
                Optional.of("user-secret"), Map.of("scope", List.of("chat", "admin"), "role", List.of("member")),
                Optional.of(exp1.plusSeconds(3600)));
        assertTrue(policy.allowRefresh("/chat", auth, refreshed));
        assertFalse(policy.allowRefresh("/chat", anon, anon));
        assertFalse(policy.allowRefresh("/chat", auth, anon));
        assertFalse(policy.allowRefresh("/chat", auth, new HubIdentity(
                true, "other-issuer", "tenant-secret", "subject-secret",
                Optional.of("user-secret"), auth.claims(), Optional.empty())));
        assertFalse(policy.allowRefresh("/chat", auth, new HubIdentity(
                true, "issuer-secret", "tenant-secret", "subject-secret",
                Optional.of("different-user"), auth.claims(), Optional.empty())));
        assertFalse(policy.allowRefresh("/chat", auth, new HubIdentity(
                true, "issuer-secret", "tenant-secret", "subject-secret",
                Optional.of("user-secret"), Map.of("scope", List.of("chat")), Optional.empty())));
        assertThrows(NullPointerException.class, () -> policy.allowRefresh(null, auth, refreshed));
        assertThrows(NullPointerException.class, () -> policy.allowRefresh("/chat", null, refreshed));
        assertThrows(NullPointerException.class, () -> policy.allowRefresh("/chat", auth, null));
    }

    /**
     * Verifies {@link HubAudience}, {@link HubException}, and {@link HubFailure} validation and redaction rules.
     */
    @Test
    void hubAudienceHubExceptionAndHubFailureValidation() {
        HubAudience all = new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of("conn-secret-1"));
        assertTrue(all.ids().isEmpty());
        assertFalse(all.toString().contains("conn-secret-1"));
        assertThrows(IllegalArgumentException.class,
                () -> new HubAudience(HubAudience.Kind.ALL, Set.of("extra"), Set.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new HubAudience(HubAudience.Kind.CONNECTIONS, Set.of(), Set.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new HubAudience(HubAudience.Kind.USERS, Set.of("u".repeat(257)), Set.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new HubAudience(HubAudience.Kind.GROUPS, Set.of("bad\ngroup"), Set.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new HubAudience(HubAudience.Kind.CONNECTIONS, Set.of("c1"), Set.of("bad\uDC00conn")));

        Set<String> mutableIds = new LinkedHashSet<>(List.of("room-2", "room-1"));
        HubAudience groups = new HubAudience(HubAudience.Kind.GROUPS, mutableIds, Set.of());
        mutableIds.add("room-3");
        assertEquals(List.of("room-2", "room-1"), new ArrayList<>(groups.ids()));
        assertFalse(groups.toString().contains("room-2"));
        assertThrows(NullPointerException.class, () -> new HubAudience(
                HubAudience.Kind.ALL, new LinkedHashSet<>(Arrays.asList("bad", null)), Set.of()));

        HubException okEx = new HubException("Order could not be confirmed.");
        assertEquals("Order could not be confirmed.", okEx.getMessage());
        assertThrows(NullPointerException.class, () -> new HubException(null));
        assertThrows(IllegalArgumentException.class, () -> new HubException(""));
        assertThrows(IllegalArgumentException.class, () -> new HubException("line1\nline2"));
        assertThrows(IllegalArgumentException.class, () -> new HubException("line1\rline2"));
        assertThrows(IllegalArgumentException.class, () -> new HubException("line1\u0085line2"));
        assertThrows(IllegalArgumentException.class, () -> new HubException("line1\u2028line2"));
        assertThrows(IllegalArgumentException.class, () -> new HubException("line1\u2029line2"));
        assertThrows(IllegalArgumentException.class, () -> new HubException("ctrl\u0007bell"));
        assertThrows(IllegalArgumentException.class, () -> new HubException("bad\uD800"));
    }

    /**
     * Verifies {@link SignalRServer} creation validation, reserved subroute collisions, live and post-shutdown
     * semantics, observation-only stages, and borrowed executor preservation.
     *
     * @throws Exception if executor cleanup fails
     */
    @Test
    void signalRServerCreateValidationLifecycleAndFailureSemantics() throws Exception {
        ExecutorService appExec = Executors.newSingleThreadExecutor();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        ScheduledExecutorService deadScheduler = Executors.newSingleThreadScheduledExecutor();
        deadScheduler.shutdown();
        try {
            HubEndpoint chat = HubEndpoint.builder("/chat", allowAllAccess()).build();
            HubEndpoint chatDup = HubEndpoint.builder("/chat", allowAllAccess()).build();
            HubEndpoint chatNegotiate = HubEndpoint.builder("/chat/negotiate", allowAllAccess()).build();
            HubEndpoint chatRefresh = HubEndpoint.builder("/chat/refresh", allowAllAccess()).build();

            assertThrows(NullPointerException.class,
                    () -> SignalRServer.create(null, ServerOptions.defaults(), appExec, scheduler));
            assertThrows(NullPointerException.class,
                    () -> SignalRServer.create(Arrays.asList(chat, null), ServerOptions.defaults(), appExec, scheduler));
            assertThrows(NullPointerException.class,
                    () -> SignalRServer.create(List.of(chat), null, appExec, scheduler));
            assertThrows(NullPointerException.class,
                    () -> SignalRServer.create(List.of(chat), ServerOptions.defaults(), null, scheduler));
            assertThrows(NullPointerException.class,
                    () -> SignalRServer.create(List.of(chat), ServerOptions.defaults(), appExec, null));

            assertThrows(IllegalArgumentException.class,
                    () -> SignalRServer.create(List.of(), ServerOptions.defaults(), appExec, scheduler));
            assertThrows(IllegalArgumentException.class,
                    () -> SignalRServer.create(List.of(chat, chatDup), ServerOptions.defaults(), appExec, scheduler));
            assertThrows(IllegalArgumentException.class,
                    () -> SignalRServer.create(List.of(chat, chatNegotiate), ServerOptions.defaults(), appExec, scheduler));
            assertThrows(IllegalArgumentException.class,
                    () -> SignalRServer.create(List.of(chatNegotiate, chat), ServerOptions.defaults(), appExec, scheduler));
            assertThrows(IllegalArgumentException.class,
                    () -> SignalRServer.create(List.of(chat, chatRefresh), ServerOptions.defaults(), appExec, scheduler));
            assertThrows(IllegalArgumentException.class,
                    () -> SignalRServer.create(List.of(chatRefresh, chat), ServerOptions.defaults(), appExec, scheduler));
            assertThrows(IllegalArgumentException.class,
                    () -> SignalRServer.create(List.of(chat), ServerOptions.defaults(), scheduler, scheduler));
            assertThrows(IllegalArgumentException.class,
                    () -> SignalRServer.create(List.of(chat), ServerOptions.defaults(), appExec, deadScheduler));

            List<HubEndpoint> mutableEndpoints = new ArrayList<>(List.of(chat));
            AtomicReference<FailureFactory> capturedFactory = new AtomicReference<>();
            SignalRServer server = SignalRServer.create(mutableEndpoints, ServerOptions.defaults(), appExec, scheduler);
            mutableEndpoints.clear();

            assertThrows(NullPointerException.class, () -> server.clients(null));
            assertThrows(NullPointerException.class, () -> server.groups(null));
            assertThrows(IllegalArgumentException.class, () -> server.clients("/missing"));
            assertThrows(IllegalArgumentException.class, () -> server.groups("/Chat"));

            HubClients clients = server.clients("/chat");
            HubGroups groups = server.groups("/chat");

            CompletionStage<Void> addStage = groups.add("conn-1", "room");
            assertThrows(UnsupportedOperationException.class,
                    () -> ((CompletableFuture<Void>) addStage).complete(null));
            addStage.toCompletableFuture().join();
            groups.remove("conn-1", "room").toCompletableFuture().join();
            groups.add("opaque\tconnection", "room").toCompletableFuture().join();
            groups.remove("opaque\tconnection", "room").toCompletableFuture().join();
            assertThrows(IllegalArgumentException.class, () -> groups.add("", "room"));
            assertThrows(IllegalArgumentException.class, () -> groups.add("conn-1", "g".repeat(257)));

            HubAudience all = new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of());
            clients.send(all, "Notify", List.of(new HubValue.Text("hi"))).toCompletableFuture().join();
            assertThrows(NullPointerException.class, () -> clients.send(null, "Notify", List.of()));
            assertThrows(NullPointerException.class, () -> clients.send(all, "Notify", Arrays.asList(new HubValue.Bool(true), null)));
            assertThrows(IllegalArgumentException.class, () -> clients.send(all, "", List.of()));

            CancellationSource liveCancel = new CancellationSource();
            CancellationSource preCancelled = new CancellationSource();
            preCancelled.cancel();

            assertThrows(NullPointerException.class, () -> clients.invoke(
                    "c1", "Ask", List.of(), HubCodecs.text(), Duration.ofSeconds(1), null));
            assertThrows(IllegalArgumentException.class, () -> clients.invoke(
                    "c1", "Ask", List.of(), HubCodecs.text(), Duration.ofNanos(1_500_000), liveCancel.token()));
            assertThrows(IllegalArgumentException.class, () -> clients.invoke(
                    "c1", "Ask", List.of(), HubCodecs.text(), Duration.ZERO, liveCancel.token()));

            assertFailureCode(HubFailure.Code.CANCELLED, clients.invoke(
                    "c1", "Ask", List.of(), HubCodecs.text(), Duration.ofSeconds(1), preCancelled.token()));
            assertFailureCode(HubFailure.Code.NOT_CONNECTED, clients.invoke(
                    "opaque\tconnection", "Ask", List.of(), HubCodecs.text(), Duration.ofSeconds(1), liveCancel.token()));

            assertThrows(NullPointerException.class, () -> server.handle(null));
            assertThrows(NullPointerException.class, () -> server.handle(exchangeWithRequest(null)));
            TransportRequest req = new TransportRequest(
                    "POST", "HTTP/1.1", "/chat/negotiate", Map.of("negotiateversion", List.of("1")),
                    Map.of(), true, false, HubIdentity.anonymous());
            AtomicInteger negotiateStatus = new AtomicInteger();
            AtomicReference<Map<String, String>> negotiateHeaders = new AtomicReference<>();
            StringBuilder negotiateBody = new StringBuilder();
            server.handle(capturingExchange(req, negotiateStatus, negotiateHeaders, negotiateBody))
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            assertEquals(200, negotiateStatus.get());
            assertEquals("application/json", negotiateHeaders.get().get("Content-Type"));
            assertEquals("no-store", negotiateHeaders.get().get("Cache-Control"));
            assertTrue(negotiateBody.toString().contains("\"connectionId\""), negotiateBody.toString());
            assertTrue(negotiateBody.toString().contains("\"availableTransports\""), negotiateBody.toString());

            CompletionStage<Void> shutdown1 = server.shutdown();
            CompletionStage<Void> shutdown2 = server.shutdown();
            assertSame(shutdown1, shutdown2);
            shutdown1.toCompletableFuture().join();
            server.close();

            assertFailureCode(HubFailure.Code.DISCONNECTED, server.handle(exchangeWithRequest(req)));
            assertFailureCode(HubFailure.Code.DISCONNECTED, clients.send(all, "Notify", List.of()));
            assertFailureCode(HubFailure.Code.DISCONNECTED, clients.invoke(
                    "c1", "Ask", List.of(), HubCodecs.text(), Duration.ofSeconds(1), liveCancel.token()));
            assertFailureCode(HubFailure.Code.DISCONNECTED, groups.add("c1", "room"));
            assertFailureCode(HubFailure.Code.DISCONNECTED, groups.remove("c1", "room"));

            assertFalse(appExec.isShutdown());
            assertFalse(scheduler.isShutdown());
            assertEquals("alive", appExec.submit(() -> "alive").get(5, TimeUnit.SECONDS));
            assertEquals("alive", scheduler.submit(() -> "alive").get(5, TimeUnit.SECONDS));

            SignalRServer customServer = ServerBackendBridge.withFactory(
                    (catalog, opts, exec, sched, factory) -> {
                        capturedFactory.set(factory);
                        return new ServerBackend() {
                            /**
                             * Returns a never-completed stage to verify observation-only isolation.
                             *
                             * @param exchange incoming exchange
                             * @return pending minimal stage
                             */
                            @Override
                            public CompletionStage<Void> handle(Exchange exchange) {
                                return new CompletableFuture<Void>().minimalCompletionStage();
                            }

                            /**
                             * Returns clients facade from default backend.
                             *
                             * @param path endpoint path
                             * @return clients facade
                             */
                            @Override
                            public HubClients clients(String path) {
                                return server.clients(path);
                            }

                            /**
                             * Returns groups facade from default backend.
                             *
                             * @param path endpoint path
                             * @return groups facade
                             */
                            @Override
                            public HubGroups groups(String path) {
                                return server.groups(path);
                            }

                            /**
                             * Returns a completed minimal stage on shutdown.
                             *
                             * @return completed stage
                             */
                            @Override
                            public CompletionStage<Void> shutdown() {
                                return CompletableFuture.completedStage(null);
                            }
                        };
                    },
                    () -> SignalRServer.create(List.of(chat), ServerOptions.defaults(), appExec, scheduler));
            CompletableFuture<Void> derived = customServer.handle(exchangeWithRequest(req)).toCompletableFuture();
            assertTrue(derived.cancel(true));
            HubFailure createdFailure = capturedFactory.get().create(HubFailure.Code.OVERLOADED, "Capacity reached.");
            assertEquals(HubFailure.Code.OVERLOADED, createdFailure.code());
            customServer.close();
        } finally {
            appExec.shutdownNow();
            scheduler.shutdownNow();
            deadScheduler.shutdownNow();
        }
    }

    /**
     * Asserts that the given stage fails asynchronously with a {@link HubFailure} having {@code expectedCode}.
     *
     * @param expectedCode expected failure category
     * @param stage stage to observe
     */
    private static void assertFailureCode(HubFailure.Code expectedCode, CompletionStage<?> stage) {
        CompletionException ex = assertThrows(CompletionException.class, () -> stage.toCompletableFuture().join());
        HubFailure failure = assertInstanceOf(HubFailure.class, ex.getCause());
        assertEquals(expectedCode, failure.code());
    }

    /**
     * Creates a permissive test access policy.
     *
     * @return permissive {@link HubAccess} instance
     */
    private static HubAccess allowAllAccess() {
        return new HubAccess() {
            /**
             * Permits all test connections.
             *
             * @param path hub path
             * @param identity caller identity
             * @return {@code true}
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return true;
            }

            /**
             * Permits all test invocations.
             *
             * @param call hub call
             * @param target canonical target
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }
        };
    }

    /**
     * Creates a minimal stub {@link Exchange} exposing the supplied request snapshot.
     *
     * @param request request snapshot (may be null to test null rejection)
     * @return minimal exchange double
     */
    private static Exchange exchangeWithRequest(TransportRequest request) {
        return new Exchange() {
            /**
             * Returns the configured request snapshot.
             *
             * @return request snapshot
             */
            @Override
            public TransportRequest request() {
                return request;
            }

            /**
             * Returns an empty completed body stage.
             *
             * @param limit byte limit
             * @return empty buffer stage
             */
            @Override
            public CompletionStage<ByteBuffer> readBody(int limit) {
                return CompletableFuture.completedStage(ByteBuffer.allocate(0).asReadOnlyBuffer());
            }

            /**
             * Performs no action on cancelRead in this minimal stub.
             */
            @Override
            public void cancelRead() {}

            /**
             * Returns a completed response start stage.
             *
             * @param status HTTP status
             * @param headers response headers
             * @return completed stage
             */
            @Override
            public CompletionStage<Void> start(int status, Map<String, String> headers) {
                return CompletableFuture.completedStage(null);
            }

            /**
             * Returns a completed response write stage.
             *
             * @param bytes chunk bytes
             * @param flush flush flag
             * @return completed stage
             */
            @Override
            public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
                return CompletableFuture.completedStage(null);
            }

            /**
             * Returns a failed upgrade stage in this minimal stub.
             *
             * @param listener socket listener
             * @return failed stage
             */
            @Override
            public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
                return CompletableFuture.failedStage(new IllegalStateException("Not upgradeable"));
            }

            /**
             * Returns an uncompleted disconnection stage.
             *
             * @return pending disconnect stage
             */
            @Override
            public CompletionStage<Void> disconnected() {
                return new CompletableFuture<>();
            }

            /**
             * Performs no action on abort in this minimal stub.
             */
            @Override
            public void abort() {}
        };
    }

    /**
     * Creates a minimal {@link Exchange} capturing HTTP response status, headers, and UTF-8 body chunks.
     *
     * @param request request snapshot
     * @param statusOut captured status code
     * @param headersOut captured response headers
     * @param bodyOut captured UTF-8 body builder
     * @return capturing exchange double
     */
    private static Exchange capturingExchange(
            TransportRequest request,
            AtomicInteger statusOut,
            AtomicReference<Map<String, String>> headersOut,
            StringBuilder bodyOut) {
        return new Exchange() {
            /**
             * Returns the configured request snapshot.
             *
             * @return request snapshot
             */
            @Override
            public TransportRequest request() {
                return request;
            }

            /**
             * Returns an empty completed body stage.
             *
             * @param limit byte limit
             * @return empty buffer stage
             */
            @Override
            public CompletionStage<ByteBuffer> readBody(int limit) {
                return CompletableFuture.completedStage(ByteBuffer.allocate(0).asReadOnlyBuffer());
            }

            /**
             * Performs no action on cancelRead in this capturing stub.
             */
            @Override
            public void cancelRead() {}

            /**
             * Captures response status and headers and returns a completed stage.
             *
             * @param status HTTP status
             * @param headers response headers
             * @return completed stage
             */
            @Override
            public CompletionStage<Void> start(int status, Map<String, String> headers) {
                statusOut.set(status);
                headersOut.set(Map.copyOf(headers));
                return CompletableFuture.completedStage(null);
            }

            /**
             * Appends the remaining bytes of {@code bytes} as UTF-8 without mutating the caller buffer position.
             *
             * @param bytes chunk bytes
             * @param flush flush flag
             * @return completed stage
             */
            @Override
            public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
                ByteBuffer slice = bytes.slice();
                byte[] copy = new byte[slice.remaining()];
                slice.get(copy);
                bodyOut.append(new String(copy, StandardCharsets.UTF_8));
                return CompletableFuture.completedStage(null);
            }

            /**
             * Returns a failed upgrade stage in this HTTP-only capturing stub.
             *
             * @param listener socket listener
             * @return failed stage
             */
            @Override
            public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
                return CompletableFuture.failedStage(new IllegalStateException("Not upgradeable"));
            }

            /**
             * Returns an uncompleted disconnection stage.
             *
             * @return pending disconnect stage
             */
            @Override
            public CompletionStage<Void> disconnected() {
                return new CompletableFuture<>();
            }

            /**
             * Performs no action on abort in this capturing stub.
             */
            @Override
            public void abort() {}
        };
    }
}
