package io.github.izuloom.korda.signalr.internal.transport;

import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.allowAllAccess;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.authIdentity;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.await;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.createEngine;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.endpoint;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.extractJsonInt;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.extractJsonString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.DeterministicScheduler;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.ManualClock;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.RecordingSession;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.RecordingSessionFactory;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.ScriptedEntropy;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.ScriptedExchange;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies HTTP-08 (explicit & implicit authentication refresh, all JSON error codes, barrier races, TTL clamping,
 * UTC expiration at detach), HTTP-10 (watermarks, scheduler rejection, upgrade cancellation, shutdown), and SR-C06
 * item 1 (deterministic 1,024 x 4 = 4,096 capacity ceiling).
 */
final class AuthRefreshAndCapacityTest {

    /**
     * Verifies HTTP-08 refresh error codes, explicit denial keeping connection alive, implicit denial terminating
     * connection, identical implicit bypass, same-expiry changed claims invoking {@code allowRefresh}, TTL calculation
     * (finite, sub-second, clamped max-int, unbounded), policy barrier race where stale denial is ignored, and UTC
     * {@code closeOnAuthenticationExpiration} firing while detached and cancelling on newer revision.
     *
     * @throws Exception if concurrent barrier threads fail
     */
    @Test
    void http08AuthenticationRefreshCodesRacesTtlAndUtcExpiration() throws Exception {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();

        AtomicInteger allowRefreshCalls = new AtomicInteger(0);
        AtomicBoolean allowNextRefresh = new AtomicBoolean(true);
        CountDownLatch slowRefreshEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowRefresh = new CountDownLatch(1);

        HubAccess refreshPolicy = new HubAccess() {
            /**
             * Allows authenticated connections.
             *
             * @param path endpoint path
             * @param identity caller identity
             * @return {@code true} if authenticated
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return identity.authenticated();
            }

            /**
             * Allows invocations.
             *
             * @param call hub call
             * @param target target name
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }

            /**
             * Implements controllable refresh policy with an optional barrier triggered by the {@code "slow"} claim.
             *
             * @param path endpoint path
             * @param previous previous identity
             * @param proposed proposed identity
             * @return {@code true} to allow refresh
             */
            @Override
            public boolean allowRefresh(String path, HubIdentity previous, HubIdentity proposed) {
                allowRefreshCalls.incrementAndGet();
                if (proposed.claims().getOrDefault("mode", List.of()).contains("slow-deny")) {
                    slowRefreshEntered.countDown();
                    try {
                        releaseSlowRefresh.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return false;
                }
                return allowNextRefresh.get();
            }
        };

        EndpointDescriptor refreshEp = endpoint("/auth", refreshPolicy, true, true, true);
        EndpointDescriptor plainEp = endpoint("/noauth", allowAllAccess(), false, false, false);
        TransportEngine engine = createEngine(List.of(refreshEp, plainEp), factory, clock, scheduler, entropy);

        Instant t0 = clock.utcNow();
        HubIdentity alice1 = authIdentity("alice", "t1", "u-alice", Map.of("role", List.of("v1")), t0.plusSeconds(60));
        HubIdentity aliceSubSecond =
                authIdentity("alice", "t1", "u-alice", Map.of("role", List.of("v1")), t0.plusMillis(500));
        HubIdentity aliceMaxInt = authIdentity(
                "alice", "t1", "u-alice", Map.of("role", List.of("v2")), t0.plusSeconds((long) Integer.MAX_VALUE + 500));
        HubIdentity aliceUnbounded = authIdentity("alice", "t1", "u-alice", Map.of("role", List.of("v3")), null);
        HubIdentity bob = authIdentity("bob", "t1", "u-bob", Map.of(), t0.plusSeconds(600));

        // 1. All negative refresh codes + plain 405
        ScriptedExchange disabledPost = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/noauth/refresh", Map.of(), Map.of(), true, false, HubIdentity.anonymous()));
        await(engine.handle(disabledPost));
        assertEquals(404, disabledPost.status());
        assertEquals("{\"error\":\"refresh_disabled\"}", disabledPost.bodyUtf8());

        ScriptedExchange enabledGet = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/auth/refresh", Map.of(), Map.of(), true, false, alice1));
        await(engine.handle(enabledGet));
        assertEquals(405, enabledGet.status());
        assertEquals("", enabledGet.bodyUtf8());

        ScriptedExchange missingId = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/auth/refresh", Map.of(), Map.of(), true, false, alice1));
        await(engine.handle(missingId));
        assertEquals(400, missingId.status());
        assertEquals("{\"error\":\"missing_connection_token\"}", missingId.bodyUtf8());

        ScriptedExchange unknownId = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/auth/refresh", Map.of("id", List.of("nope")), Map.of(), true, false, alice1));
        await(engine.handle(unknownId));
        assertEquals(404, unknownId.status());
        assertEquals("{\"error\":\"connection_not_found\"}", unknownId.bodyUtf8());

        // v0 connection -> unsupported_negotiate_version
        ScriptedExchange negV0 = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/auth/negotiate",
                Map.of("negotiateversion", List.of("0")),
                Map.of(),
                true,
                false,
                aliceSubSecond));
        await(engine.handle(negV0));
        assertEquals(0, extractJsonInt(negV0.bodyUtf8(), "tokenLifetimeSeconds"), "Sub-second positive TTL yields 0");
        String v0Id = extractJsonString(negV0.bodyUtf8(), "connectionId");
        ScriptedExchange refreshV0 = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/auth/refresh", Map.of("id", List.of(v0Id)), Map.of(), true, false, alice1));
        await(engine.handle(refreshV0));
        assertEquals(400, refreshV0.status());
        assertEquals("{\"error\":\"unsupported_negotiate_version\"}", refreshV0.bodyUtf8());

