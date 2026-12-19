package io.github.izuloom.korda.signalr.internal.transport;

import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.allowAllAccess;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.authIdentity;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.await;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.createEngine;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.endpoint;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.extractJsonString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.DeterministicScheduler;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.ManualClock;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.RecordingSessionFactory;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.ScriptedEntropy;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.ScriptedExchange;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Verifies HTTP-01 (negotiation versions, transport availability, stateful flag, collision retries, rollback),
 * HTTP-02 (every failure row, path affinity, expiry, owner checks, empty id, simultaneous SSE+WS), and HTTP-07
 * (pre-allocation admission denial and secret redaction).
 */
final class NegotiationAndRoutingTest {

    /**
     * Verifies HTTP-01 negotiation version parsing across absent, 0, 1, 2 (clamped), whitespace-padded, negative,
     * blank, non-integer, and int32 overflow inputs with exact JSON bodies, headers, and zero allocation on errors.
     *
     * @param versionParam query value or {@code <absent>}
     * @param expectError {@code true} if an error JSON payload is expected
     * @param expectedVersionOrError expected integer version string or exact error text
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "<absent>|false|0",
        "0|false|0",
        "1|false|1",
        "2|false|1",
        " 1 |false|1",
        "-1|true|The client requested version '-1', but the server does not support this version.",
        "-42|true|The client requested version '-42', but the server does not support this version.",
        "''|true|The client requested a non-integer protocol version.",
        "abc|true|The client requested a non-integer protocol version.",
        "2147483648|true|The client requested a non-integer protocol version.",
        "-2147483649|true|The client requested a non-integer protocol version."
    })
    void http01NegotiateVersionMatrixAndZeroErrorAllocations(
            String versionParam, boolean expectError, String expectedVersionOrError) {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/chat", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        Map<String, List<String>> query = "<absent>".equals(versionParam)
                ? Map.of()
                : Map.of("negotiateversion", List.of(versionParam));
        TransportRequest req = new TransportRequest(
                "POST", "HTTP/1.1", "/chat/negotiate", query, Map.of(), true, false, HubIdentity.anonymous());
        ScriptedExchange ex = new ScriptedExchange(req);
        await(engine.handle(ex));

        assertEquals(200, ex.status());
        assertEquals("application/json", ex.headers().get("Content-Type"));
        assertEquals("no-store", ex.headers().get("Cache-Control"));
        assertEquals(
                Integer.toString(ex.bodyBytes().length),
                ex.headers().get("Content-Length"));
        assertFalse(ex.bodyUtf8().contains("\u001e"));

        if (expectError) {
            assertEquals("{\"error\":\"" + expectedVersionOrError + "\"}", ex.bodyUtf8());
            assertEquals(0, entropy.callCount(), "No entropy allocated on negotiate error");
            assertEquals(0, engine.snapshot().permitsInUse());
            assertEquals(0, engine.snapshot().activeReservations());
        } else {
            int expectedVersion = Integer.parseInt(expectedVersionOrError);
            assertEquals(expectedVersion, TransportTestSupport.extractJsonInt(ex.bodyUtf8(), "negotiateVersion"));
            String connId = extractJsonString(ex.bodyUtf8(), "connectionId");
            String connToken = extractJsonString(ex.bodyUtf8(), "connectionToken");
            assertNotNull(connId);
            assertEquals(22, connId.length());
            if (expectedVersion == 0) {
                assertNull(connToken);
            } else {
                assertNotNull(connToken);
                assertEquals(22, connToken.length());
                assertNotEquals(connId, connToken);
            }
            assertTrue(ex.bodyUtf8().contains(
                    "\"availableTransports\":[{\"transport\":\"WebSockets\",\"transferFormats\":[\"Text\",\"Binary\"]},"
                            + "{\"transport\":\"ServerSentEvents\",\"transferFormats\":[\"Text\"]},"
                            + "{\"transport\":\"LongPolling\",\"transferFormats\":[\"Text\",\"Binary\"]}]"));
            assertEquals(1, engine.snapshot().permitsInUse());
            assertEquals(1, engine.snapshot().activeReservations());
        }

        await(engine.shutdown());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().scheduledTimers());
    }

    /**
     * Verifies HTTP-01 WS availability omission, {@code useStatefulReconnect} gating (v1 + server opt-in + WS
     * available + trimmed case-insensitive true), colliding entropy retries, and reservation rollback on failed write.
     */
    @Test
    void http01TransportAvailabilityStatefulFlagCollisionsAndRollback() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor epEnabled = endpoint("/stateful", allowAllAccess(), true, false, false);
        EndpointDescriptor epDisabled = endpoint("/plain", allowAllAccess(), false, false, false);
        TransportEngine engine = createEngine(List.of(epEnabled, epDisabled), factory, clock, scheduler, entropy);

