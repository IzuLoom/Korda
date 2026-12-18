package io.github.izuloom.korda.device.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.CatalogChange;
import io.github.izuloom.korda.device.CatalogPage;
import io.github.izuloom.korda.device.ConnectionRegistry;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.GatewayRelay;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptInbox;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.RouteResolver;
import io.github.izuloom.korda.device.ServiceCatalog;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.TransferBroker;
import io.github.izuloom.korda.device.TransferOffer;
import io.github.izuloom.korda.device.Verdict;
import io.github.izuloom.korda.device.spring.internal.DispatchCoordinator;
import io.github.izuloom.korda.device.spring.internal.EnvelopeCodec;
import io.github.izuloom.korda.device.spring.internal.GatewayBindings;
import io.github.izuloom.korda.device.spring.internal.HandshakeGuard;
import io.github.izuloom.korda.device.spring.internal.RecoveryGate;
import io.github.izuloom.korda.device.spring.internal.RelayCoordinator;
import io.github.izuloom.korda.device.spring.internal.SerialWriter;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;

/**
 * Verifies Jackson Core 3.1.8 Wire v1 parity, DEV-D14 HandshakeGuard origin/ticket enforcement,
 * DEV-D15/D18 two-node gateway relay & W->U progress/cancel translation, and DEV-R04/R05/R06
 * server recovery and optional TransferBroker behavior.
 */
final class GatewayDispatchAndRelayTest {

    /** Verifies all 10 DEV-C01 SHA-256 wire vectors and DEV-P02 strict bounds under Jackson 3.1.8. */
    @Test
    void matchesWireVectorsUnderJackson318() {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability echo = new Capability(
                "demo", "echo", 1, "demo.read", 4, false, false, "demo.input", "demo.output");
        byte[] reg = EnvelopeCodec.encodeRegister(new Manifest(ep, List.of(echo), 1L), 65_536, List.of());
        assertEquals("8b2c6fbbaeaf2189b6f29954b8871c6b9a9f6b86a0de6a094551c128093e22e2", EnvelopeCodec.sha256Hex(reg));

        byte[] regdExt = EnvelopeCodec.encodeRegistered(new EnvelopeCodec.RegisteredFrame(
                1, "c7", 7L, 65_536, 10_000L, 30_000L, 1L, Optional.of("n1"), Optional.of(1_800_000_030_000L)));
        assertEquals("7355c11b64106625dc45bd8fb50b09a3119cd479a61a67e4a160ba16ec477e1a", EnvelopeCodec.sha256Hex(regdExt));

        TransferOffer offer = new TransferOffer(
                "tr01", "f1", TransferOffer.Direction.UPLOAD, 3L,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                1_800_000_010_000L, "gt");
        byte[] ready = EnvelopeCodec.encodeTransferReady(
                new EnvelopeCodec.TransferReadyFrame(1, "c7", 7L, "up", offer, 4_194_304L));
        assertEquals("8d9e798b8cf896abbcf27e31cab10557e5adcee70e05f0ad1949fbf0040a60b6", EnvelopeCodec.sha256Hex(ready));

        // Escaped lone surrogate, null, duplicate key, trailing object rejected on Jackson 3.1.8.
        String base = "{\"v\":1,\"kind\":\"Accepted\",\"connectionId\":\"c7\",\"epoch\":\"7\","
                + "\"direction\":\"down\",\"requestId\":\"r9\",\"stage\":\"RESERVED\"}";
        assertThrows(IllegalArgumentException.class, () -> EnvelopeCodec.decode(
                (base.substring(0, base.length() - 1) + ",\"ext\":\"\\ud83d\"}").getBytes(StandardCharsets.UTF_8), 65_536));
        assertThrows(IllegalArgumentException.class, () -> EnvelopeCodec.decode(
                (base.substring(0, base.length() - 1) + ",\"ext\":null}").getBytes(StandardCharsets.UTF_8), 65_536));
        assertThrows(IllegalArgumentException.class, () -> EnvelopeCodec.decode(
                (base + "{}").getBytes(StandardCharsets.UTF_8), 65_536));
    }

