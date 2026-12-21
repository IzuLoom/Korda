package io.github.izuloom.korda.signalr.internal.transport;

import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.allowAllAccess;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.authIdentity;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.await;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.createEngine;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.endpoint;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.extractJsonString;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.DeterministicScheduler;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.ManualClock;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.RecordingSession;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.RecordingSessionFactory;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.ScriptedEntropy;
import io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.ScriptedExchange;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.spi.BodyTooLargeException;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies HTTP-05 (Long Polling activation, data claim, 90s timeout, overlap before/after claim, 3rd poll 409,
 * peer abort, DELETE 202/204/404), HTTP-06 (FIFO POST queue of 16, 503 overflow, 65,536/65,537 cap, 10s active
 * read timeout with cancelRead race & late completion), and HTTP-11 (single final LP response drain).
 */
final class LongPollingAndUploadTest {

    /**
     * Verifies HTTP-05 Long Polling lifecycle: immediate empty 200 octet-stream, queued binary batch, 90-second empty
     * timeout, overlapping poll before and after data claim, 3rd concurrent poll 409, peer abort, and DELETE.
     */
    @Test
    void http05LongPollingActivationTimeoutReplacementAbortAndDelete() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/lp", allowAllAccess(), false, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        String tok = negotiate(engine, "/lp", 1, HubIdentity.anonymous());

        // 1. Initial activation flushes empty 200 application/octet-stream Content-Length: 0 immediately
        ScriptedExchange poll0 = lpGet("/lp", tok, HubIdentity.anonymous());
        await(engine.handle(poll0));
        assertEquals(200, poll0.status());
        assertEquals("application/octet-stream", poll0.headers().get("Content-Type"));
        assertEquals("0", poll0.headers().get("Content-Length"));
        assertLpNoCache(poll0);
        assertEquals(List.of(true), poll0.flushFlags());

        RecordingSession session = factory.last();
        assertEquals(TransportKind.LONG_POLLING, session.transportKind);

        // 2. Enqueue handshake reply + message BEFORE next poll arrives -> send settles immediately (no waiting!)
        byte[] f1 = "{}\u001e".getBytes(StandardCharsets.UTF_8);
        byte[] f2 = "{\"type\":6}\u001e".getBytes(StandardCharsets.UTF_8);
        await(session.writer().send(Format.TEXT, FramedPayload.copyOf(f1)));
        await(session.writer().send(Format.TEXT, FramedPayload.copyOf(f2)));

        // Next poll claims both frames coalesced in order with exact Content-Length
        ScriptedExchange poll1 = lpGet("/lp", tok, HubIdentity.anonymous());
        await(engine.handle(poll1));
        assertEquals(200, poll1.status());
        assertEquals("application/octet-stream", poll1.headers().get("Content-Type"));
        assertEquals(Integer.toString(f1.length + f2.length), poll1.headers().get("Content-Length"));
        assertEquals("{}\u001e{\"type\":6}\u001e", poll1.bodyUtf8());
        assertLpNoCache(poll1);

        // 3. 90-second empty poll timeout (89,999ms alive -> 90,000ms returns 200 text/plain Content-Length: 0)
        ScriptedExchange pollTimeout = lpGet("/lp", tok, HubIdentity.anonymous());
        CompletableFuture<Void> timeoutStage = engine.handle(pollTimeout).toCompletableFuture();
        clock.advanceMillis(89_999);
        scheduler.runDueTasks();
        assertFalse(timeoutStage.isDone());
        clock.advanceMillis(1);
        scheduler.runDueTasks();
        assertTrue(timeoutStage.isDone());
        assertEquals(200, pollTimeout.status());
        assertEquals("text/plain", pollTimeout.headers().get("Content-Type"));
        assertEquals("0", pollTimeout.headers().get("Content-Length"));
        assertLpNoCache(pollTimeout);
        assertEquals(1, engine.snapshot().attachedConnections(), "Connection stays alive after 90s empty poll");

        // 4. Overlapping poll BEFORE data claim: old poll gets 204 (NO Content-Length!), new poll takes over
        ScriptedExchange waitingOld = lpGet("/lp", tok, HubIdentity.anonymous());
        CompletableFuture<Void> oldStage = engine.handle(waitingOld).toCompletableFuture();
        ScriptedExchange replacingNew = lpGet("/lp", tok, HubIdentity.anonymous());
        CompletableFuture<Void> newStage = engine.handle(replacingNew).toCompletableFuture();