        // 1. WS unavailable omits WebSockets and omits useStatefulReconnect even on v1 + opt-in
        ScriptedExchange noWs = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/stateful/negotiate",
                Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("true")),
                Map.of(),
                false,
                false,
                HubIdentity.anonymous()));
        await(engine.handle(noWs));
        assertFalse(noWs.bodyUtf8().contains("WebSockets"));
        assertFalse(noWs.bodyUtf8().contains("useStatefulReconnect"));
        assertTrue(noWs.bodyUtf8().contains(
                "\"availableTransports\":[{\"transport\":\"ServerSentEvents\",\"transferFormats\":[\"Text\"]},"
                        + "{\"transport\":\"LongPolling\",\"transferFormats\":[\"Text\",\"Binary\"]}]"));

        // 2. v0 with useStatefulReconnect=true omits flag
        ScriptedExchange v0Req = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/stateful/negotiate",
                Map.of("negotiateversion", List.of("0"), "usestatefulreconnect", List.of("true")),
                Map.of(),
                true,
                false,
                HubIdentity.anonymous()));
        await(engine.handle(v0Req));
        assertFalse(v0Req.bodyUtf8().contains("useStatefulReconnect"));

        // 3. Server opt-in disabled omits flag; invalid boolean omits flag
        ScriptedExchange disabledReq = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/plain/negotiate",
                Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("true")),
                Map.of(),
                true,
                false,
                HubIdentity.anonymous()));
        await(engine.handle(disabledReq));
        assertFalse(disabledReq.bodyUtf8().contains("useStatefulReconnect"));

        ScriptedExchange invalidBool = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/stateful/negotiate",
                Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("yes")),
                Map.of(),
                true,
                false,
                HubIdentity.anonymous()));
        await(engine.handle(invalidBool));
        assertFalse(invalidBool.bodyUtf8().contains("useStatefulReconnect"));

        // 4. Trimmed case-insensitive "  TrUe  " + v1 + WS available + opt-in emits useStatefulReconnect:true
        // Inject colliding entropy: same bytes twice for connectionId == connectionToken, then distinct bytes!
        byte[] dupBytes = new byte[16];
        dupBytes[0] = 7;
        byte[] distinctBytes = new byte[16];
        distinctBytes[0] = 8;
        entropy.enqueue(dupBytes);
        entropy.enqueue(dupBytes); // collides with connectionId -> must retry!
        entropy.enqueue(distinctBytes);

        ScriptedExchange validStateful = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/stateful/negotiate",
                Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("  TrUe  ")),
                Map.of(),
                true,
                false,
                HubIdentity.anonymous()));
        await(engine.handle(validStateful));
        assertTrue(validStateful.bodyUtf8().contains("\"useStatefulReconnect\":true"));
        String cid = extractJsonString(validStateful.bodyUtf8(), "connectionId");
        String tok = extractJsonString(validStateful.bodyUtf8(), "connectionToken");
        assertNotEquals(cid, tok);

        // 5. Failed negotiate write rolls back unclaimed reservation immediately
        int permitsBefore = engine.snapshot().permitsInUse();
        ScriptedExchange failedWrite = new ScriptedExchange(new TransportRequest(
                        "POST",
                        "HTTP/1.1",
                        "/stateful/negotiate",
                        Map.of("negotiateversion", List.of("1")),
                        Map.of(),
                        true,
                        false,
                        HubIdentity.anonymous()))
                .failWritesWith(new IOException("broken pipe"));
        await(engine.handle(failedWrite));
        assertEquals(permitsBefore, engine.snapshot().permitsInUse());
        assertEquals(1, failedWrite.abortCalls());

        // 6. Reservation expires after 15s without calling SessionFactory.open
        clock.advanceMillis(14_999);
        scheduler.runDueTasks();
        assertEquals(permitsBefore, engine.snapshot().permitsInUse());
        clock.advanceMillis(1);
        scheduler.runDueTasks();
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().activeReservations());
        assertEquals(0, factory.sessions().size());
    }

    /**
     * Verifies HTTP-02 and HTTP-07 error rows: simultaneous SSE+WS, unsupported WS transport, empty WS id, v1 public
     * ID lookup failure, cross-path affinity, expired credentials, denied/throwing {@link HubAccess}, changed owner
     * without disrupting live reader, transport switching, and redaction.
     */
    @Test
    void http02AndHttp07ErrorRowsAdmissionAffinityAndRedaction() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();

        AtomicBoolean denyAccess = new AtomicBoolean(false);
        AtomicBoolean throwAccess = new AtomicBoolean(false);
        HubAccess guardedAccess = new HubAccess() {
            /**
             * Evaluates test-controlled connection access policy.
             *
             * @param path endpoint path
             * @param identity caller identity
             * @return {@code true} when permitted
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                if (throwAccess.get()) {
                    throw new IllegalStateException("policy boom");
                }
                return !denyAccess.get();
            }

            /**
             * Allows invocations in this routing test.
             *
             * @param call hub call
             * @param target canonical target name
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }
        };

        EndpointDescriptor chat = endpoint("/chat", guardedAccess, false, false, false);
        EndpointDescriptor other = endpoint("/other", guardedAccess, false, false, false);
        TransportEngine engine = createEngine(List.of(chat, other), factory, clock, scheduler, entropy);

        HubIdentity userA = authIdentity("alice", "t1", "u-alice", Map.of("role", List.of("member")),
                clock.utcNow().plusSeconds(600));
        HubIdentity userB = authIdentity("bob", "t1", "u-bob", Map.of("role", List.of("member")),
                clock.utcNow().plusSeconds(600));
        HubIdentity wrongTenant = authIdentity("alice", "t2", "u-alice", Map.of("role", List.of("member")),
                clock.utcNow().plusSeconds(600));
        HubIdentity expiredA = authIdentity("alice", "t1", "u-alice", Map.of(), clock.utcNow());

        // Expired credential -> 401 BEFORE allocation (zero entropy calls)
        ScriptedExchange expiredNeg = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/chat/negotiate", Map.of(), Map.of(), true, false, expiredA));
        await(engine.handle(expiredNeg));
        assertEquals(401, expiredNeg.status());
        assertEquals("", expiredNeg.bodyUtf8());
        assertEquals(0, entropy.callCount());

        // Denied allowConnection -> 403 BEFORE allocation
        denyAccess.set(true);
        ScriptedExchange deniedNeg = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/chat/negotiate", Map.of(), Map.of(), true, false, userA));
        await(engine.handle(deniedNeg));
        assertEquals(403, deniedNeg.status());
        assertEquals("", deniedNeg.bodyUtf8());
        assertEquals(0, entropy.callCount());

        // Throwing allowConnection fails closed with 403 BEFORE allocation
        denyAccess.set(false);
        throwAccess.set(true);
        ScriptedExchange thrownNeg = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/chat/negotiate", Map.of(), Map.of(), true, false, userA));
        await(engine.handle(thrownNeg));
        assertEquals(403, thrownNeg.status());
        assertEquals(0, entropy.callCount());
        throwAccess.set(false);

        // Simultaneous SSE Accept + WS upgrade -> 400 empty synchronously on caller thread
        Thread caller = Thread.currentThread();
        ScriptedExchange ambiguous = new ScriptedExchange(new TransportRequest(
                "GET",
                "HTTP/1.1",
                "/chat",
                Map.of(),
                Map.of("accept", List.of("text/event-stream")),
                true,
                true,
                userA));
        await(engine.handle(ambiguous));
        assertEquals(400, ambiguous.status());
        assertEquals("", ambiguous.bodyUtf8());
        assertEquals(caller, ambiguous.decisionThread());
        assertEquals(0, ambiguous.upgradeCalls());

        // WS upgrade when webSocketAvailable == false -> 404 transport not supported
        ScriptedExchange wsUnavailable = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of(), Map.of(), false, true, userA));
        await(engine.handle(wsUnavailable));
        assertEquals(404, wsUnavailable.status());
        assertEquals("WebSockets transport not supported by this end point type", wsUnavailable.bodyUtf8());

        // Explicitly empty id="" on WS upgrade -> 400 Connection ID required (no direct WS created!)
        ScriptedExchange emptyWsId = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of("")), Map.of(), true, true, userA));
        await(engine.handle(emptyWsId));
        assertEquals(400, emptyWsId.status());
        assertEquals("Connection ID required", emptyWsId.bodyUtf8());
        assertEquals(0, engine.snapshot().permitsInUse());

        // Negotiate v1 on /chat as userA
        ScriptedExchange neg = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/chat/negotiate",
                Map.of("negotiateversion", List.of("1")),
                Map.of(),
                true,
                false,
                userA));
        await(engine.handle(neg));
        String publicId = extractJsonString(neg.bodyUtf8(), "connectionId");
        String privateToken = extractJsonString(neg.bodyUtf8(), "connectionToken");

        // Redaction check: engine toString must not contain tokens, IDs, or claims
        assertFalse(engine.toString().contains(publicId));
        assertFalse(engine.toString().contains(privateToken));
        assertFalse(engine.toString().contains("alice"));

        // Lookup by v1 public connectionId -> 404 (with LP no-cache headers on LP GET!)
        ScriptedExchange byPublicId = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(publicId)), Map.of(), true, false, userA));
        await(engine.handle(byPublicId));
        assertEquals(404, byPublicId.status());
        assertEquals("No Connection with that ID", byPublicId.bodyUtf8());
        assertEquals("no-cache, no-store", byPublicId.headers().get("Cache-Control"));
        assertEquals("no-cache", byPublicId.headers().get("Pragma"));
        assertEquals("Thu, 01 Jan 1970 00:00:00 GMT", byPublicId.headers().get("Expires"));

        // Wildcard Accept: */* and text/* and text/event-stream;q=0 do NOT select SSE (treated as LP!)
        ScriptedExchange wildcardAccept = new ScriptedExchange(new TransportRequest(
                "GET",
                "HTTP/1.1",
                "/chat",
                Map.of("id", List.of("unknown-id")),
                Map.of("accept", List.of("text/*, */*, text/event-stream;q=0")),
                true,
                false,
                userA));
        await(engine.handle(wildcardAccept));
        assertEquals(404, wildcardAccept.status());
        assertEquals("no-cache, no-store", wildcardAccept.headers().get("Cache-Control"));

        // Cross-endpoint lookup on /other -> 404
        ScriptedExchange wrongPath = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/other", Map.of("id", List.of(privateToken)), Map.of(), true, false, userA));
        await(engine.handle(wrongPath));
        assertEquals(404, wrongPath.status());
        assertEquals("No Connection with that ID", wrongPath.bodyUtf8());

        // POST before attach (while RESERVED) -> 409 empty
        ScriptedExchange postBeforeAttach = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/chat", Map.of("id", List.of(privateToken)), Map.of(), true, false, userA));
        await(engine.handle(postBeforeAttach));
        assertEquals(409, postBeforeAttach.status());
        assertEquals("", postBeforeAttach.bodyUtf8());

        // DELETE while RESERVED -> 400 non-LP
        ScriptedExchange deleteReserved = new ScriptedExchange(new TransportRequest(
                "DELETE", "HTTP/1.1", "/chat", Map.of("id", List.of(privateToken)), Map.of(), true, false, userA));
        await(engine.handle(deleteReserved));
        assertEquals(400, deleteReserved.status());
        assertEquals("Cannot terminate this connection using the DELETE endpoint.", deleteReserved.bodyUtf8());

        // Wrong owner (userB and wrongTenant) cannot attach or disturb reservation -> 403
        ScriptedExchange foreignAttach = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(privateToken)), Map.of(), true, true, userB));
        await(engine.handle(foreignAttach));
        assertEquals(403, foreignAttach.status());
        assertEquals("The user associated with this connection changed.", foreignAttach.bodyUtf8());

        ScriptedExchange foreignTenant = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(privateToken)), Map.of(), true, true, wrongTenant));
        await(engine.handle(foreignTenant));
        assertEquals(403, foreignTenant.status());
        assertEquals("The user associated with this connection changed.", foreignTenant.bodyUtf8());

        // Attach legitimately via WebSockets as userA
        ScriptedExchange wsAttach = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(privateToken)), Map.of(), true, true, userA));
        CompletableFuture<Void> wsStage = engine.handle(wsAttach).toCompletableFuture();
        assertEquals(1, wsAttach.upgradeCalls());
        assertEquals(1, factory.sessions().size());

        // Changing bound transport (WS -> LP and WS -> SSE) -> 400 Cannot change transports mid-connection
        ScriptedExchange switchToLp = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(privateToken)), Map.of(), true, false, userA));
        await(engine.handle(switchToLp));
        assertEquals(400, switchToLp.status());
        assertEquals("Cannot change transports mid-connection", switchToLp.bodyUtf8());
        assertEquals("no-cache, no-store", switchToLp.headers().get("Cache-Control"));

        ScriptedExchange switchToSse = new ScriptedExchange(new TransportRequest(
                "GET",
                "HTTP/1.1",
                "/chat",
                Map.of("id", List.of(privateToken)),
                Map.of("accept", List.of("text/event-stream")),
                true,
                false,
                userA));
        await(engine.handle(switchToSse));
        assertEquals(400, switchToSse.status());
        assertEquals("Cannot change transports mid-connection", switchToSse.bodyUtf8());

        // POST to WS -> 405
        ScriptedExchange postToWs = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/chat", Map.of("id", List.of(privateToken)), Map.of(), true, false, userA));
        await(engine.handle(postToWs));
        assertEquals(405, postToWs.status());
        assertEquals("POST requests are not allowed for WebSocket connections.", postToWs.bodyUtf8());

        // DELETE on WS -> 400
        ScriptedExchange deleteWs = new ScriptedExchange(new TransportRequest(
                "DELETE", "HTTP/1.1", "/chat", Map.of("id", List.of(privateToken)), Map.of(), true, false, userA));
        await(engine.handle(deleteWs));
        assertEquals(400, deleteWs.status());
        assertEquals("Cannot terminate this connection using the DELETE endpoint.", deleteWs.bodyUtf8());

        // Duplicate WS on non-stateful endpoint -> 409 empty; original socket remains undisturbed
        ScriptedExchange dupWs = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(privateToken)), Map.of(), true, true, userA));
        await(engine.handle(dupWs));
        assertEquals(409, dupWs.status());
        assertEquals("", dupWs.bodyUtf8());
        assertFalse(wsStage.isDone());

        // Verify UTF-8 byte-accurate Content-Length on error responses
        assertEquals(
                Integer.toString("POST requests are not allowed for WebSocket connections."
                        .getBytes(StandardCharsets.UTF_8).length),
                postToWs.headers().get("Content-Length"));

        await(engine.shutdown());
        assertTrue(wsStage.isDone());
        assertEquals(0, engine.snapshot().permitsInUse());
    }
}