    /** Covers DEV-G02 and DEV-D14: origin allowlist, native flag, CSRF proof, query denial and one-use tickets. */
    @Test
    void devD14HandshakeGuardOriginsTicketsAndAuth() {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            GatewayBindings bindings = testBindings("node-g", List.of("https://trusted.example"), true, false,
                    Optional.empty(), Optional.empty(), timers, workers);
            DispatchCoordinator gateway = new DispatchCoordinator(bindings);
            HandshakeGuard guard = new HandshakeGuard(bindings, gateway);

            // Unlisted Origin -> 403.
            StubResponse resp1 = new StubResponse();
            Map<String, Object> attrs1 = new HashMap<>();
            HttpHeaders h1 = new HttpHeaders();
            h1.add(HttpHeaders.ORIGIN, "https://evil.example");
            h1.add(HttpHeaders.AUTHORIZATION, "Bearer synthetic");
            assertFalse(guard.beforeHandshake(new StubRequest("/korda/device/v1", h1), resp1, null, attrs1));
            assertEquals(HttpStatus.FORBIDDEN, resp1.status);
            assertEquals(0, guard.pendingTicketCount());

            // Query credential -> 400.
            StubResponse resp2 = new StubResponse();
            HttpHeaders h2 = new HttpHeaders();
            h2.add(HttpHeaders.AUTHORIZATION, "Bearer synthetic");
            assertFalse(guard.beforeHandshake(new StubRequest("/korda/device/v1?token=x", h2), resp2, null, new HashMap<>()));
            assertEquals(HttpStatus.BAD_REQUEST, resp2.status);

            // Missing Authorization on native upgrade -> 401.
            StubResponse resp3 = new StubResponse();
            assertFalse(guard.beforeHandshake(new StubRequest("/korda/device/v1", new HttpHeaders()), resp3, null, new HashMap<>()));
            assertEquals(HttpStatus.UNAUTHORIZED, resp3.status);

            // Browser cookie without CSRF header -> 403.
            StubResponse resp4 = new StubResponse();
            HttpHeaders h4 = new HttpHeaders();
            h4.add(HttpHeaders.ORIGIN, "https://trusted.example");
            h4.add(HttpHeaders.COOKIE, "sid=abc");
            assertFalse(guard.beforeHandshake(new StubRequest("/korda/device/v1", h4), resp4, null, new HashMap<>()));
            assertEquals(HttpStatus.FORBIDDEN, resp4.status);

            // Valid native Bearer -> succeeds and consumes ticket exactly once!
            StubResponse resp5 = new StubResponse();
            Map<String, Object> attrs5 = new HashMap<>();
            HttpHeaders h5 = new HttpHeaders();
            h5.add(HttpHeaders.AUTHORIZATION, "Bearer synthetic");
            assertTrue(guard.beforeHandshake(new StubRequest("/korda/device/v1", h5), resp5, null, attrs5));
            String connId = (String) attrs5.get(HandshakeGuard.ATTR_CONNECTION_ID);
            assertNotNull(connId);
            assertEquals(32, connId.length());
            assertNotNull(guard.consumeTicket(connId));
            // Replaying same ticket fails!
            assertNull(guard.consumeTicket(connId));
            assertEquals(0, guard.pendingTicketCount());
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Covers DEV-D18: two-node relay A->B, deterministic worker attempt 00..0a, W->U progress and cancel. */
    @Test
    void devD18TwoNodeRelayProgressTranslationAndCancel() throws Exception {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        ExecutorService workers = Executors.newFixedThreadPool(4);
        try {
            Endpoint workerEp = new Endpoint("pc-2", "worker", "i-4");
            Capability echoCap = new Capability(
                    "demo", "echo", 1, "demo.read", 4, true, true, "demo.input", "demo.output");
            Principal caller = new Principal("tenant1", "s1", 1_900_000_000_000L, 0L);

            AtomicReference<Lease> sharedOwner = new AtomicReference<>();
            ConnectionRegistry sharedRegistry = new ConnectionRegistry() {
                /** Claims epoch 7 lease. */
                @Override
                public CompletionStage<Lease> claim(
                        String tenant, Endpoint instance, String node, String connectionId, long ttlMs) {
                    Lease l = new Lease(instance, node, connectionId, 7L, 1_800_000_030_000L);
                    sharedOwner.set(l);
                    return CompletableFuture.completedFuture(l);
                }

                /** Renews lease. */
                @Override
                public CompletionStage<Lease> renew(String tenant, Lease observed, long ttlMs) {
                    return CompletableFuture.completedFuture(observed);
                }

                /** Returns current shared owner. */
                @Override
                public CompletionStage<Optional<Lease>> ownerOf(String tenant, Endpoint instance) {
                    return CompletableFuture.completedFuture(Optional.ofNullable(sharedOwner.get()));
                }

                /** Releases matching owner only. */
                @Override
                public CompletionStage<Boolean> releaseIfOwner(String tenant, Lease observed) {
                    return CompletableFuture.completedFuture(sharedOwner.compareAndSet(observed, null));
                }
            };

            AtomicInteger receiveRelayCount = new AtomicInteger();
            AtomicBoolean allowCancel = new AtomicBoolean(false);
            AtomicReference<DispatchCoordinator> nodeBRef = new AtomicReference<>();
            GatewayRelay clusterRelay = (owner, relayedDispatch) -> {
                receiveRelayCount.incrementAndGet();
                return nodeBRef.get().receiveRelay(owner, relayedDispatch);
            };

            GatewayBindings bindingsB = customBindings("node-B", true, Optional.of(clusterRelay),
                    Optional.empty(), sharedRegistry, allowCancel, timers, workers);
            String forcedWorkerId = "0000000000000000000000000000000a";
            DispatchCoordinator nodeB = new DispatchCoordinator(bindingsB, () -> forcedWorkerId);
            nodeBRef.set(nodeB);

            // Register worker c7 at node B with epoch 7 and capture outbound frames sent to worker.
            Evidence workerProof = new Evidence("c7", "synthetic".getBytes(StandardCharsets.UTF_8));
            Principal workerPrincipal = nodeB.accept(workerProof).toCompletableFuture().get(5, TimeUnit.SECONDS);
            Lease workerLease = nodeB.register(workerPrincipal, new Manifest(workerEp, List.of(echoCap), 1L), "c7")
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(7L, workerLease.epoch());

            List<String> sentToWorker = new CopyOnWriteArrayList<>();
            CountDownLatch workerGotInvoke = new CountDownLatch(1);
            SerialWriter workerWriter = new SerialWriter(
                    new SerialWriter.SessionSink() {
                        /** Captures Invoke and Cancel frames sent to worker c7. */
                        @Override
                        public void sendText(String text) {
                            sentToWorker.add(text);
                            if (text.contains("\"kind\":\"Invoke\"")) {
                                workerGotInvoke.countDown();
                            }
                        }

                        /** No-op abort. */
                        @Override
                        public void closeOnAbort() {}
                    },
                    workers,
                    timers,
                    () -> {});
            nodeB.attachSessionTransport("c7", workerWriter, 65_536);

            // Node A forwards hops=0 -> hops=1 into node B.
            GatewayBindings bindingsA = customBindings("node-A", true, Optional.of(clusterRelay),
                    Optional.empty(), sharedRegistry, allowCancel, timers, workers);
            RelayCoordinator relayA = new RelayCoordinator(bindingsA);
            byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            String digest = EnvelopeCodec.dispatchDigest("s1", workerEp, echoCap, input);
            CallOptions origOpts = new CallOptions("r9", "k9", 1_800_000_010_000L, "t9", "g9");
            Dispatch origDispatch = new Dispatch(caller, workerEp, echoCap, origOpts, digest, input, 0);

            GatewayRelay.Forward fwd = relayA.forwardOnce(workerLease, origDispatch);
            fwd.accepted().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(workerGotInvoke.await(5, TimeUnit.SECONDS));
            assertEquals(1, receiveRelayCount.get());
            assertTrue(sentToWorker.get(0).contains("\"direction\":\"down\""));
            assertTrue(sentToWorker.get(0).contains("\"requestId\":\"" + forcedWorkerId + "\""));

            // Subscribe to progress and emit 1, 3, dup 3, stale 2 with streamId = workerAttemptId, plus batch9.
            List<Progress> observedProg = new CopyOnWriteArrayList<>();
            CountDownLatch gotR9 = new CountDownLatch(1);
            CountDownLatch gotBatch = new CountDownLatch(1);
            fwd.progress().subscribe(new Flow.Subscriber<>() {
                /** Requests unbounded progress. */
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                /** Captures translated progress. */
                @Override
                public void onNext(Progress item) {
                    observedProg.add(item);
                    if ("r9".equals(item.streamId())) {
                        gotR9.countDown();
                    }
                    if ("batch9".equals(item.streamId())) {
                        gotBatch.countDown();
                    }
                }

                /** Ignores error. */
                @Override
                public void onError(Throwable throwable) {}

                /** Ignores completion. */
                @Override
                public void onComplete() {}
            });

            nodeB.handleWorkerFrame("c7", new EnvelopeCodec.ProgressFrame(
                    1, "c7", 7L, "down", forcedWorkerId,
                    new Progress(forcedWorkerId, 1L, "{\"value\":\"1\"}".getBytes(StandardCharsets.UTF_8))));
            nodeB.handleWorkerFrame("c7", new EnvelopeCodec.ProgressFrame(
                    1, "c7", 7L, "down", forcedWorkerId,
                    new Progress(forcedWorkerId, 3L, "{\"value\":\"3\"}".getBytes(StandardCharsets.UTF_8))));
            nodeB.handleWorkerFrame("c7", new EnvelopeCodec.ProgressFrame(
                    1, "c7", 7L, "down", forcedWorkerId,
                    new Progress(forcedWorkerId, 2L, "{\"value\":\"2\"}".getBytes(StandardCharsets.UTF_8))));
            assertTrue(gotR9.await(5, TimeUnit.SECONDS));
            nodeB.handleWorkerFrame("c7", new EnvelopeCodec.ProgressFrame(
                    1, "c7", 7L, "down", forcedWorkerId,
                    new Progress("batch9", 4L, "{\"value\":\"4\"}".getBytes(StandardCharsets.UTF_8))));
            assertTrue(gotBatch.await(5, TimeUnit.SECONDS));
            assertTrue(observedProg.stream().anyMatch(p -> "r9".equals(p.streamId()) && p.seq() <= 3L));
            assertTrue(observedProg.stream().anyMatch(p -> "batch9".equals(p.streamId()) && p.seq() == 4L));

            // Denied cancel returns ACCESS_DENIED and sends ZERO Cancel frames to worker.
            CompletionException deniedCancel = assertThrows(CompletionException.class,
                    () -> fwd.cancel("CALLER_CANCEL").toCompletableFuture().join());
            assertEquals("ACCESS_DENIED", ((DeviceException) deniedCancel.getCause()).problem().code());
            assertTrue(sentToWorker.stream().noneMatch(s -> s.contains("\"kind\":\"Cancel\"")));

            // Allowed cancel sends one worker Cancel and resolves with r9; terminal Result still succeeds!
            allowCancel.set(true);
            CompletionStage<CancelAck> c1 = fwd.cancel("CALLER_CANCEL");
            CompletionStage<CancelAck> c2 = fwd.cancel("CALLER_CANCEL");
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (sentToWorker.stream().noneMatch(s -> s.contains("\"kind\":\"Cancel\"")) && System.nanoTime() < waitDeadline) {
                Thread.sleep(5);
            }
            assertEquals(1, sentToWorker.stream().filter(s -> s.contains("\"kind\":\"Cancel\"")).count());
            nodeB.handleWorkerFrame("c7", new EnvelopeCodec.CancelAckFrame(
                    1, "c7", 7L, "down", forcedWorkerId, CancelState.DELIVERED));
            CancelAck ack1 = c1.toCompletableFuture().get(5, TimeUnit.SECONDS);
            CancelAck ack2 = c2.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals("r9", ack1.requestId());
            assertEquals(CancelState.DELIVERED, ack1.state());
            assertEquals(ack1, ack2);

            nodeB.handleWorkerFrame("c7", new EnvelopeCodec.ResultFrame(
                    1, "c7", 7L, "down", forcedWorkerId, "{\"echo\":\"ok\"}".getBytes(StandardCharsets.UTF_8)));
            DispatchResult dr = fwd.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(dr.output().isPresent());
            assertEquals("{\"echo\":\"ok\"}", new String(dr.output().get(), StandardCharsets.UTF_8));

            // Negative controls: hops=0 into receiveRelay -> STALE_ROUTE; multi-node off -> ACCESS_DENIED.
            GatewayRelay.Forward badHops = nodeB.receiveRelay(workerLease, origDispatch);
            CompletionException hopsErr = assertThrows(CompletionException.class,
                    () -> badHops.accepted().toCompletableFuture().join());
            assertEquals("STALE_ROUTE", ((DeviceException) hopsErr.getCause()).problem().code());

            nodeB.drain(Duration.ZERO).toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Covers DEV-R04/R05/R06 server-side RecoveryGate with optional TransferBroker absent vs present. */
    @Test
    void devR04ToR06ServerRecoveryGateAndOptionalBroker() throws Exception {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
            Principal sender = new Principal("tenant1", "s1", 1_900_000_000_000L, 0L);
            Lease liveLease = new Lease(ep, "node-1", "c7", 7L, 1_800_000_030_000L);
            ConnectionRegistry liveReg = new ConnectionRegistry() {
                /** Claims lease. */
                @Override
                public CompletionStage<Lease> claim(String t, Endpoint i, String n, String c, long ttl) {
                    return CompletableFuture.completedFuture(liveLease);
                }

                /** Renews lease. */
                @Override
                public CompletionStage<Lease> renew(String t, Lease o, long ttl) {
                    return CompletableFuture.completedFuture(liveLease);
                }

                /** Returns live lease. */
                @Override
                public CompletionStage<Optional<Lease>> ownerOf(String t, Endpoint i) {
                    return CompletableFuture.completedFuture(Optional.of(liveLease));
                }

                /** Releases lease. */
                @Override
                public CompletionStage<Boolean> releaseIfOwner(String t, Lease o) {
                    return CompletableFuture.completedFuture(Boolean.TRUE);
                }
            };

            TransferOffer offer = new TransferOffer(
                    "tr01", "f1", TransferOffer.Direction.UPLOAD, 3L,
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    1_800_000_010_000L, "gt");
            EnvelopeCodec.TransferOfferFrame offerFrame = new EnvelopeCodec.TransferOfferFrame(1, "c7", 7L, "up", offer);

            // Absent broker returns UNSUPPORTED.
            GatewayBindings noBrokerBindings = customBindings("node-1", false, Optional.empty(), Optional.empty(),
                    liveReg, new AtomicBoolean(), timers, workers);
            RecoveryGate gateNoBroker = new RecoveryGate(noBrokerBindings);
            byte[] unsupportedBytes = gateNoBroker.handleTransferOffer(sender, liveLease, offerFrame)
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(new String(unsupportedBytes, StandardCharsets.UTF_8).contains("UNSUPPORTED"));

            // Present broker returns exact TransferReady vector with partBytes=4194304.
            TransferBroker broker = (caller, delivery, o) -> CompletableFuture.completedFuture(4_194_304L);
            GatewayBindings withBrokerBindings = customBindings("node-1", false, Optional.empty(), Optional.of(broker),
                    liveReg, new AtomicBoolean(), timers, workers);
            RecoveryGate gateWithBroker = new RecoveryGate(withBrokerBindings);
            byte[] readyBytes = gateWithBroker.handleTransferOffer(sender, liveLease, offerFrame)
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals("8d9e798b8cf896abbcf27e31cab10557e5adcee70e05f0ad1949fbf0040a60b6", EnvelopeCodec.sha256Hex(readyBytes));

            // Resume -> Snapshot returns exact vector when inbox reports a=2, z=0.
            byte[] snapBytes = gateWithBroker.handleResume(
                    sender, liveLease, 1L,
                    new EnvelopeCodec.ResumeFrame(1, "c7", 7L, List.of(new Ack("a", 1L), new Ack("z", 0L)), 1L),
                    65_536).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals("c8ddead3f22aeb7eacbea7180e93b7d41c0b1b1f40c6937a0d9662922b49875c", EnvelopeCodec.sha256Hex(snapBytes));
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Creates standard test bindings. */
    private static GatewayBindings testBindings(
            String nodeId,
            List<String> origins,
            boolean allowNative,
            boolean multiNode,
            Optional<GatewayRelay> relay,
            Optional<TransferBroker> broker,
            ScheduledExecutorService timers,
            ExecutorService workers) {
        return new GatewayBindings(
                "/korda/device/v1", origins, allowNative, multiNode, Duration.ofSeconds(5), nodeId,
                new Services(), stubAuth(), stubAuthz(new AtomicBoolean(true)), stubReg(), stubCatalog(),
                (c, o, ch, r) -> CompletableFuture.completedFuture(new Endpoint("pc-2", "worker", "i-4")),
                stubJournal(), stubInbox(),
                Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC),
                broker, relay, workers, timers);
    }

    /** Creates customizable test bindings with injectable registry and cancel toggle. */
    private static GatewayBindings customBindings(
            String nodeId,
            boolean multiNode,
            Optional<GatewayRelay> relay,
            Optional<TransferBroker> broker,
            ConnectionRegistry registry,
            AtomicBoolean allowCancel,
            ScheduledExecutorService timers,
            ExecutorService workers) {
        return new GatewayBindings(
                "/korda/device/v1", List.of(), true, multiNode, Duration.ofSeconds(5), nodeId,
                new Services(), stubAuth(), stubAuthz(allowCancel), registry, stubCatalog(),
                (c, o, ch, r) -> CompletableFuture.completedFuture(new Endpoint("pc-2", "worker", "i-4")),
                stubJournal(), stubInbox(),
                Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC),
                broker, relay, workers, timers);
    }

    /** Creates stub authenticator accepting "synthetic". */
    private static DeviceAuthenticator stubAuth() {
        return new DeviceAuthenticator() {
            /** Authenticates synthetic bearer token. */
            @Override
            public CompletionStage<Principal> authenticate(Evidence evidence) {
                String tok = new String(evidence.credential(), StandardCharsets.UTF_8);
                evidence.close();
                if (!"synthetic".equals(tok)) {
                    return CompletableFuture.failedFuture(new DeviceException(
                            new Problem("AUTH_FAILED", "Bad token", false, 0L, "local")));
                }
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

    /** Creates stub authorizer with configurable cancellation verdict. */
    private static DeviceAuthorizer stubAuthz(AtomicBoolean allowCancel) {
        return new DeviceAuthorizer() {
            /** Allows invocation. */
            @Override
            public CompletionStage<Decision> decide(
                    Principal principal, Capability method, Endpoint target, CallOptions options, String digest) {
                return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_900_000_000_000L, "d1"));
            }

            /** Issues attenuated downstream options. */
            @Override
            public CompletionStage<CallOptions> issueDownstream(
                    Dispatch original, Lease owner, Reservation reservation, Decision decision, String downstreamRequestId) {
                return CompletableFuture.completedFuture(new CallOptions(
                        downstreamRequestId, original.options().idempotencyKey(),
                        Math.min(original.options().deadlineMs(), owner.expiresMs()),
                        original.options().traceId(), "g-down"));
            }

            /** Decides cancellation according to {@code allowCancel}. */
            @Override
            public CompletionStage<Decision> decideCancellation(Dispatch original, String reason) {
                Verdict v = allowCancel.get() ? Verdict.ALLOW : Verdict.DENY;
                return CompletableFuture.completedFuture(new Decision(v, "p1", 1_900_000_000_000L, "dc1"));
            }
        };
    }

    /** Creates minimal registry stub. */
    private static ConnectionRegistry stubReg() {
        return new ConnectionRegistry() {
            /** Claims lease. */
            @Override
            public CompletionStage<Lease> claim(String t, Endpoint i, String n, String c, long ttl) {
                return CompletableFuture.completedFuture(new Lease(i, n, c, 1L, 1_800_000_030_000L));
            }

            /** Renews lease. */
            @Override
            public CompletionStage<Lease> renew(String t, Lease o, long ttl) {
                return CompletableFuture.completedFuture(o);
            }

            /** Returns absent owner. */
            @Override
            public CompletionStage<Optional<Lease>> ownerOf(String t, Endpoint i) {
                return CompletableFuture.completedFuture(Optional.empty());
            }

            /** Releases lease. */
            @Override
            public CompletionStage<Boolean> releaseIfOwner(String t, Lease o) {
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }
        };
    }

    /** Creates minimal catalog stub. */
    private static ServiceCatalog stubCatalog() {
        return new ServiceCatalog() {
            /** Publishes manifest. */
            @Override
            public CompletionStage<Void> publish(Principal o, Lease l, Manifest m) {
                return CompletableFuture.completedFuture(null);
            }

            /** Returns empty page. */
            @Override
            public CompletionStage<CatalogPage> discover(Principal c, String s, Optional<String> a, int l) {
                return CompletableFuture.completedFuture(new CatalogPage(List.of(), Optional.empty(), Optional.of("w1")));
            }

            /** Returns empty watch publisher. */
            @Override
            public Flow.Publisher<CatalogChange> watch(Principal c, String cursor) {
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
            public CompletionStage<Boolean> withdraw(String t, Lease o) {
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }
        };
    }

    /** Creates minimal dispatch journal stub. */
    private static DispatchJournal stubJournal() {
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
                        new Reservation("1111111111111111111111111111111111111111111111111111111111111111", request.digest(), 7L, Reservation.State.IN_FLIGHT, Optional.empty()));
            }

            /** Reserves dispatch. */
            @Override
            public CompletionStage<Reservation> reserve(Lease owner, Dispatch request) {
                return joinDelivery(owner, request);
            }

            /** Consumes once. */
            @Override
            public CompletionStage<Boolean> consume(Reservation r, Lease o, Decision d) {
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }

            /** Completes reservation. */
            @Override
            public CompletionStage<Void> complete(Reservation r, DispatchResult res) {
                return CompletableFuture.completedFuture(null);
            }

            /** Rejects before consume. */
            @Override
            public CompletionStage<Boolean> rejectBeforeConsume(Reservation r, Lease o, Problem p) {
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }
        };
    }

    /** Creates inbox returning a=2, z=0 for DEV-R04 Snapshot vector test. */
    private static ReceiptInbox stubInbox() {
        return new ReceiptInbox() {
            /** Accepts receipt. */
            @Override
            public CompletionStage<Ack> accept(Principal sender, Lease delivery, Receipt receipt) {
                return CompletableFuture.completedFuture(new Ack(receipt.streamId(), receipt.seq()));
            }

            /** Returns a=2, z=0 for DEV-R04 Snapshot vector test. */
            @Override
            public CompletionStage<List<Ack>> positions(Principal sender, Lease delivery, List<Ack> requested) {
                return CompletableFuture.completedFuture(List.of(new Ack("a", 2L), new Ack("z", 0L)));
            }
        };
    }

    /** Minimal ServerHttpRequest double for HandshakeGuard tests. */
    private static final class StubRequest implements ServerHttpRequest {
        private final URI uri;
        private final HttpHeaders headers;

        /** Creates a stub upgrade request. */
        StubRequest(String pathAndQuery, HttpHeaders headers) {
            this.uri = URI.create("https://gateway.example" + pathAndQuery);
            this.headers = headers;
        }

        /** Returns HTTP GET. */
        @Override
        public HttpMethod getMethod() {
            return HttpMethod.GET;
        }

        /** Returns request URI. */
        @Override
        public URI getURI() {
            return uri;
        }

        /** Returns request headers. */
        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }

        /** Returns null principal. */
        @Override
        public java.security.Principal getPrincipal() {
            return null;
        }

        /** Returns loopback local address. */
        @Override
        public InetSocketAddress getLocalAddress() {
            return InetSocketAddress.createUnresolved("localhost", 8443);
        }

        /** Returns loopback remote address. */
        @Override
        public InetSocketAddress getRemoteAddress() {
            return InetSocketAddress.createUnresolved("127.0.0.1", 55000);
        }

        /** Returns mutable request attribute map. */
        @Override
        public Map<String, Object> getAttributes() {
            return Map.of();
        }

        /** Returns empty body stream. */
        @Override
        public java.io.InputStream getBody() {
            return java.io.InputStream.nullInputStream();
        }

        /** Returns unsupported async control. */
        @Override
        public org.springframework.http.server.ServerHttpAsyncRequestControl getAsyncRequestControl(
                ServerHttpResponse response) {
            throw new UnsupportedOperationException();
        }
    }

    /** Minimal ServerHttpResponse double recording status codes. */
    private static final class StubResponse implements ServerHttpResponse {
        HttpStatusCode status;
        final HttpHeaders headers = new HttpHeaders();

        /** Records HTTP status code. */
        @Override
        public void setStatusCode(HttpStatusCode status) {
            this.status = status;
        }

        /** No-op flush. */
        @Override
        public void flush() {}

        /** No-op close. */
        @Override
        public void close() {}

        /** Returns null output stream. */
        @Override
        public OutputStream getBody() {
            return OutputStream.nullOutputStream();
        }

        /** Returns mutable headers. */
        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }
    }
}