        // 2. Negotiate v1 with finite TTL (60s), attach LP
        ScriptedExchange negV1 = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/auth/negotiate",
                Map.of("negotiateversion", List.of("1")),
                Map.of(),
                true,
                false,
                alice1));
        await(engine.handle(negV1));
        assertEquals(60, extractJsonInt(negV1.bodyUtf8(), "tokenLifetimeSeconds"));
        String tok = extractJsonString(negV1.bodyUtf8(), "connectionToken");
        await(engine.handle(new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/auth", Map.of("id", List.of(tok)), Map.of(), true, false, alice1))));
        RecordingSession session = factory.last();

        // Wrong owner on explicit refresh -> 403 user_changed (connection stays alive!)
        ScriptedExchange wrongUserRefresh = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/auth/refresh", Map.of("id", List.of(tok)), Map.of(), true, false, bob));
        await(engine.handle(wrongUserRefresh));
        assertEquals(403, wrongUserRefresh.status());
        assertEquals("{\"error\":\"user_changed\"}", wrongUserRefresh.bodyUtf8());
        assertTrue(session.endCauses().isEmpty());

        // Explicit policy denial -> 403 permission_change_rejected, connection stays ALIVE!
        allowNextRefresh.set(false);
        ScriptedExchange deniedExplicit = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/auth/refresh", Map.of("id", List.of(tok)), Map.of(), true, false, aliceMaxInt));
        await(engine.handle(deniedExplicit));
        assertEquals(403, deniedExplicit.status());
        assertEquals("{\"error\":\"permission_change_rejected\"}", deniedExplicit.bodyUtf8());
        assertTrue(session.endCauses().isEmpty());
        allowNextRefresh.set(true);

        // Identical implicit LP poll bypasses allowRefresh completely!
        int callsBefore = allowRefreshCalls.get();
        ScriptedExchange identicalPoll = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/auth", Map.of("id", List.of(tok)), Map.of(), true, false, alice1));
        CompletableFuture<Void> identicalStage = engine.handle(identicalPoll).toCompletableFuture();
        assertEquals(callsBefore, allowRefreshCalls.get(), "Identical implicit refresh must bypass allowRefresh");
        identicalPoll.triggerDisconnect();
        assertTrue(identicalStage.isDone());

        // Same expiration with CHANGED claims invokes allowRefresh!
        HubIdentity aliceSameExpNewClaims = authIdentity(
                "alice", "t1", "u-alice", Map.of("role", List.of("v1-updated")), t0.plusSeconds(60));
        ScriptedExchange changedClaimsPoll = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/auth", Map.of("id", List.of(tok)), Map.of(), true, false, aliceSameExpNewClaims));
        CompletableFuture<Void> changedStage = engine.handle(changedClaimsPoll).toCompletableFuture();
        assertEquals(callsBefore + 1, allowRefreshCalls.get());
        assertEquals(1, session.refreshes().size());
        assertEquals(aliceSameExpNewClaims, session.refreshes().get(0).identity());
        changedClaimsPoll.triggerDisconnect();
        assertTrue(changedStage.isDone());

        // 3. Policy barrier race: slow explicit refresh enters allowRefresh (will deny), newer max-int refresh wins!
        HubIdentity aliceSlowDeny = authIdentity(
                "alice", "t1", "u-alice", Map.of("mode", List.of("slow-deny")), t0.plusSeconds(120));
        ExecutorService racePool = Executors.newSingleThreadExecutor();
        try {
            ScriptedExchange slowRefreshEx = new ScriptedExchange(new TransportRequest(
                    "POST", "HTTP/1.1", "/auth/refresh", Map.of("id", List.of(tok)), Map.of(), true, false, aliceSlowDeny));
            CompletableFuture<Void> slowFuture = CompletableFuture.runAsync(
                    () -> await(engine.handle(slowRefreshEx)), racePool);
            assertTrue(slowRefreshEntered.await(5, TimeUnit.SECONDS));

            // Newer refresh with oversized TTL commits while slowRefresh is paused at barrier
            ScriptedExchange fastRefreshEx = new ScriptedExchange(new TransportRequest(
                    "POST", "HTTP/1.1", "/auth/refresh", Map.of("id", List.of(tok)), Map.of(), true, false, aliceMaxInt));
            await(engine.handle(fastRefreshEx));
            assertEquals(200, fastRefreshEx.status());
            assertEquals(Integer.MAX_VALUE, extractJsonInt(fastRefreshEx.bodyUtf8(), "tokenLifetimeSeconds"));

            // Release slowRefresh which returns false -> stale denial MUST be ignored!
            releaseSlowRefresh.countDown();
            slowFuture.get(5, TimeUnit.SECONDS);
            assertEquals(200, slowRefreshEx.status(), "Superseded stale denial must have no effect");
            assertEquals(120, extractJsonInt(slowRefreshEx.bodyUtf8(), "tokenLifetimeSeconds"));
            assertTrue(session.endCauses().isEmpty());
            assertEquals(aliceMaxInt, session.refreshes().getLast().identity());
        } finally {
            racePool.shutdownNow();
        }

        // Unbounded expiry omits tokenLifetimeSeconds -> "{}"
        ScriptedExchange unboundedRefresh = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/auth/refresh", Map.of("id", List.of(tok)), Map.of(), true, false, aliceUnbounded));
        await(engine.handle(unboundedRefresh));
        assertEquals(200, unboundedRefresh.status());
        assertEquals("{}", unboundedRefresh.bodyUtf8());
        assertNull(extractJsonInt(unboundedRefresh.bodyUtf8(), "tokenLifetimeSeconds"));

        // Implicit LP denial returns 403 JSON permission_change_rejected AND terminates connection immediately!
        allowNextRefresh.set(false);
        HubIdentity aliceRevoked = authIdentity("alice", "t1", "u-alice", Map.of("role", List.of("revoked")), null);
        ScriptedExchange deniedImplicit = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/auth", Map.of("id", List.of(tok)), Map.of(), true, false, aliceRevoked));
        await(engine.handle(deniedImplicit));
        assertEquals(403, deniedImplicit.status());
        assertEquals("application/json", deniedImplicit.headers().get("Content-Type"));
        assertEquals("{\"error\":\"permission_change_rejected\"}", deniedImplicit.bodyUtf8());
        assertEquals(List.of(TransportEndCause.UNAUTHORIZED), session.endCauses());
        assertEquals(0, engine.snapshot().drainingPolls(), "Revocation must NOT arm LP drain");
        allowNextRefresh.set(true);

        // 4. closeOnAuthenticationExpiration fires on UTC clock even while WS is DETACHED, cancelled by refresh!
        HubIdentity expSoon = authIdentity("alice", "t1", "u-alice", Map.of(), clock.utcNow().plusSeconds(5));
        HubIdentity expLater = authIdentity("alice", "t1", "u-alice", Map.of(), clock.utcNow().plusSeconds(12));
        ScriptedExchange negWs = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/auth/negotiate",
                Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("true")),
                Map.of(),
                true,
                false,
                expSoon));
        await(engine.handle(negWs));
        String wsTok = extractJsonString(negWs.bodyUtf8(), "connectionToken");
        ScriptedExchange ws = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/auth", Map.of("id", List.of(wsTok)), Map.of(), true, true, expSoon));
        engine.handle(ws);
        RecordingSession wsSession = factory.last();
        wsSession.callbacks.onHandshakeAccepted(1L, "json", 2, Format.TEXT, true);

        // Refresh to expLater (+12s) -> cancels old +5s timer!
        await(engine.handle(new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/auth/refresh", Map.of("id", List.of(wsTok)), Map.of(), true, false, expLater))));

        // Detach WS (15s detached grace timer > 12s UTC expiry!)
        ws.socketListener().onError(new IOException("drop"));
        assertEquals(1, engine.snapshot().detachedConnections());

        // Advance both clocks by 5s (old expiry) -> still alive because revision superseded old timer!
        clock.advanceBothMillis(5_000);
        scheduler.runDueTasks();
        assertTrue(wsSession.endCauses().isEmpty());
        assertEquals(1, engine.snapshot().detachedConnections());

        // Advance both clocks by 7s (total 12s < 15s detach!) -> UTC expiry terminates detached connection!
        clock.advanceBothMillis(7_000);
        scheduler.runDueTasks();
        assertEquals(List.of(TransportEndCause.UNAUTHORIZED), wsSession.endCauses());
        assertEquals(0, engine.snapshot().detachedConnections());
        assertEquals(0, engine.snapshot().attachedConnections());

        // Advance remaining 3s so the earlier unused v0 reservation from step 1 expires at 15s
        clock.advanceBothMillis(3_000);
        scheduler.runDueTasks();
        assertEquals(0, engine.snapshot().permitsInUse());

        // 5. Implicit WS replacement refresh: accepted updates session on open; denied returns 403 JSON & terminates!
        HubIdentity wsId1 = authIdentity("alice", "t1", "u-alice", Map.of("role", List.of("r1")), clock.utcNow().plusSeconds(60));
        HubIdentity wsId2 = authIdentity("alice", "t1", "u-alice", Map.of("role", List.of("r2")), clock.utcNow().plusSeconds(120));
        HubIdentity wsId3 = authIdentity("alice", "t1", "u-alice", Map.of("role", List.of("r3")), clock.utcNow().plusSeconds(180));
        ScriptedExchange negWs2 = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/auth/negotiate",
                Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("true")),
                Map.of(),
                true,
                false,
                wsId1));
        await(engine.handle(negWs2));
        String wsTok2 = extractJsonString(negWs2.bodyUtf8(), "connectionToken");
        ScriptedExchange wsOpen = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/auth", Map.of("id", List.of(wsTok2)), Map.of(), true, true, wsId1));
        engine.handle(wsOpen);
        RecordingSession wsSession2 = factory.last();
        wsSession2.callbacks.onHandshakeAccepted(1L, "json", 2, Format.TEXT, true);
        wsOpen.socketListener().onError(new IOException("drop"));

        // Implicit accepted replacement refresh
        ScriptedExchange wsRepOk = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/auth", Map.of("id", List.of(wsTok2)), Map.of(), true, true, wsId2));
        engine.handle(wsRepOk);
        assertEquals(1, wsRepOk.upgradeCalls());
        assertEquals(1, wsSession2.refreshes().size());
        assertEquals(wsId2, wsSession2.refreshes().get(0).identity());

        // Implicit denied replacement refresh -> synchronous 403 JSON permission_change_rejected + UNAUTHORIZED end
        wsRepOk.socketListener().onError(new IOException("drop again"));
        allowNextRefresh.set(false);
        Thread caller = Thread.currentThread();
        ScriptedExchange wsRepDenied = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/auth", Map.of("id", List.of(wsTok2)), Map.of(), true, true, wsId3));
        await(engine.handle(wsRepDenied));
        assertEquals(403, wsRepDenied.status());
        assertSame(caller, wsRepDenied.decisionThread());
        assertEquals(0, wsRepDenied.upgradeCalls());
        assertEquals("{\"error\":\"permission_change_rejected\"}", wsRepDenied.bodyUtf8());
        assertEquals(List.of(TransportEndCause.UNAUTHORIZED), wsSession2.endCauses());
        assertEquals(0, engine.snapshot().permitsInUse());
        allowNextRefresh.set(true);

        await(engine.shutdown());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().scheduledTimers());
    }

    /**
     * Verifies SR-C06 item 1 deterministic 4,096 capacity ceiling: 1,024 unused reservations + 1,024 live sessions +
     * 1,024 detached WS sessions + 1,024 draining LP polls = 4,096 permits; 503 before token allocation on both
     * negotiate and direct WS; permit reuse on stateful WS replacement; retire 1 -> admit 1 -> reject next; expire
     * all slots + inject stale timers -> single permit release per owner and zero baseline snapshot.
     */
    @Test
    void srC06Item1DeterministicCapacity4096PermitsReplacementAndZeroLeak() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/cap", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        HubIdentity user = authIdentity("load", "t1", "u-load", Map.of(), null);
        FramedPayload closeFrame = FramedPayload.copyOf("{\"type\":7}\u001e".getBytes(StandardCharsets.UTF_8));

        List<RecordingSession> liveSessions = new ArrayList<>(1_024);
        List<String> detachedTokens = new ArrayList<>(1_024);

        // 1. 1,024 unused reservations
        for (int i = 0; i < 1_024; i++) {
            ScriptedExchange neg = new ScriptedExchange(new TransportRequest(
                    "POST",
                    "HTTP/1.1",
                    "/cap/negotiate",
                    Map.of("negotiateversion", List.of("1")),
                    Map.of(),
                    true,
                    false,
                    user));
            await(engine.handle(neg));
            assertEquals(200, neg.status());
        }

        // 2. 1,024 live WebSocket sessions
        for (int i = 0; i < 1_024; i++) {
            ScriptedExchange ws = new ScriptedExchange(new TransportRequest(
                    "GET", "HTTP/1.1", "/cap", Map.of(), Map.of(), true, true, user));
            engine.handle(ws);
            liveSessions.add(factory.last());
        }

        // 3. 1,024 detached stateful WebSocket sessions
        for (int i = 0; i < 1_024; i++) {
            ScriptedExchange neg = new ScriptedExchange(new TransportRequest(
                    "POST",
                    "HTTP/1.1",
                    "/cap/negotiate",
                    Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("true")),
                    Map.of(),
                    true,
                    false,
                    user));
            await(engine.handle(neg));
            String tok = extractJsonString(neg.bodyUtf8(), "connectionToken");
            detachedTokens.add(tok);
            ScriptedExchange ws = new ScriptedExchange(new TransportRequest(
                    "GET", "HTTP/1.1", "/cap", Map.of("id", List.of(tok)), Map.of(), true, true, user));
            engine.handle(ws);
            RecordingSession s = factory.last();
            s.callbacks.onHandshakeAccepted(1L, "json", 2, Format.TEXT, true);
            ws.socketListener().onError(new IOException("detach"));
        }

        // 4. 1,024 draining LP polls
        for (int i = 0; i < 1_024; i++) {
            ScriptedExchange neg = new ScriptedExchange(new TransportRequest(
                    "POST",
                    "HTTP/1.1",
                    "/cap/negotiate",
                    Map.of("negotiateversion", List.of("1")),
                    Map.of(),
                    true,
                    false,
                    user));
            await(engine.handle(neg));
            String tok = extractJsonString(neg.bodyUtf8(), "connectionToken");
            await(engine.handle(new ScriptedExchange(new TransportRequest(
                    "GET", "HTTP/1.1", "/cap", Map.of("id", List.of(tok)), Map.of(), true, false, user))));
            RecordingSession s = factory.last();
            await(s.callbacks.onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, true)));
            s.callbacks.onSessionClosed();
        }

        TransportSnapshot full = engine.snapshot();
        assertEquals(1_024, full.activeReservations());
        assertEquals(1_024, full.attachedConnections());
        assertEquals(1_024, full.detachedConnections());
        assertEquals(1_024, full.drainingPolls());
        assertEquals(4_096, full.permitsInUse());

        // Saturation: new negotiate AND direct WS each get empty 503 BEFORE entropy/token allocation!
        int entropyBefore = entropy.callCount();
        ScriptedExchange neg503 = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/cap/negotiate", Map.of(), Map.of(), true, false, user));
        await(engine.handle(neg503));
        assertEquals(503, neg503.status());
        assertEquals("", neg503.bodyUtf8());

        ScriptedExchange direct503 = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/cap", Map.of(), Map.of(), true, true, user));
        await(engine.handle(direct503));
        assertEquals(503, direct503.status());
        assertEquals("", direct503.bodyUtf8());
        assertEquals(entropyBefore, entropy.callCount(), "503 must precede token allocation");

        // Replacement of a detached WS reuses its existing permit even at 4,096!
        String reusedTok = detachedTokens.get(0);
        ScriptedExchange replacement = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/cap", Map.of("id", List.of(reusedTok)), Map.of(), true, true, user));
        CompletableFuture<Void> repStage = engine.handle(replacement).toCompletableFuture();
        assertEquals(1, replacement.upgradeCalls());
        assertEquals(4_096, engine.snapshot().permitsInUse());
        assertEquals(1_025, engine.snapshot().attachedConnections());
        assertEquals(1_023, engine.snapshot().detachedConnections());

        // Retire 1 live session -> admit exactly 1 newcomer -> reject the next with 503!
        RecordingSession retired = liveSessions.removeLast();
        await(retired.callbacks.onSessionClosing(new TerminalHandoff.SilentClose(true)));
        retired.callbacks.onSessionClosed();
        assertEquals(4_095, engine.snapshot().permitsInUse());

        ScriptedExchange newcomer = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/cap/negotiate", Map.of(), Map.of(), true, false, user));
        await(engine.handle(newcomer));
        assertEquals(200, newcomer.status());
        assertEquals(4_096, engine.snapshot().permitsInUse());

        ScriptedExchange overAgain = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/cap/negotiate", Map.of(), Map.of(), true, false, user));
        await(engine.handle(overAgain));
        assertEquals(503, overAgain.status());

        // Advance 15 seconds -> expires all 1,025 unused reservations, 1,023 detached WS, and 1,024 draining LP!
        // The replaced WS (now attached) must NOT be expired by its stale detach timer!
        clock.advanceMillis(15_000);
        scheduler.runDueTasks();
        assertFalse(repStage.isDone(), "Stale detach timer must not expire replaced WS");
        TransportSnapshot afterExpiry = engine.snapshot();
        assertEquals(0, afterExpiry.activeReservations());
        assertEquals(0, afterExpiry.detachedConnections());
        assertEquals(0, afterExpiry.drainingPolls());
        assertEquals(1_024, afterExpiry.attachedConnections());
        assertEquals(1_024, afterExpiry.permitsInUse());

        // Close all surviving live sessions + the replaced WS explicitly
        for (RecordingSession s : liveSessions) {
            await(s.callbacks.onSessionClosing(new TerminalHandoff.SilentClose(true)));
            s.callbacks.onSessionClosed();
        }
        replacement.socketListener().onClose(1000, "");
        assertTrue(repStage.isDone());

        TransportSnapshot baseline = engine.snapshot();
        assertEquals(0, baseline.activeReservations());
        assertEquals(0, baseline.attachedConnections());
        assertEquals(0, baseline.detachedConnections());
        assertEquals(0, baseline.drainingPolls());
        assertEquals(0, baseline.permitsInUse());
        assertEquals(0, baseline.activeBodyReaders());
        assertEquals(0L, baseline.queuedOutboundBytes());
        assertEquals(0, baseline.scheduledTimers());
    }

    /**
     * Verifies HTTP-10 outbound backpressure watermarks (65,536 pause / 32,768 resume) across WS, SSE, and LP,
     * cancellation during pending upgrade, scheduler rejection resilience, and idempotent shutdown + post-shutdown
     * {@link HubFailure.Code#DISCONNECTED}.
     */
    @Test
    void http10WatermarksUpgradeCancellationSchedulerRejectionAndShutdown() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/flow", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        // 1. Outbound 65,536 pause / 32,768 resume watermarks on WebSockets
        ScriptedExchange ws = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/flow", Map.of(), Map.of(), true, true, HubIdentity.anonymous()));
        ws.socketWriter().setDelaySends(true);
        engine.handle(ws);
        RecordingSession wsSession = factory.last();
        TransportOutput out = wsSession.writer();

        out.send(Format.TEXT, FramedPayload.copyOf(new byte[33_000]));
        assertFalse(out.isPaused());
        assertEquals(33_000, out.bufferedBytes());

        out.send(Format.TEXT, FramedPayload.copyOf(new byte[33_000])); // total 66,000 >= 65,536 -> paused!
        assertTrue(out.isPaused());
        assertEquals(66_000, out.bufferedBytes());
        assertEquals(66_000L, engine.snapshot().queuedOutboundBytes());

        AtomicInteger writableNotifications = new AtomicInteger(0);
        out.onWritable(writableNotifications::incrementAndGet);
        assertEquals(0, writableNotifications.get());

        // Finish first 33,000 -> remaining 33,000 > 32,768 -> STILL paused!
        assertTrue(ws.socketWriter().completeNextSend());
        assertTrue(out.isPaused());
        assertEquals(0, writableNotifications.get());

        // Finish second 33,000 -> remaining 0 <= 32,768 -> RESUMED and listener notified!
        assertTrue(ws.socketWriter().completeNextSend());
        assertFalse(out.isPaused());
        assertEquals(1, writableNotifications.get());
        assertEquals(0L, engine.snapshot().queuedOutboundBytes());

        // 1b. Outbound 65,536 pause / 32,768 resume watermarks on Long Polling (including in-flight write accounting!)
        ScriptedExchange negLp = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/flow/negotiate",
                Map.of("negotiateversion", List.of("1")),
                Map.of(),
                true,
                false,
                HubIdentity.anonymous()));
        await(engine.handle(negLp));
        String lpTok = extractJsonString(negLp.bodyUtf8(), "connectionToken");
        await(engine.handle(new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/flow", Map.of("id", List.of(lpTok)), Map.of(), true, false, HubIdentity.anonymous()))));
        RecordingSession lpSession = factory.last();
        TransportOutput lpOut = lpSession.writer();
        await(lpOut.send(Format.TEXT, FramedPayload.copyOf(new byte[33_000])));
        assertFalse(lpOut.isPaused());
        await(lpOut.send(Format.TEXT, FramedPayload.copyOf(new byte[33_000])));
        assertTrue(lpOut.isPaused());
        assertEquals(66_000, lpOut.bufferedBytes());
        AtomicInteger lpWritable = new AtomicInteger(0);
        lpOut.onWritable(lpWritable::incrementAndGet);

        ScriptedExchange lpDrain = new ScriptedExchange(new TransportRequest(
                        "GET", "HTTP/1.1", "/flow", Map.of("id", List.of(lpTok)), Map.of(), true, false, HubIdentity.anonymous()))
                .withDelayWrites(true);
        CompletableFuture<Void> lpDrainStage = engine.handle(lpDrain).toCompletableFuture();
        // While LP write is in-flight, 66,000 bytes remain charged and paused!
        assertTrue(lpOut.isPaused());
        assertEquals(66_000, lpOut.bufferedBytes());
        assertEquals(0, lpWritable.get());
        assertTrue(lpDrain.completeNextWrite());
        await(lpDrainStage);
        assertFalse(lpOut.isPaused());
        assertEquals(0, lpOut.bufferedBytes());
        assertEquals(1, lpWritable.get());

        // 1c. Outbound 65,536 pause / 32,768 resume watermarks on SSE
        ScriptedExchange negSse = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/flow/negotiate",
                Map.of("negotiateversion", List.of("1")),
                Map.of(),
                true,
                false,
                HubIdentity.anonymous()));
        await(engine.handle(negSse));
        String sseTok = extractJsonString(negSse.bodyUtf8(), "connectionToken");
        ScriptedExchange sseEx = new ScriptedExchange(new TransportRequest(
                        "GET",
                        "HTTP/1.1",
                        "/flow",
                        Map.of("id", List.of(sseTok)),
                        Map.of("accept", List.of("text/event-stream")),
                        true,
                        false,
                        HubIdentity.anonymous()))
                .withDelayWrites(true);
        engine.handle(sseEx);
        RecordingSession sseSession = factory.last();
        TransportOutput sseOut = sseSession.writer();
        sseOut.send(Format.TEXT, FramedPayload.copyOf(new byte[33_000]));
        assertFalse(sseOut.isPaused());
        sseOut.send(Format.TEXT, FramedPayload.copyOf(new byte[33_000]));
        assertTrue(sseOut.isPaused());
        AtomicInteger sseWritable = new AtomicInteger(0);
        sseOut.onWritable(sseWritable::incrementAndGet);
        assertTrue(sseEx.completeNextWrite()); // opening comment
        assertTrue(sseEx.completeNextWrite()); // first 33,000 -> 33,000 > 32,768 still paused
        assertTrue(sseOut.isPaused());
        assertEquals(0, sseWritable.get());
        assertTrue(sseEx.completeNextWrite()); // second 33,000 -> 0 <= 32,768 resumed!
        assertFalse(sseOut.isPaused());
        assertEquals(1, sseWritable.get());

        // 2. Cancellation during pending WS upgrade releases permit cleanly with zero session creation
        int sessionsBefore = factory.sessions().size();
        ScriptedExchange cancelWs = new ScriptedExchange(new TransportRequest(
                        "GET", "HTTP/1.1", "/flow", Map.of(), Map.of(), true, true, HubIdentity.anonymous()))
                .withDelayWsUpgrade(true);
        CompletableFuture<Void> cancelStage = engine.handle(cancelWs).toCompletableFuture();
        cancelWs.triggerDisconnect();
        await(cancelStage);
        assertEquals(sessionsBefore, factory.sessions().size());

        // 3. Scheduler rejection on reservation timer fails cleanly without leaking permit or timer
        int permitsBeforeReject = engine.snapshot().permitsInUse();
        scheduler.setRejectSubmissions(true);
        ScriptedExchange rejectedNeg = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/flow/negotiate", Map.of(), Map.of(), true, false, HubIdentity.anonymous()));
        await(engine.handle(rejectedNeg));
        assertEquals(500, rejectedNeg.status());
        assertEquals("", rejectedNeg.bodyUtf8());
        assertEquals(permitsBeforeReject, engine.snapshot().permitsInUse(),
                "Rejected reservation timer must roll back without leaking permit");
        scheduler.setRejectSubmissions(false);

        // 4. Idempotent shutdown returns same stage, cleans up all live slots, and rejects new handles with DISCONNECTED
        CompletionStage<Void> s1 = engine.shutdown();
        CompletionStage<Void> s2 = engine.shutdown();
        assertSame(s1, s2);
        await(s1);
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().scheduledTimers());
        assertEquals(0L, engine.snapshot().queuedOutboundBytes());

        ScriptedExchange afterShutdown = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/flow/negotiate", Map.of(), Map.of(), true, false, HubIdentity.anonymous()));
        CompletableFuture<Void> rejected = engine.handle(afterShutdown).toCompletableFuture();
        assertTrue(rejected.isCompletedExceptionally());
        Throwable failure = rejected.handle((v, e) -> e).join();
        if (failure instanceof CompletionException ce) {
            failure = ce.getCause();
        }
        HubFailure hubFailure = assertInstanceOf(HubFailure.class, failure);
        assertEquals(HubFailure.Code.DISCONNECTED, hubFailure.code());
    }
}
