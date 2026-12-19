package io.github.izuloom.korda.signalr.internal.runtime.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubClients;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubGroups;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.json.JsonBodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.pack.MessagePackBodyCodec;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link HubDirectory} covering RUN-13 routing, overlapping group deduplication,
 * exact case matching, the 1,024-group ceiling, cached mixed-codec fan-out, lexicographic failure
 * selection, reverse-call ownership tracking, scoped views, and concurrent disconnect cleanup.
 */
final class HubDirectoryTest {

    private static final FailureFactory FAILURES = new TestFailureFactory();

    /**
     * Verifies connection, user, and group registration, exact case sensitivity, overlapping group
     * deduplication, exclusions, anonymous user omission, and path isolation (RUN-13).
     */
    @Test
    void routesAudiencesWithDeduplicationExclusionsAndPathIsolation() {
        HubDirectory lab = new HubDirectory("/lab", FAILURES);
        HubDirectory lab2 = new HubDirectory("/lab2", FAILURES);

        RecordingSession c1 = new RecordingSession("c1", Optional.of("userA"), HubProtocol.JSON);
        RecordingSession c2 = new RecordingSession("c2", Optional.of("userA"), HubProtocol.JSON);
        RecordingSession anon = new RecordingSession("c3", Optional.empty(), HubProtocol.JSON);
        RecordingSession otherPath = new RecordingSession("c4", Optional.of("userA"), HubProtocol.JSON);

        assertTrue(lab.register(c1));
        assertTrue(lab.register(c2));
        assertTrue(lab.register(anon));
        assertFalse(lab.register(new RecordingSession("c1", Optional.of("userA"), HubProtocol.JSON)));
        assertTrue(lab2.register(otherPath));

        awaitSuccess(lab.groups().add("c1", "Red"));
        awaitSuccess(lab.groups().add("c1", "red"));
        awaitSuccess(lab.groups().add("c2", "Red"));
        awaitSuccess(lab.groups().add("c2", "blue"));
        awaitSuccess(lab2.groups().add("c4", "Red"));

        // Overlapping groups deliver once per connection; case is exact; /lab2 stays isolated.
        HubAudience overlapping = new HubAudience(HubAudience.Kind.GROUPS, Set.of("Red", "red", "blue"), Set.of());
        awaitSuccess(lab.clients().send(overlapping, "GroupValue", List.of(new HubValue.Text("p1"))));
        assertEquals(1, c1.receivedPayloads.size());
        assertEquals(1, c2.receivedPayloads.size());
        assertEquals(0, anon.receivedPayloads.size());
        assertEquals(0, otherPath.receivedPayloads.size());

        // Case-sensitive group "red" hits only c1.
        awaitSuccess(lab.clients().send(
                new HubAudience(HubAudience.Kind.GROUPS, Set.of("red"), Set.of()),
                "CaseOnly",
                List.of()));
        assertEquals(2, c1.receivedPayloads.size());
        assertEquals(1, c2.receivedPayloads.size());

        // USERS routes only authenticated userA connections and respects exclusions.
        awaitSuccess(lab.clients().send(
                new HubAudience(HubAudience.Kind.USERS, Set.of("userA"), Set.of("c2")),
                "UserMsg",
                List.of()));
        assertEquals(3, c1.receivedPayloads.size());
        assertEquals(1, c2.receivedPayloads.size());
        assertEquals(0, anon.receivedPayloads.size());

        // ALL minus excluded hits remaining connections including anonymous.
        awaitSuccess(lab.clients().send(
                new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of("c1")),
                "Broadcast",
                List.of()));
        assertEquals(3, c1.receivedPayloads.size());
        assertEquals(2, c2.receivedPayloads.size());
        assertEquals(1, anon.receivedPayloads.size());

        // Stale unregister with different instance does not remove active entry.
        lab.unregister(new RecordingSession("c1", Optional.of("userA"), HubProtocol.JSON));
        assertEquals(3, lab.snapshot().connections());

        // True unregister cleans user and group buckets completely.
        lab.unregister(c1);
        lab.unregister(c2);
        lab.unregister(anon);
        assertEquals(new HubDirectory.Snapshot(0, 0, 0, 0, 0), lab.snapshot());