        assertTrue(oldStage.isDone());
        assertEquals(204, waitingOld.status());
        assertFalse(waitingOld.headers().containsKey("Content-Length"), "204 MUST NOT include Content-Length");
        assertLpNoCache(waitingOld);
        assertFalse(newStage.isDone());

        // Peer abort of empty poll completes stage with no HTTP response
        replacingNew.triggerDisconnect();
        assertTrue(newStage.isDone());
        assertEquals(-1, replacingNew.status());

        // 5. Overlapping poll AFTER data claim: old poll finishes 200 data write, 2nd queues, 3rd gets 409!
        ScriptedExchange writingPoll = lpGet("/lp", tok, HubIdentity.anonymous()).withDelayWrites(true);
        CompletableFuture<Void> writingStage = engine.handle(writingPoll).toCompletableFuture();
        await(session.writer().send(Format.TEXT, FramedPayload.copyOf("A\u001e".getBytes(StandardCharsets.UTF_8))));
        assertEquals(200, writingPoll.status());
        assertFalse(writingStage.isDone());

        ScriptedExchange queuedSucc = lpGet("/lp", tok, HubIdentity.anonymous());
        CompletableFuture<Void> succStage = engine.handle(queuedSucc).toCompletableFuture();
        assertFalse(succStage.isDone());

        ScriptedExchange thirdPoll = lpGet("/lp", tok, HubIdentity.anonymous());
        await(engine.handle(thirdPoll));
        assertEquals(409, thirdPoll.status());
        assertLpNoCache(thirdPoll);

        // Complete writingPoll -> queuedSucc is promoted and receives next message without duplicate "A"
        assertTrue(writingPoll.completeNextWrite());
        assertTrue(writingStage.isDone());
        assertEquals("A\u001e", writingPoll.bodyUtf8());

        await(session.writer().send(Format.TEXT, FramedPayload.copyOf("B\u001e".getBytes(StandardCharsets.UTF_8))));
        assertTrue(succStage.isDone());
        assertEquals(200, queuedSucc.status());
        assertEquals("B\u001e", queuedSucc.bodyUtf8());

        // 6. Active empty poll + DELETE -> DELETE gets 202 empty text/plain, poll gets 204 (no Content-Length)
        ScriptedExchange finalEmptyPoll = lpGet("/lp", tok, HubIdentity.anonymous());
        CompletableFuture<Void> finalEmptyStage = engine.handle(finalEmptyPoll).toCompletableFuture();
        ScriptedExchange del = new ScriptedExchange(new TransportRequest(
                "DELETE", "HTTP/1.1", "/lp", Map.of("id", List.of(tok)), Map.of(), true, false, HubIdentity.anonymous()));
        await(engine.handle(del));
        assertEquals(202, del.status());
        assertEquals("text/plain", del.headers().get("Content-Type"));
        assertEquals("", del.bodyUtf8());
        assertTrue(finalEmptyStage.isDone());
        assertEquals(204, finalEmptyPoll.status());
        assertFalse(finalEmptyPoll.headers().containsKey("Content-Length"));