        lab2.unregister(otherPath);
        assertEquals(new HubDirectory.Snapshot(0, 0, 0, 0, 0), lab2.snapshot());
    }

    /**
     * Verifies the 1,024-group-per-connection ceiling, idempotent duplicate adds even at 1,024,
     * no-op operations on missing connections, and bucket cleanup on removal.
     */
    @Test
    void enforcesGroupLimitAndIdempotency() {
        HubDirectory dir = new HubDirectory("/chat", FAILURES);
        RecordingSession session = new RecordingSession("conn-1", Optional.of("u1"), HubProtocol.JSON);
        assertTrue(dir.register(session));

        for (int i = 0; i < HubDirectory.MAX_GROUPS_PER_CONNECTION; i++) {
            awaitSuccess(dir.groups().add("conn-1", "g-" + i));
        }
        assertEquals(HubDirectory.MAX_GROUPS_PER_CONNECTION, dir.snapshot().groups());
        assertEquals(HubDirectory.MAX_GROUPS_PER_CONNECTION, dir.snapshot().totalGroupMemberships());

        // Duplicate membership at limit is a no-op success.
        awaitSuccess(dir.groups().add("conn-1", "g-0"));
        assertEquals(HubDirectory.MAX_GROUPS_PER_CONNECTION, dir.snapshot().groups());

        // 1,025th distinct group fails with OVERLOADED.
        HubFailure overflow = awaitFailure(dir.groups().add("conn-1", "g-overflow"));
        assertEquals(HubFailure.Code.OVERLOADED, overflow.code());
        assertEquals(HubDirectory.MAX_GROUPS_PER_CONNECTION, dir.snapshot().groups());

        // Removing one group frees space and removes its empty bucket.
        awaitSuccess(dir.groups().remove("conn-1", "g-0"));
        assertEquals(HubDirectory.MAX_GROUPS_PER_CONNECTION - 1, dir.snapshot().groups());
        awaitSuccess(dir.groups().add("conn-1", "g-overflow"));
        assertEquals(HubDirectory.MAX_GROUPS_PER_CONNECTION, dir.snapshot().groups());

        // Missing connection add/remove are no-ops without mutating buckets.
        awaitSuccess(dir.groups().add("absent", "ghost-group"));
        awaitSuccess(dir.groups().remove("absent", "ghost-group"));
        assertEquals(HubDirectory.MAX_GROUPS_PER_CONNECTION, dir.snapshot().groups());

        dir.unregister(session);
        assertEquals(new HubDirectory.Snapshot(0, 0, 0, 0, 0), dir.snapshot());
    }

    /**
     * Verifies single-pass encoding per protocol with shared immutable {@link FramedPayload} instances
     * across mixed JSON and MessagePack recipients, plus partial protocol encoding failure isolation.
     */
    @Test
    void cachesEncodedPayloadsPerProtocolAndIsolatesCodecFailures() {
        CountingBodyCodec jsonSpy = new CountingBodyCodec(JsonBodyCodec.INSTANCE);
        CountingBodyCodec packSpy = new CountingBodyCodec(MessagePackBodyCodec.INSTANCE);
        HubDirectory dir = new HubDirectory("/mixed", FAILURES, jsonSpy, packSpy);

        RecordingSession j1 = new RecordingSession("j1", Optional.empty(), HubProtocol.JSON);
        RecordingSession j2 = new RecordingSession("j2", Optional.empty(), HubProtocol.JSON);
        RecordingSession p1 = new RecordingSession("p1", Optional.empty(), HubProtocol.MESSAGEPACK);
        RecordingSession p2 = new RecordingSession("p2", Optional.empty(), HubProtocol.MESSAGEPACK);
        dir.register(j1);
        dir.register(j2);
        dir.register(p1);
        dir.register(p2);

        awaitSuccess(dir.clients().send(
                new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of()),
                "Notice",
                List.of(new HubValue.Text("hello"))));

        assertEquals(1, jsonSpy.writeCount.get());
        assertEquals(1, packSpy.writeCount.get());
        assertEquals(1, j1.receivedPayloads.size());
        assertEquals(1, j2.receivedPayloads.size());
        assertSame(j1.receivedPayloads.getFirst(), j2.receivedPayloads.getFirst());
        assertEquals(1, p1.receivedPayloads.size());
        assertEquals(1, p2.receivedPayloads.size());
        assertSame(p1.receivedPayloads.getFirst(), p2.receivedPayloads.getFirst());

        // BigInteger beyond uint64 fails MessagePack encoding with BINDING while still delivering to JSON.
        BigInteger huge = BigInteger.ONE.shiftLeft(80);
        HubFailure failure = awaitFailure(dir.clients().send(
                new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of()),
                "BigNum",
                List.of(new HubValue.Int(huge))));
        assertEquals(HubFailure.Code.BINDING, failure.code());
        assertEquals(2, j1.receivedPayloads.size());
        assertEquals(2, j2.receivedPayloads.size());
        assertEquals(1, p1.receivedPayloads.size());
        assertEquals(1, p2.receivedPayloads.size());

        // Empty audience succeeds without encoding.
        int writesBefore = jsonSpy.writeCount.get() + packSpy.writeCount.get();
        awaitSuccess(dir.clients().send(
                new HubAudience(HubAudience.Kind.GROUPS, Set.of("nobody"), Set.of()),
                "Skip",
                List.of(new HubValue.Int(huge))));
        assertEquals(writesBefore, jsonSpy.writeCount.get() + packSpy.writeCount.get());
    }

    /**
     * Verifies independent observation of every recipient during fan-out and lexicographic connection-ID
     * failure selection without disclosing any connection identifier.
     */
    @Test
    void observesAllRecipientsAndSelectsLexicographicallyFirstFailure() {
        HubDirectory dir = new HubDirectory("/fanout", FAILURES);
        CompletableFuture<Void> slowAlpha = new CompletableFuture<>();
        CompletableFuture<Void> slowBeta = new CompletableFuture<>();

        RecordingSession c = new RecordingSession("conn-c", Optional.empty(), HubProtocol.JSON,
                _ -> CompletableFuture.failedStage(FAILURES.create(HubFailure.Code.OVERLOADED, "Recipient overloaded.")));
        RecordingSession a = new RecordingSession("conn-a", Optional.empty(), HubProtocol.JSON, _ -> slowAlpha);
        RecordingSession b = new RecordingSession("conn-b", Optional.empty(), HubProtocol.JSON, _ -> slowBeta);

        dir.register(c);
        dir.register(a);
        dir.register(b);

        CompletionStage<Void> aggregate = dir.clients().send(
                new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of()),
                "PingAll",
                List.of());

        // Even though conn-c failed immediately, all three were enqueued and aggregate awaits slow recipients.
        assertEquals(1, a.receivedPayloads.size());
        assertEquals(1, b.receivedPayloads.size());
        assertEquals(1, c.receivedPayloads.size());
        assertFalse(aggregate.toCompletableFuture().isDone());

        slowBeta.complete(null);
        assertFalse(aggregate.toCompletableFuture().isDone());

        slowAlpha.completeExceptionally(FAILURES.create(HubFailure.Code.DISCONNECTED, "Target disconnected."));
        HubFailure chosen = awaitFailure(aggregate);
        assertEquals(HubFailure.Code.DISCONNECTED, chosen.code());
        assertFalse(chosen.getMessage().contains("conn-a"));
        assertFalse(chosen.getMessage().contains("conn-c"));
    }

    /**
     * Verifies monotonic reverse-call ID allocation and cross-connection forged-completion ownership detection.
     */
    @Test
    void tracksReverseCallIdsAndDetectsWrongOwnerCompletions() {
        HubDirectory dir = new HubDirectory("/rpc", FAILURES);
        RecordingSession sessionA = new RecordingSession("conn-A", Optional.empty(), HubProtocol.JSON);
        RecordingSession sessionB = new RecordingSession("conn-B", Optional.empty(), HubProtocol.JSON);
        dir.register(sessionA);
        dir.register(sessionB);

        String id1 = dir.nextServerInvocationId();
        String id2 = dir.nextServerInvocationId();
        assertEquals("s1", id1);
        assertEquals("s2", id2);

        assertTrue(dir.registerPendingReverseCall(id1, sessionA));
        assertFalse(dir.registerPendingReverseCall(id1, sessionB));
        assertEquals(1, dir.snapshot().pendingReverseCalls());

        assertFalse(dir.isReverseCallOwnedByAnother(id1, sessionA));
        assertTrue(dir.isReverseCallOwnedByAnother(id1, sessionB));
        assertFalse(dir.isReverseCallOwnedByAnother("unknown", sessionB));

        // Wrong owner cannot unregister sessionA's reverse call.
        dir.unregisterPendingReverseCall(id1, sessionB);
        assertTrue(dir.isReverseCallOwnedByAnother(id1, sessionB));

        dir.unregisterPendingReverseCall(id1, sessionA);
        assertFalse(dir.isReverseCallOwnedByAnother(id1, sessionB));
        assertEquals(0, dir.snapshot().pendingReverseCalls());
    }

    /**
     * Verifies scoped view retirement, lifecycle reverse-call denial, pre-cancellation, park reservation
     * rejection, shutdown behavior, and synchronous argument validation.
     */
    @Test
    void enforcesScopedViewLifecycleShutdownAndValidation() {
        HubDirectory dir = new HubDirectory("/scoped", FAILURES);
        RecordingSession target = new RecordingSession("target-1", Optional.empty(), HubProtocol.JSON);
        dir.register(target);

        AtomicBoolean retired = new AtomicBoolean(false);
        AtomicBoolean allowReverse = new AtomicBoolean(false);
        HubClients connectingClients = dir.scopedClients(retired::get, allowReverse::get, null);
        HubGroups scopedGroups = dir.scopedGroups(retired::get);

        // During connected(), groups and send work, but reverse invoke fails with NOT_CONNECTED.
        awaitSuccess(scopedGroups.add("target-1", "room"));
        awaitSuccess(connectingClients.send(
                new HubAudience(HubAudience.Kind.CONNECTIONS, Set.of("target-1"), Set.of()),
                "Welcome",
                List.of()));
        assertEquals(1, target.receivedPayloads.size());

        CancellationSource cts = new CancellationSource();
        HubFailure deniedConnecting = awaitFailure(connectingClients.invoke(
                "target-1", "Ask", List.of(), HubCodecs.text(), Duration.ofSeconds(5), cts.token()));
        assertEquals(HubFailure.Code.NOT_CONNECTED, deniedConnecting.code());
        assertEquals(0, target.reverseInvokeCount.get());

        // Once active, pre-cancelled token fails with CANCELLED without touching target.
        allowReverse.set(true);
        cts.cancel();
        HubFailure preCancelled = awaitFailure(connectingClients.invoke(
                "target-1", "Ask", List.of(), HubCodecs.text(), Duration.ofSeconds(5), cts.token()));
        assertEquals(HubFailure.Code.CANCELLED, preCancelled.code());
        assertEquals(0, target.reverseInvokeCount.get());

        // Exhausted park pool rejects reverse invoke with OVERLOADED before touching target.
        HubClients overloadedCaller = dir.scopedClients(
                () -> false,
                () -> true,
                () -> CompletableFuture.completedStage(new HubDirectory.ParkReservation.Rejected(
                        FAILURES.create(HubFailure.Code.OVERLOADED, "Parked call limit reached."))));
        CancellationSource liveToken = new CancellationSource();
        HubFailure parkExhausted = awaitFailure(overloadedCaller.invoke(
                "target-1", "Ask", List.of(), HubCodecs.text(), Duration.ofSeconds(5), liveToken.token()));
        assertEquals(HubFailure.Code.OVERLOADED, parkExhausted.code());
        assertEquals(0, target.reverseInvokeCount.get());

        // Retiring the scoped view fails all operations with DISCONNECTED while validation stays synchronous.
        retired.set(true);
        assertThrows(NullPointerException.class, () -> connectingClients.send(null, "M", List.of()));
        assertThrows(IllegalArgumentException.class, () -> scopedGroups.add("target-1", ""));
        assertEquals(HubFailure.Code.DISCONNECTED, awaitFailure(scopedGroups.add("target-1", "room")).code());
        assertEquals(
                HubFailure.Code.DISCONNECTED,
                awaitFailure(connectingClients.send(
                        new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of()), "M", List.of())).code());

        // Directory shutdown rejects endpoint facades and prevents new registration.
        dir.markShutdown();
        assertFalse(dir.register(new RecordingSession("late", Optional.empty(), HubProtocol.JSON)));
        assertEquals(
                HubFailure.Code.DISCONNECTED,
                awaitFailure(dir.clients().send(
                        new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of()), "M", List.of())).code());
        assertEquals(
                HubFailure.Code.DISCONNECTED,
                awaitFailure(dir.groups().remove("target-1", "room")).code());
    }

    /**
     * Races concurrent group additions, removals, broadcasts, and connection unregistrations to verify
     * zero orphaned memberships or empty buckets remain after teardown.
     *
     * @throws Exception if the executor or latch wait is interrupted
     */
    @Test
    void leavesZeroOrphanMembershipsUnderConcurrentMutationsAndDisconnect() throws Exception {
        HubDirectory dir = new HubDirectory("/race", FAILURES);
        int sessionCount = 32;
        List<RecordingSession> sessions = new ArrayList<>(sessionCount);
        for (int i = 0; i < sessionCount; i++) {
            RecordingSession session = new RecordingSession("c-" + i, Optional.of("u-" + (i % 4)), HubProtocol.JSON);
            sessions.add(session);
            assertTrue(dir.register(session));
        }

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(4);
            AtomicBoolean failed = new AtomicBoolean(false);

            pool.execute(() -> {
                try {
                    start.await();
                    for (int round = 0; round < 50; round++) {
                        for (int i = 0; i < sessionCount; i++) {
                            dir.groups().add("c-" + i, "g-" + (round % 8));
                        }
                    }
                } catch (Throwable t) {
                    failed.set(true);
                } finally {
                    done.countDown();
                }
            });
            pool.execute(() -> {
                try {
                    start.await();
                    for (int round = 0; round < 50; round++) {
                        for (int i = 0; i < sessionCount; i++) {
                            dir.groups().remove("c-" + i, "g-" + (round % 8));
                        }
                    }
                } catch (Throwable t) {
                    failed.set(true);
                } finally {
                    done.countDown();
                }
            });
            pool.execute(() -> {
                try {
                    start.await();
                    for (int round = 0; round < 30; round++) {
                        dir.clients().send(
                                new HubAudience(HubAudience.Kind.GROUPS, Set.of("g-" + (round % 8)), Set.of()),
                                "Tick",
                                List.of());
                    }
                } catch (Throwable t) {
                    failed.set(true);
                } finally {
                    done.countDown();
                }
            });
            pool.execute(() -> {
                try {
                    start.await();
                    for (RecordingSession session : sessions) {
                        dir.unregister(session);
                    }
                } catch (Throwable t) {
                    failed.set(true);
                } finally {
                    done.countDown();
                }
            });

            start.countDown();
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertFalse(failed.get());
            assertEquals(new HubDirectory.Snapshot(0, 0, 0, 0, 0), dir.snapshot());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Awaits normal completion of {@code stage} within a bounded timeout.
     *
     * @param stage stage expected to complete normally
     */
    private static void awaitSuccess(CompletionStage<Void> stage) {
        stage.toCompletableFuture().orTimeout(5, TimeUnit.SECONDS).join();
    }

    /**
     * Awaits exceptional completion of {@code stage} and returns the unwrapped {@link HubFailure}.
     *
     * @param stage stage expected to fail with {@link HubFailure}
     * @return unwrapped {@link HubFailure}
     */
    private static HubFailure awaitFailure(CompletionStage<?> stage) {
        CompletionException ex = assertThrows(
                CompletionException.class,
                () -> stage.toCompletableFuture().orTimeout(5, TimeUnit.SECONDS).join());
        return assertInstanceOf(HubFailure.class, ex.getCause());
    }

    /** Recording {@link RoutedSession} test double capturing delivered payloads and reverse calls. */
    private static final class RecordingSession implements RoutedSession {

        private final String connectionId;
        private final Optional<String> routingUserId;
        private final HubProtocol protocol;
        private final Function<FramedPayload, CompletionStage<Void>> broadcastHandler;
        private final List<FramedPayload> receivedPayloads = new CopyOnWriteArrayList<>();
        private final AtomicInteger reverseInvokeCount = new AtomicInteger();

        /**
         * Creates a recording session double completing broadcasts synchronously.
         *
         * @param connectionId logical connection ID
         * @param routingUserId optional routing user ID
         * @param protocol negotiated wire protocol
         */
        private RecordingSession(String connectionId, Optional<String> routingUserId, HubProtocol protocol) {
            this(connectionId, routingUserId, protocol, _ -> CompletableFuture.completedStage(null));
        }

        /**
         * Creates a recording session double delegating broadcast completion to {@code broadcastHandler}.
         *
         * @param connectionId logical connection ID
         * @param routingUserId optional routing user ID
         * @param protocol negotiated wire protocol
         * @param broadcastHandler custom broadcast completion provider
         */
        private RecordingSession(
                String connectionId,
                Optional<String> routingUserId,
                HubProtocol protocol,
                Function<FramedPayload, CompletionStage<Void>> broadcastHandler) {
            this.connectionId = connectionId;
            this.routingUserId = routingUserId;
            this.protocol = protocol;
            this.broadcastHandler = broadcastHandler;
        }

        /** Returns the test session's logical connection identifier. */
        @Override
        public String connectionId() {
            return connectionId;
        }

        /** Returns the test session's optional routing user identifier. */
        @Override
        public Optional<String> routingUserId() {
            return routingUserId;
        }

        /** Returns the test session's negotiated Hub protocol. */
        @Override
        public HubProtocol protocol() {
            return protocol;
        }

        /** Records {@code payload} and returns the configured broadcast completion stage. */
        @Override
        public CompletionStage<Void> enqueueBroadcast(FramedPayload payload) {
            receivedPayloads.add(payload);
            return broadcastHandler.apply(payload);
        }

        /** Records a reverse invocation attempt and completes with an empty failure for routing tests. */
        @Override
        public <R> CompletionStage<R> invokeClientResult(
                String target,
                List<HubValue> arguments,
                HubCodec<R> resultCodec,
                long timeoutMillis,
                CancellationToken cancellation,
                ReverseCallParkToken parkToken) {
            reverseInvokeCount.incrementAndGet();
            parkToken.onAdmitted();
            return CompletableFuture.failedStage(FAILURES.create(HubFailure.Code.TIMEOUT, "Test stub timeout."));
        }
    }

    /** Spy {@link BodyCodec} counting write invocations to assert per-protocol fan-out caching. */
    private static final class CountingBodyCodec implements BodyCodec {

        private final BodyCodec delegate;
        private final AtomicInteger writeCount = new AtomicInteger();

        /**
         * Wraps {@code delegate} to count outbound writes.
         *
         * @param delegate underlying body codec
         */
        private CountingBodyCodec(BodyCodec delegate) {
            this.delegate = delegate;
        }

        /** Returns the delegate's protocol. */
        @Override
        public HubProtocol protocol() {
            return delegate.protocol();
        }

        /** Delegates body decoding unchanged. */
        @Override
        public BodyReadResult read(ByteBuffer unframedBody) {
            return delegate.read(unframedBody);
        }

        /** Increments write count and delegates body encoding. */
        @Override
        public BodyWriteResult write(WireMessage message, int maxBodyBytes) {
            writeCount.incrementAndGet();
            return delegate.write(message, maxBodyBytes);
        }
    }

    /**
     * Test failure factory obtaining the root-package {@link HubFailure} creator through the public
     * {@link io.github.izuloom.korda.signalr.SignalRServer} bridge without reflection.
     */
    private static final class TestFailureFactory implements FailureFactory {

        private final FailureFactory delegate;

        /** Captures the root-owned {@link FailureFactory} via {@code ServerBackendBridge}. */
        private TestFailureFactory() {
            FailureFactory[] holder = new FailureFactory[1];
            io.github.izuloom.korda.signalr.HubEndpoint ep =
                    io.github.izuloom.korda.signalr.HubEndpoint.builder(
                                    "/init",
                                    new io.github.izuloom.korda.signalr.HubAccess() {
                                        /** Allows connections for test initialization. */
                                        @Override
                                        public boolean allowConnection(
                                                String path, io.github.izuloom.korda.signalr.HubIdentity id) {
                                            return true;
                                        }

                                        /** Allows invocations for test initialization. */
                                        @Override
                                        public boolean allowInvocation(
                                                io.github.izuloom.korda.signalr.HubCall call, String target) {
                                            return true;
                                        }
                                    })
                            .build();
            var scheduler = Executors.newSingleThreadScheduledExecutor();
            try {
                io.github.izuloom.korda.signalr.internal.binding.ServerBackendBridge.withFactory(
                        (catalog, options, appExec, sched, factory) -> {
                            holder[0] = factory;
                            return new io.github.izuloom.korda.signalr.internal.runtime.session.ServerAssembly(
                                    catalog, options, appExec, sched, factory);
                        },
                        () -> io.github.izuloom.korda.signalr.SignalRServer.create(
                                List.of(ep),
                                io.github.izuloom.korda.signalr.ServerOptions.defaults(),
                                Runnable::run,
                                scheduler));
            } finally {
                scheduler.shutdownNow();
            }
            this.delegate = holder[0];
        }

        /** Delegates failure creation to the captured root factory. */
        @Override
        public HubFailure create(HubFailure.Code code, String safeSummary) {
            return delegate.create(code, safeSummary);
        }
    }
}