        // Repeated DELETE after removal -> 404
        ScriptedExchange delRepeat = new ScriptedExchange(new TransportRequest(
                "DELETE", "HTTP/1.1", "/lp", Map.of("id", List.of(tok)), Map.of(), true, false, HubIdentity.anonymous()));
        await(engine.handle(delRepeat));
        assertEquals(404, delRepeat.status());
        assertEquals("No Connection with that ID", delRepeat.bodyUtf8());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().queuedOutboundBytes());
        assertEquals(0, engine.snapshot().scheduledTimers());
    }

    /**
     * Verifies HTTP-06 FIFO POST serialization, 16-entry unread queue + 503 overflow, 65,536 vs 65,537 byte cap,
     * empty upload handling, body read error (400), and the API-04 / HTTP-06 10-second active read timeout +
     * synchronous {@code cancelRead()} race on both SSE and LP.
     */
    @Test
    void http06FifoPostQueueSizeCapAndLateReadTimeoutRaceOnSseAndLp() {
        runHttp06LateReadAndQueueTrial(TransportKind.SERVER_SENT_EVENTS);
        runHttp06LateReadAndQueueTrial(TransportKind.LONG_POLLING);
    }

    /**
     * Executes the complete HTTP-06 POST upload queue, size cap, and late-read timeout race against either SSE or LP.
     *
     * @param transportKind {@link TransportKind#SERVER_SENT_EVENTS} or {@link TransportKind#LONG_POLLING}
     */
    private void runHttp06LateReadAndQueueTrial(TransportKind transportKind) {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/lab", allowAllAccess(), false, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        HubIdentity alice = authIdentity("alice", "t1", "u-alice", Map.of(), clock.utcNow().plusSeconds(3600));
        String tok = negotiate(engine, "/lab", 1, alice);

        if (transportKind == TransportKind.SERVER_SENT_EVENTS) {
            ScriptedExchange sse = new ScriptedExchange(new TransportRequest(
                    "GET",
                    "HTTP/1.1",
                    "/lab",
                    Map.of("id", List.of(tok)),
                    Map.of("accept", List.of("text/event-stream")),
                    true,
                    false,
                    alice));
            engine.handle(sse);
        } else {
            await(engine.handle(lpGet("/lab", tok, alice)));
        }
        RecordingSession session = factory.last();

        // 1. Exact size boundaries: empty (0), 65,536 accepted; 65,537 and BodyTooLargeException -> 413 with 0 admitted
        ScriptedExchange emptyPost = postUpload("/lab", tok, alice).withBodyBytes(new byte[0]);
        await(engine.handle(emptyPost));
        assertEquals(200, emptyPost.status());
        assertEquals(0, session.received().size(), "Empty POST must not fabricate a receive call");

        byte[] maxOk = new byte[65_536];
        maxOk[0] = 'X';
        maxOk[65_535] = 'Y';
        ScriptedExchange exactCap = postUpload("/lab", tok, alice).withBodyBytes(maxOk);
        await(engine.handle(exactCap));
        assertEquals(200, exactCap.status());
        assertEquals(65_536, exactCap.readLimitObserved());
        assertEquals(1, session.received().size());
        assertArrayEquals(maxOk, session.received().get(0).bytes());

        CompletableFuture<ByteBuffer> tooLargeFuture = new CompletableFuture<>();
        tooLargeFuture.completeExceptionally(new BodyTooLargeException());
        ScriptedExchange tooLargeEx = postUpload("/lab", tok, alice).withPendingBody(tooLargeFuture);
        await(engine.handle(tooLargeEx));
        assertEquals(413, tooLargeEx.status());
        assertEquals("", tooLargeEx.bodyUtf8());
        assertEquals(1, session.received().size());

        ScriptedExchange overCapBuffer = postUpload("/lab", tok, alice).withBodyBytes(new byte[65_537]);
        await(engine.handle(overCapBuffer));
        assertEquals(413, overCapBuffer.status());
        assertEquals(1, session.received().size());

        // I/O error -> 400, zero bytes admitted
        CompletableFuture<ByteBuffer> ioErr = new CompletableFuture<>();
        ioErr.completeExceptionally(new IOException("truncated body"));
        ScriptedExchange badIo = postUpload("/lab", tok, alice).withPendingBody(ioErr);
        await(engine.handle(badIo));
        assertEquals(400, badIo.status());
        assertEquals(1, session.received().size());

        // 2. HTTP-06 / API-04 Late-Read Timeout Trial:
        // Stall active POST, queue 16 unread POSTs, verify 18th gets 503.
        // Configure cancelRead() to synchronously complete the stale body future with "LATE_BYTES"!
        CompletableFuture<ByteBuffer> stalledBody = new CompletableFuture<>();
        ScriptedExchange stalledPost = postUpload("/lab", tok, alice)
                .withPendingBody(stalledBody)
                .withOnCancelReadHook(() -> stalledBody.complete(
                        ByteBuffer.wrap("LATE_BYTES".getBytes(StandardCharsets.UTF_8)).asReadOnlyBuffer()));
        CompletableFuture<Void> stalledStage = engine.handle(stalledPost).toCompletableFuture();
        assertEquals(1, engine.snapshot().activeBodyReaders());

        List<ScriptedExchange> queuedPosts = new ArrayList<>();
        List<CompletableFuture<Void>> queuedStages = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            ScriptedExchange q = postUpload("/lab", tok, alice).withBody("P" + i + ";");
            queuedPosts.add(q);
            queuedStages.add(engine.handle(q).toCompletableFuture());
        }
        // 17th queued (18th total) overflows -> 503 empty
        ScriptedExchange overflowPost = postUpload("/lab", tok, alice).withBody("OVERFLOW");
        await(engine.handle(overflowPost));
        assertEquals(503, overflowPost.status());
        assertEquals("", overflowPost.bodyUtf8());

        // At 9,999 ms -> no timeout, no cancelRead, queued posts still waiting
        clock.advanceMillis(9_999);
        scheduler.runDueTasks();
        assertFalse(stalledStage.isDone());
        assertEquals(0, stalledPost.cancelReadCalls());
        assertFalse(queuedStages.get(0).isDone());

        // At 10,000 ms -> timeout claims 408 BEFORE cancelRead(), late bytes NEVER delivered, all 16 queued run FIFO!
        clock.advanceMillis(1);
        scheduler.runDueTasks();
        assertTrue(stalledStage.isDone());
        assertEquals(1, stalledPost.cancelReadCalls());
        assertEquals(408, stalledPost.status());
        assertEquals("", stalledPost.bodyUtf8());
        assertEquals(0, engine.snapshot().activeBodyReaders());

        StringBuilder expectedFifo = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            assertTrue(queuedStages.get(i).isDone());
            assertEquals(200, queuedPosts.get(i).status());
            expectedFifo.append("P").append(i).append(';');
        }
        assertFalse(session.receivedUtf8().contains("LATE_BYTES"), "Late read bytes must NEVER be admitted");
        assertTrue(session.receivedUtf8().endsWith(expectedFifo.toString()), "Queued POSTs must deliver in FIFO order");

        // Fresh POST after timeout succeeds cleanly
        ScriptedExchange fresh = postUpload("/lab", tok, alice).withBody("FRESH");
        await(engine.handle(fresh));
        assertEquals(200, fresh.status());
        assertTrue(session.receivedUtf8().endsWith("FRESH"));

        await(engine.shutdown());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().activeBodyReaders());
        assertEquals(0, engine.snapshot().scheduledTimers());
    }

    /**
     * Verifies HTTP-11 single final LP response across every required variant: bad handshake with no pending GET,
     * queued success + terminal Close, waiting empty poll priority, reserved reader behind earlier write (409 while
     * reserved, 404 after claim), foreign owner/expired/denied rejection, aborted winner with no retry, anonymous v0
     * vs v1 rules, 15-second unclaimed expiry, and no drain after live DELETE/revocation/shutdown.
     */
    @Test
    void http11SingleFinalLongPollResponseAllVariants() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();

        AtomicBoolean allowAnon = new AtomicBoolean(true);
        AtomicInteger refreshCalls = new AtomicInteger(0);
        HubAccess access = new HubAccess() {
            /**
             * Evaluates connection policy for authenticated and anonymous endpoints.
             *
             * @param path endpoint path
             * @param identity verified caller identity
             * @return {@code true} if allowed
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return identity.authenticated() || allowAnon.get();
            }

            /**
             * Allows invocations.
             *
             * @param call hub call
             * @param target canonical target name
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }

            /**
             * Counts any unexpected refresh invocations during drain.
             *
             * @param path endpoint path
             * @param previous previous identity
             * @param proposed proposed identity
             * @return {@code true}
             */
            @Override
            public boolean allowRefresh(String path, HubIdentity previous, HubIdentity proposed) {
                refreshCalls.incrementAndGet();
                return true;
            }
        };

        EndpointDescriptor authEp = endpoint("/auth", access, false, true, false);
        EndpointDescriptor anonEp = endpoint("/anon", access, false, false, false);
        TransportEngine engine = createEngine(List.of(authEp, anonEp), factory, clock, scheduler, entropy);

        HubIdentity alice = authIdentity("alice", "t1", "u-alice", Map.of(), clock.utcNow().plusSeconds(3600));
        HubIdentity bob = authIdentity("bob", "t1", "u-bob", Map.of(), clock.utcNow().plusSeconds(3600));
        HubIdentity aliceExpired = authIdentity("alice", "t1", "u-alice", Map.of(), clock.utcNow());

        // Variant 1: No pending GET -> HandshakeError seals error alone, retires POST/DELETE/refresh, serves 1 GET
        String tok1 = negotiate(engine, "/auth", 1, alice);
        await(engine.handle(lpGet("/auth", tok1, alice)));
        RecordingSession s1 = factory.last();
        // Enqueue extraneous frame that MUST be discarded on HandshakeError
        await(s1.writer().send(Format.TEXT, FramedPayload.copyOf("IGNORED".getBytes(StandardCharsets.UTF_8))));
        byte[] hsErr = "{\"error\":\"Unsupported version 3\"}\u001e".getBytes(StandardCharsets.UTF_8);
        await(s1.callbacks.onSessionClosing(new TerminalHandoff.HandshakeError(FramedPayload.copyOf(hsErr))));
        s1.callbacks.onSessionClosed();

        assertEquals(1, engine.snapshot().drainingPolls());
        assertEquals(1, engine.snapshot().permitsInUse());
        assertEquals(hsErr.length, engine.snapshot().queuedOutboundBytes());

        // POST, DELETE, refresh, SSE all see removed connection (404)
        ScriptedExchange postDuringDrain = postUpload("/auth", tok1, alice).withBody("x");
        await(engine.handle(postDuringDrain));
        assertEquals(404, postDuringDrain.status());

        ScriptedExchange delDuringDrain = new ScriptedExchange(new TransportRequest(
                "DELETE", "HTTP/1.1", "/auth", Map.of("id", List.of(tok1)), Map.of(), true, false, alice));
        await(engine.handle(delDuringDrain));
        assertEquals(404, delDuringDrain.status());

        ScriptedExchange refreshDuringDrain = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/auth/refresh", Map.of("id", List.of(tok1)), Map.of(), true, false, alice));
        await(engine.handle(refreshDuringDrain));
        assertEquals(404, refreshDuringDrain.status());
        assertEquals("{\"error\":\"connection_not_found\"}", refreshDuringDrain.bodyUtf8());

        // Foreign owner (403) and expired creds (401) and wrong path (404) cannot claim or prolong drain
        ScriptedExchange bobGet = lpGet("/auth", tok1, bob);
        await(engine.handle(bobGet));
        assertEquals(403, bobGet.status());
        assertEquals("The user associated with this connection changed.", bobGet.bodyUtf8());

        ScriptedExchange expGet = lpGet("/auth", tok1, aliceExpired);
        await(engine.handle(expGet));
        assertEquals(401, expGet.status());

        ScriptedExchange wrongEpGet = lpGet("/anon", tok1, alice);
        await(engine.handle(wrongEpGet));
        assertEquals(404, wrongEpGet.status());

        // Authorized GET at 14,999 ms claims the sealed error batch once (no refresh callback invoked!)
        clock.advanceMillis(14_999);
        scheduler.runDueTasks();
        ScriptedExchange winner1 = lpGet("/auth", tok1, alice);
        await(engine.handle(winner1));
        assertEquals(200, winner1.status());
        assertEquals("application/octet-stream", winner1.headers().get("Content-Type"));
        assertEquals(Integer.toString(hsErr.length), winner1.headers().get("Content-Length"));
        assertArrayEquals(hsErr, winner1.bodyBytes());
        assertEquals(0, refreshCalls.get(), "Never run credential renewal during drain");

        // Second GET after claim gets 404; permit & bytes released
        ScriptedExchange afterClaim = lpGet("/auth", tok1, alice);
        await(engine.handle(afterClaim));
        assertEquals(404, afterClaim.status());
        assertEquals(0, engine.snapshot().drainingPolls());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().queuedOutboundBytes());

        // Variant 2: Queued handshake success + ServerClose + earlier write in progress + reserved reader (409 while reserved)
        String tok2 = negotiate(engine, "/auth", 1, alice);
        await(engine.handle(lpGet("/auth", tok2, alice)));
        RecordingSession s2 = factory.last();
        ScriptedExchange earlierPoll = lpGet("/auth", tok2, alice).withDelayWrites(true);
        CompletableFuture<Void> earlierStage = engine.handle(earlierPoll).toCompletableFuture();
        await(s2.writer().send(Format.TEXT, FramedPayload.copyOf("EARLIER\u001e".getBytes(StandardCharsets.UTF_8))));
        assertEquals(200, earlierPoll.status());

        // Now queue "{}\u001e" then seal with Close frame while earlierPoll is still writing!
        await(s2.writer().send(Format.TEXT, FramedPayload.copyOf("{}\u001e".getBytes(StandardCharsets.UTF_8))));
        FramedPayload closeFrame = FramedPayload.copyOf("{\"type\":7}\u001e".getBytes(StandardCharsets.UTF_8));
        await(s2.callbacks.onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, true)));
        s2.callbacks.onSessionClosed();
        assertEquals(1, engine.snapshot().drainingPolls());

        // First new GET reserves behind earlierPoll; competing GET while reserved gets 409!
        ScriptedExchange reservedReader = lpGet("/auth", tok2, alice);
        CompletableFuture<Void> reservedStage = engine.handle(reservedReader).toCompletableFuture();
        assertFalse(reservedStage.isDone());

        ScriptedExchange competingGet = lpGet("/auth", tok2, alice);
        await(engine.handle(competingGet));
        assertEquals(409, competingGet.status());

        // Finish earlierPoll -> reservedReader receives queued "{}\u001e" + Close in order, then 404!
        assertTrue(earlierPoll.completeNextWrite());
        assertTrue(earlierStage.isDone());
        assertTrue(reservedStage.isDone());
        assertEquals(200, reservedReader.status());
        assertEquals("{}\u001e{\"type\":7}\u001e", reservedReader.bodyUtf8());

        ScriptedExchange postClaim404 = lpGet("/auth", tok2, alice);
        await(engine.handle(postClaim404));
        assertEquals(404, postClaim404.status());
        assertEquals(0, engine.snapshot().permitsInUse());

        // Variant 3: Waiting empty poll takes priority over any new GET
        String tok3 = negotiate(engine, "/auth", 1, alice);
        await(engine.handle(lpGet("/auth", tok3, alice)));
        RecordingSession s3 = factory.last();
        ScriptedExchange waitingEmpty = lpGet("/auth", tok3, alice);
        CompletableFuture<Void> waitingEmptyStage = engine.handle(waitingEmpty).toCompletableFuture();
        await(s3.callbacks.onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, true)));
        s3.callbacks.onSessionClosed();
        assertTrue(waitingEmptyStage.isDone());
        assertEquals(200, waitingEmpty.status());
        assertEquals("{\"type\":7}\u001e", waitingEmpty.bodyUtf8());
        assertEquals(0, engine.snapshot().permitsInUse());

        // Variant 4: Anonymous v0 without waiting poll discards immediately; anonymous v1 allows eligible later GET!
        String anonV0 = negotiate(engine, "/anon", 0, HubIdentity.anonymous());
        await(engine.handle(lpGet("/anon", anonV0, HubIdentity.anonymous())));
        RecordingSession sAnonV0 = factory.last();
        await(sAnonV0.callbacks.onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, true)));
        sAnonV0.callbacks.onSessionClosed();
        assertEquals(0, engine.snapshot().drainingPolls(), "Anonymous v0 without admitted poll must discard immediately");
        assertEquals(0, engine.snapshot().permitsInUse());

        String anonV1 = negotiate(engine, "/anon", 1, HubIdentity.anonymous());
        await(engine.handle(lpGet("/anon", anonV1, HubIdentity.anonymous())));
        RecordingSession sAnonV1 = factory.last();
        await(sAnonV1.callbacks.onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, true)));
        sAnonV1.callbacks.onSessionClosed();
        assertEquals(1, engine.snapshot().drainingPolls());

        // If anonymous policy is revoked, anonymous v1 drain GET is denied (403) without consuming batch
        allowAnon.set(false);
        ScriptedExchange deniedAnon = lpGet("/anon", anonV1, HubIdentity.anonymous());
        await(engine.handle(deniedAnon));
        assertEquals(403, deniedAnon.status());
        assertEquals(1, engine.snapshot().drainingPolls());

        allowAnon.set(true);
        ScriptedExchange okAnonV1 = lpGet("/anon", anonV1, HubIdentity.anonymous());
        await(engine.handle(okAnonV1));
        assertEquals(200, okAnonV1.status());
        assertEquals("{\"type\":7}\u001e", okAnonV1.bodyUtf8());
        assertEquals(0, engine.snapshot().permitsInUse());

        // Variant 5: Unclaimed drain expires at exact 15,000 ms; aborted winner creates NO second chance!
        String tokExp = negotiate(engine, "/auth", 1, alice);
        await(engine.handle(lpGet("/auth", tokExp, alice)));
        RecordingSession sExp = factory.last();
        await(sExp.callbacks.onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, true)));
        sExp.callbacks.onSessionClosed();
        clock.advanceMillis(15_000);
        scheduler.runDueTasks();
        assertEquals(0, engine.snapshot().drainingPolls());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().queuedOutboundBytes());

        String tokAbort = negotiate(engine, "/auth", 1, alice);
        await(engine.handle(lpGet("/auth", tokAbort, alice)));
        RecordingSession sAbort = factory.last();
        await(sAbort.callbacks.onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, true)));
        sAbort.callbacks.onSessionClosed();
        ScriptedExchange abortingWinner = lpGet("/auth", tokAbort, alice).withDelayWrites(true);
        CompletableFuture<Void> abortingStage = engine.handle(abortingWinner).toCompletableFuture();
        abortingWinner.triggerDisconnect();
        assertTrue(abortingStage.isDone());
        ScriptedExchange secondChance = lpGet("/auth", tokAbort, alice);
        await(engine.handle(secondChance));
        assertEquals(404, secondChance.status());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().queuedOutboundBytes());
        assertEquals(0, engine.snapshot().scheduledTimers());

        // Variant 6: Claimed LP drain batch enforces the 10-second send deadline
        String tokSendTimeout = negotiate(engine, "/auth", 1, alice);
        await(engine.handle(lpGet("/auth", tokSendTimeout, alice)));
        RecordingSession sTimeout = factory.last();
        await(sTimeout.callbacks.onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, true)));
        sTimeout.callbacks.onSessionClosed();
        ScriptedExchange slowWinner = lpGet("/auth", tokSendTimeout, alice).withDelayWrites(true);
        CompletableFuture<Void> slowWinnerStage = engine.handle(slowWinner).toCompletableFuture();
        clock.advanceMillis(9_999);
        scheduler.runDueTasks();
        assertFalse(slowWinnerStage.isDone());
        clock.advanceMillis(1);
        scheduler.runDueTasks();
        assertTrue(slowWinnerStage.isDone());
        assertTrue(slowWinner.abortCalls() >= 1);
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().queuedOutboundBytes());
        assertEquals(0, engine.snapshot().scheduledTimers());
    }

    /**
     * Negotiates a connection on {@code path} at version {@code version} and returns its lookup token.
     *
     * @param engine transport engine
     * @param path hub endpoint path
     * @param version negotiate version (0 or 1)
     * @param identity caller identity
     * @return connectionToken (v1) or connectionId (v0)
     */
    private static String negotiate(TransportEngine engine, String path, int version, HubIdentity identity) {
        ScriptedExchange neg = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                path + "/negotiate",
                Map.of("negotiateversion", List.of(Integer.toString(version))),
                Map.of(),
                true,
                false,
                identity));
        await(engine.handle(neg));
        return version > 0
                ? extractJsonString(neg.bodyUtf8(), "connectionToken")
                : extractJsonString(neg.bodyUtf8(), "connectionId");
    }

    /**
     * Creates an ordinary Long Polling GET exchange.
     *
     * @param path hub path
     * @param token lookup token
     * @param identity caller identity
     * @return scripted exchange
     */
    private static ScriptedExchange lpGet(String path, String token, HubIdentity identity) {
        return new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", path, Map.of("id", List.of(token)), Map.of(), true, false, identity));
    }

    /**
     * Creates a POST upload exchange.
     *
     * @param path hub path
     * @param token lookup token
     * @param identity caller identity
     * @return scripted exchange
     */
    private static ScriptedExchange postUpload(String path, String token, HubIdentity identity) {
        return new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", path, Map.of("id", List.of(token)), Map.of(), true, false, identity));
    }

    /**
     * Asserts that all three mandatory Long Polling no-cache headers are present verbatim.
     *
     * @param exchange completed LP GET exchange
     */
    private static void assertLpNoCache(ScriptedExchange exchange) {
        assertEquals("no-cache, no-store", exchange.headers().get("Cache-Control"));
        assertEquals("no-cache", exchange.headers().get("Pragma"));
        assertEquals("Thu, 01 Jan 1970 00:00:00 GMT", exchange.headers().get("Expires"));
    }
}
