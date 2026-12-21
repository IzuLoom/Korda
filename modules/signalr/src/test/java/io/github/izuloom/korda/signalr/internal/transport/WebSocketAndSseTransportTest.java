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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Verifies HTTP-03 (direct & negotiated WebSockets, fragmented text/binary delivery, send/close timeouts, intake
 * overflow), HTTP-04 (SSE headers, opening comment, exact formatter rows, MessagePack refusal, second reader 409),
 * and HTTP-09 (stateful WebSocket detach, 15-second boundary, competing upgrades, generation fencing).
 */
final class WebSocketAndSseTransportTest {

    /**
     * Proves the session observes detach before a failed physical write can end replay. A still-live
     * replacement has the same ordering requirement as a peer disconnect or a failed send.
     *
     * @param loss how to retire the first socket
     */
    @ParameterizedTest
    @CsvSource({"disconnect", "failure", "supersede"})
    void http09DetachPrecedesFailedWriteCallbacks(String loss) {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/chat", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, new ScriptedEntropy());
        HubIdentity alice = authIdentity("alice", "t1", "u-alice", Map.of(), clock.utcNow().plusSeconds(60));
        String token = negotiateStateful(engine, alice);
        TransportRequest request = new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(token)), Map.of(), true, true, alice);
        ScriptedExchange first = new ScriptedExchange(request);
        CompletableFuture<Void> original = engine.handle(first).toCompletableFuture();
        RecordingSession session = factory.last();
        session.callbacks.onHandshakeAccepted(1L, "json", 2, Format.TEXT, true);
        first.socketWriter().setDelaySends(true);
        CompletableFuture<List<Long>> detachedAtFailure = session.writer()
                .send(Format.TEXT, FramedPayload.copyOf(new byte[] {0x1e}))
                .handle((ignored, failure) -> failure == null ? List.<Long>of() : session.detachedEpochs())
                .toCompletableFuture();
        assertFalse(detachedAtFailure.isDone());
        switch (loss) {
            case "disconnect" -> first.triggerDisconnect();
            case "failure" -> assertTrue(first.socketWriter().failNextSend(new IOException("lost")));
            case "supersede" -> engine.handle(new ScriptedExchange(request));
            default -> throw new AssertionError(loss);
        }
        assertTrue(original.isDone());
        assertTrue(detachedAtFailure.isDone());
        assertEquals(List.of(1L), detachedAtFailure.join());
        assertEquals(0, engine.snapshot().queuedOutboundBytes());
        await(engine.shutdown());
        assertEquals(0, engine.snapshot().permitsInUse());
    }

    /**
     * Forces shutdown during identifier generation, after acquiring the permit but before publishing
     * the slot. Shutdown must await rollback without admitting a new request or exposing a token.
     *
     * @param direct whether to exercise direct WebSocket allocation instead of negotiation
     */
    @ParameterizedTest
    @CsvSource({"false", "true"})
    void http10ShutdownFencesInProgressPublication(boolean direct) {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/chat", allowAllAccess(), true, false, false);
        ScriptedEntropy entropy = new ScriptedEntropy();
        var owner = new java.util.concurrent.atomic.AtomicReference<TransportEngine>();
        var shutdown = new java.util.concurrent.atomic.AtomicReference<CompletableFuture<Void>>();
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, bytes -> {
            shutdown.set(owner.get().shutdown().toCompletableFuture());
            entropy.accept(bytes);
        });
        owner.set(engine);
        ScriptedExchange request = new ScriptedExchange(new TransportRequest(
                direct ? "GET" : "POST", "HTTP/1.1", direct ? "/chat" : "/chat/negotiate",
                Map.of(), Map.of(), true, direct, HubIdentity.anonymous()));
        CompletableFuture<Void> admission = engine.handle(request).toCompletableFuture();
        assertTrue(admission.isDone());
        assertTrue(shutdown.get().isDone());
        assertEquals(0, request.upgradeCalls());
        assertEquals(503, request.status());
        assertEquals("", request.bodyUtf8());
        assertTrue(factory.sessions().isEmpty());
        assertEquals(0, engine.snapshot().scheduledTimers());
        assertEquals(0, engine.snapshot().permitsInUse());
    }

    /**
     * Holds an HTTP-09 replacement across the exact inactivity boundary. Both a late timer and an
     * already fired timer must prevent an overdue open from installing a writer or resuming the hub.
     *
     * @param fireTimer whether to run the timer before delivering the delayed upgrade
     */
    @ParameterizedTest
    @CsvSource({"false", "true"})
    void http09DelayedOpenCannotReviveDetachedConnection(boolean fireTimer) {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/chat", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, new ScriptedEntropy());
        HubIdentity alice = authIdentity("alice", "t1", "u-alice", Map.of(), clock.utcNow().plusSeconds(60));
        String token = negotiateStateful(engine, alice);
        TransportRequest request = new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(token)), Map.of(), true, true, alice);
        ScriptedExchange first = new ScriptedExchange(request);
        CompletableFuture<Void> original = engine.handle(first).toCompletableFuture();
        RecordingSession session = factory.last();
        session.callbacks.onHandshakeAccepted(1L, "json", 2, Format.TEXT, true);
        first.triggerDisconnect();
        assertTrue(original.isDone());

        clock.advanceMillis(14_999);
        ScriptedExchange replacement = new ScriptedExchange(request).withDelayWsUpgrade(true);
        CompletableFuture<Void> pending = engine.handle(replacement).toCompletableFuture();
        assertFalse(pending.isDone());
        clock.advanceMillis(1);
        if (fireTimer) {
            scheduler.runDueTasks();
            assertTrue(pending.isDone(), "Expiry must abort the pending upgrade");
        }
        replacement.completeWsUpgrade();
        assertTrue(session.resumedEpochs().isEmpty());
        assertTrue(pending.isDone());
        assertTrue(replacement.abortCalls() > 0);
        assertEquals(List.of(TransportEndCause.INACTIVE_TIMEOUT), session.endCauses());
        assertEquals(0, engine.snapshot().scheduledTimers());
        assertEquals(0, engine.snapshot().permitsInUse());
    }

    /** Verifies HTTP-10 shutdown retires a pending first upgrade even if the host never opens it. */
    @Test
    void http10ShutdownAbortsPendingUpgrade() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/chat", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, new ScriptedEntropy());
        ScriptedExchange first = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of(), Map.of(), true, true, HubIdentity.anonymous()))
                .withDelayWsUpgrade(true);
        CompletableFuture<Void> pending = engine.handle(first).toCompletableFuture();
        assertFalse(pending.isDone());
        CompletableFuture<Void> shutdown = engine.shutdown().toCompletableFuture();
        assertTrue(shutdown.isDone());
        assertTrue(pending.isDone());
        assertEquals(1, first.abortCalls());
        assertEquals(0, engine.snapshot().permitsInUse());
        first.completeWsUpgrade();
        assertTrue(factory.sessions().isEmpty());
        assertEquals(0, engine.snapshot().permitsInUse());
    }

    /**
     * Verifies HTTP-03 direct WebSocket open (including reentrant {@code onOpen}), caller-thread upgrade decision,
     * fragmented binary handshake + coalesced message delivery without mutating borrowed buffers, binary reply format,
     * normal close (1000), and failed initial upgrade cleanup.
     */
    @Test
    void http03DirectWebSocketFragmentedDeliveryBinaryFormatAndClose() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/ws", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        // 1. Direct WS with reentrant onOpen chooses upgrade synchronously on caller thread
        Thread caller = Thread.currentThread();
        ScriptedExchange direct = new ScriptedExchange(new TransportRequest(
                        "GET", "HTTP/1.1", "/ws", Map.of(), Map.of(), true, true, HubIdentity.anonymous()))
                .withReentrantWsOpen(true);
        CompletableFuture<Void> wsStage = engine.handle(direct).toCompletableFuture();
        assertEquals(1, direct.upgradeCalls());
        assertEquals(0, direct.startCalls());
        assertSame(caller, direct.decisionThread());
        assertEquals(1, factory.sessions().size());

        RecordingSession session = factory.last();
        assertEquals(TransportKind.WEBSOCKETS, session.transportKind);
        assertFalse(session.statefulReconnectNegotiated);
        assertEquals(1L, session.initialEpoch);

        // Split binary handshake + coalesced frame without mutating borrowed buffer position/content
        byte[] part1 = "{\"protocol\":\"messagepack\",".getBytes(StandardCharsets.UTF_8);
        byte[] part2 = "\"version\":1}\u001e\u0002\u0091\u0006".getBytes(StandardCharsets.UTF_8);
        ByteBuffer borrowed1 = ByteBuffer.wrap(part1.clone()).asReadOnlyBuffer();
        ByteBuffer borrowed2 = ByteBuffer.wrap(part2.clone()).asReadOnlyBuffer();
        direct.socketListener().onFragment(Format.BINARY, borrowed1, false);
        direct.socketListener().onFragment(Format.BINARY, borrowed2, true);
        assertEquals(0, borrowed1.position());
        assertEquals(0, borrowed2.position());
        assertEquals(2, session.received().size());
        assertArrayEquals(part1, session.received().get(0).bytes());
        assertArrayEquals(part2, session.received().get(1).bytes());

        // Accept MessagePack handshake -> send binary handshake reply and subsequent binary message
        session.callbacks.onHandshakeAccepted(1L, "messagepack", 1, Format.BINARY, false);
        FramedPayload hsReply = FramedPayload.copyOf(new byte[] {'{', '}', 0x1e});
        FramedPayload ping = FramedPayload.copyOf(new byte[] {0x02, (byte) 0x91, 0x06});
        await(session.writer().send(Format.BINARY, hsReply));
        await(session.writer().send(Format.BINARY, ping));

        assertEquals(2, direct.socketWriter().sentFrames().size());
        assertEquals(Format.BINARY, direct.socketWriter().sentFrames().get(0).format());
        assertArrayEquals(new byte[] {'{', '}', 0x1e}, direct.socketWriter().sentFrames().get(0).bytes());
        assertEquals(Format.BINARY, direct.socketWriter().sentFrames().get(1).format());
        assertArrayEquals(new byte[] {0x02, (byte) 0x91, 0x06}, direct.socketWriter().sentFrames().get(1).bytes());

        // Orderly ServerClose flushes close frame in BINARY format and closes with 1000 + empty reason
        FramedPayload closeFrame = FramedPayload.copyOf(new byte[] {0x02, (byte) 0x91, 0x07});
        await(session.callbacks.onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, false)));
        session.callbacks.onSessionClosed();
        assertTrue(wsStage.isDone());
        assertEquals(1000, direct.socketWriter().closeCode());
        assertEquals("", direct.socketWriter().closeReason());
        assertEquals(3, direct.socketWriter().sentFrames().size());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().scheduledTimers());

        // 2. Failed initial direct WS upgrade retires claim & permit without opening a session
        ScriptedExchange failedWs = new ScriptedExchange(new TransportRequest(
                        "GET", "HTTP/1.1", "/ws", Map.of(), Map.of(), true, true, HubIdentity.anonymous()))
                .withDelayWsUpgrade(true);
        CompletableFuture<Void> failedStage = engine.handle(failedWs).toCompletableFuture();
        assertEquals(1, engine.snapshot().permitsInUse());
        failedWs.failWsUpgrade(new IOException("upgrade failed"));
        await(failedStage);
        assertEquals(1, factory.sessions().size(), "SessionFactory must not be called on failed pre-open upgrade");
        assertEquals(0, engine.snapshot().permitsInUse());
    }

    /**
     * Verifies HTTP-03 WebSocket 10-second send timeout, 5-second close handshake timeout (1011 on error), and
     * inbound pause buffering + 65,536-byte {@link TransportEndCause#READ_OVERFLOW}.
     */
    @Test
    void http03WebSocketSendTimeoutCloseTimeoutAndInboundOverflow() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/ws", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        // 1. 10-second send timeout boundary (9,999ms alive -> 10,000ms terminal SEND_TIMEOUT)
        ScriptedExchange stalledWs = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/ws", Map.of(), Map.of(), true, true, HubIdentity.anonymous()));
        stalledWs.socketWriter().setDelaySends(true);
        CompletableFuture<Void> stalledStage = engine.handle(stalledWs).toCompletableFuture();
        RecordingSession s1 = factory.last();
        CompletableFuture<Void> sendStage = s1.writer()
                .send(Format.TEXT, FramedPayload.copyOf("{\"type\":6}\u001e".getBytes(StandardCharsets.UTF_8)))
                .toCompletableFuture();

        clock.advanceMillis(9_999);
        scheduler.runDueTasks();
        assertFalse(sendStage.isDone());
        assertTrue(s1.endCauses().isEmpty());

        clock.advanceMillis(1);
        scheduler.runDueTasks();
        assertTrue(sendStage.isCompletedExceptionally());
        assertEquals(List.of(TransportEndCause.SEND_TIMEOUT), s1.endCauses());
        assertTrue(stalledStage.isDone());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().queuedOutboundBytes());

        // 2. 5-second close handshake timeout on internal error (1011, no exception detail)
        ScriptedExchange slowCloseWs = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/ws", Map.of(), Map.of(), true, true, HubIdentity.anonymous()));
        slowCloseWs.socketWriter().setDelayClose(true);
        CompletableFuture<Void> slowCloseStage = engine.handle(slowCloseWs).toCompletableFuture();
        RecordingSession s2 = factory.last();
        CompletableFuture<Void> closingStage = s2.callbacks
                .onSessionClosing(new TerminalHandoff.SilentClose(false))
                .toCompletableFuture();
        assertEquals(1011, slowCloseWs.socketWriter().closeCode());
        assertEquals("", slowCloseWs.socketWriter().closeReason());

        clock.advanceMillis(4_999);
        scheduler.runDueTasks();
        assertFalse(closingStage.isDone());

        clock.advanceMillis(1);
        scheduler.runDueTasks();
        assertTrue(closingStage.isDone());
        assertTrue(slowCloseWs.abortCalls() >= 1);
        s2.callbacks.onSessionClosed();
        assertTrue(slowCloseStage.isDone());
        assertEquals(0, engine.snapshot().permitsInUse());

        // 3. Inbound pause buffering up to 65,536 bytes, then READ_OVERFLOW on excess
        ScriptedExchange pausedWs = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/ws", Map.of(), Map.of(), true, true, HubIdentity.anonymous()));
        CompletableFuture<Void> pausedStage = engine.handle(pausedWs).toCompletableFuture();
        RecordingSession s3 = factory.last();
        s3.callbacks.onIntakePaused(1L, true);
        pausedWs.socketListener().onFragment(Format.TEXT, ByteBuffer.wrap(new byte[32_768]), false);
        assertEquals(0, s3.received().size(), "Paused intake must buffer instead of delivering");
        s3.callbacks.onIntakePaused(1L, false);
        assertEquals(1, s3.received().size());

        s3.callbacks.onIntakePaused(1L, true);
        pausedWs.socketListener().onFragment(Format.TEXT, ByteBuffer.wrap(new byte[65_536]), false);
        assertTrue(s3.endCauses().isEmpty());
        pausedWs.socketListener().onFragment(Format.TEXT, ByteBuffer.wrap(new byte[1]), true);
        assertEquals(List.of(TransportEndCause.READ_OVERFLOW), s3.endCauses());
        assertTrue(pausedStage.isDone());
        assertEquals(0, engine.snapshot().permitsInUse());
    }

    /**
     * Verifies HTTP-04 exact upstream {@code ServerSentEventsMessageFormatter} rows plus sole-CR preservation,
     * multi-byte UTF-8, and the {@code 8 * N + 10} expansion ceiling.
     *
     * @param rawInput unescaped raw input payload
     * @param expectedFormatted expected formatted SSE event string
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "''|\\r\\n",
        "Hello, World|data: Hello, World\\r\\n\\r\\n",
        "Hello\\r\\nWorld|data: Hello\\r\\ndata: World\\r\\n\\r\\n",
        "Hello\\nWorld|data: Hello\\r\\ndata: World\\r\\n\\r\\n",
        "Hello\\n|data: Hello\\r\\ndata: \\r\\n\\r\\n",
        "Hello\\r\\n|data: Hello\\r\\ndata: \\r\\n\\r\\n",
        "\\r\\n|data: \\r\\r\\ndata: \\r\\n\\r\\n",
        "\\n\\n|data: \\r\\ndata: \\r\\ndata: \\r\\n\\r\\n",
        "{}\\u001e|data: {}\\u001e\\r\\n\\r\\n"
    })
    void http04SseFormatterExactRowsAndExpansionBound(String rawInput, String expectedFormatted) {
        String input = unescape(rawInput);
        String expected = unescape(expectedFormatted);
        byte[] inputBytes = input.getBytes(StandardCharsets.UTF_8);
        byte[] formatted = SseMessageFormatter.format(inputBytes);
        assertEquals(expected, new String(formatted, StandardCharsets.UTF_8));
        assertTrue(formatted.length <= 8L * inputBytes.length + 10L);
    }

    /**
     * Verifies HTTP-04 SSE transport headers, immediate {@code :\r\n} comment flush before POST, UTF-8 multi-byte
     * formatting, binary refusal, MessagePack handshake error flush then EOF, duplicate reader 409, and disconnect
     * cleanup.
     */
    @Test
    void http04SseLifecycleOpeningCommentMessagePackRefusalAndConflict() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/sse", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        // Negotiate v1
        ScriptedExchange neg = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/sse/negotiate",
                Map.of("negotiateversion", List.of("1")),
                Map.of(),
                true,
                false,
                HubIdentity.anonymous()));
        await(engine.handle(neg));
        String token = extractJsonString(neg.bodyUtf8(), "connectionToken");

        // Open SSE with delayed writes to verify opening comment precedes any later event
        ScriptedExchange sseEx = new ScriptedExchange(new TransportRequest(
                        "GET",
                        "HTTP/1.1",
                        "/sse",
                        Map.of("id", List.of(token)),
                        Map.of("accept", List.of("text/event-stream")),
                        true,
                        false,
                        HubIdentity.anonymous()))
                .withDelayWrites(true);
        CompletableFuture<Void> sseStage = engine.handle(sseEx).toCompletableFuture();

        assertEquals(200, sseEx.status());
        assertEquals("text/event-stream", sseEx.headers().get("Content-Type"));
        assertEquals("no-cache,no-store", sseEx.headers().get("Cache-Control"));
        assertEquals("no-cache", sseEx.headers().get("Pragma"));
        assertEquals("identity", sseEx.headers().get("Content-Encoding"));
        assertFalse(sseEx.headers().containsKey("Content-Length"));
        assertEquals(1, sseEx.writeChunks().size());
        assertArrayEquals(new byte[] {0x3a, 0x0d, 0x0a}, sseEx.writeChunks().get(0));
        assertEquals(List.of(true), sseEx.flushFlags());

        // Second SSE reader gets 409 empty without disturbing first stream
        ScriptedExchange secondSse = new ScriptedExchange(new TransportRequest(
                "GET",
                "HTTP/1.1",
                "/sse",
                Map.of("id", List.of(token)),
                Map.of("accept", List.of("text/event-stream")),
                true,
                false,
                HubIdentity.anonymous()));
        await(engine.handle(secondSse));
        assertEquals(409, secondSse.status());
        assertEquals("", secondSse.bodyUtf8());

        RecordingSession session = factory.last();
        assertEquals(TransportKind.SERVER_SENT_EVENTS, session.transportKind);
        assertFalse(session.statefulReconnectNegotiated);

        // Binary format send is rejected on SSE
        assertTrue(session.writer()
                .send(Format.BINARY, FramedPayload.copyOf(new byte[] {1, 2, 3}))
                .toCompletableFuture()
                .isCompletedExceptionally());

        // Empty payload emits no SSE event
        await(session.writer().send(Format.TEXT, FramedPayload.copyOf(new byte[0])));

        // Queue multi-byte UTF-8 message while opening comment is still flushing
        String multiByte = "{\"msg\":\"你好🌍\\nline2\"}\u001e";
        CompletableFuture<Void> sendStage = session.writer()
                .send(Format.TEXT, FramedPayload.copyOf(multiByte.getBytes(StandardCharsets.UTF_8)))
                .toCompletableFuture();
        assertEquals(1, sseEx.writeChunks().size(), "Must wait for opening comment before writing event");

        // Flush opening comment -> event writes next
        assertTrue(sseEx.completeNextWrite());
        assertEquals(2, sseEx.writeChunks().size());
        assertEquals("data: " + multiByte + "\r\n\r\n", new String(sseEx.writeChunks().get(1), StandardCharsets.UTF_8));
        assertTrue(sseEx.completeNextWrite());
        await(sendStage);

        // HandshakeError (e.g. MessagePack refused on SSE) flushes error frame then EOF cleanly (status stays 200)
        byte[] errBytes = "{\"error\":\"The protocol 'messagepack' is not supported.\"}\u001e"
                .getBytes(StandardCharsets.UTF_8);
        CompletableFuture<Void> closeStage = session.callbacks
                .onSessionClosing(new TerminalHandoff.HandshakeError(FramedPayload.copyOf(errBytes)))
                .toCompletableFuture();
        assertEquals(3, sseEx.writeChunks().size());
        assertTrue(sseEx.completeNextWrite());
        await(closeStage);
        session.callbacks.onSessionClosed();
        assertTrue(sseStage.isDone());
        assertEquals(200, sseEx.status());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().queuedOutboundBytes());
        assertEquals(0, engine.snapshot().scheduledTimers());
    }

    /**
     * Verifies HTTP-09 stateful WebSocket detach and resume: v1 disablement, v2 activation, abrupt loss detaching
     * for 15 seconds (14,999ms succeeds vs 15,000ms expires), racing two replacements (409), failed replacement
     * preserving original deadline, superseding a live socket, concurrent inbound Sequence during replay, late
     * old-epoch callback fencing, and peer Close remaining terminal.
     */
    @Test
    void http09StatefulWebSocketDetachResumeRacesFencingAndBoundaries() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/chat", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        HubIdentity alice = authIdentity("alice", "t1", "u-alice", Map.of(), clock.utcNow().plusSeconds(3600));

        // 1. Negotiate v1 with useStatefulReconnect=true -> handshake v1 disables resume!
        String v1Tok = negotiateStateful(engine, alice);
        ScriptedExchange wsV1 = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(v1Tok)), Map.of(), true, true, alice));
        CompletableFuture<Void> wsV1Stage = engine.handle(wsV1).toCompletableFuture();
        RecordingSession sV1 = factory.last();
        sV1.callbacks.onHandshakeAccepted(1L, "json", 1, Format.TEXT, true);
        wsV1.socketListener().onError(new IOException("network cut"));
        assertTrue(wsV1Stage.isDone());
        assertTrue(sV1.detachedEpochs().isEmpty(), "v1 handshake must disable stateful detach");
        assertEquals(List.of(TransportEndCause.PEER_LOST), sV1.endCauses());
        assertEquals(0, engine.snapshot().permitsInUse());

        // 2. Negotiate v1 with useStatefulReconnect=true -> handshake v2 enables stateful reconnect!
        String tok = negotiateStateful(engine, alice);
        ScriptedExchange ws1 = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(tok)), Map.of(), true, true, alice));
        CompletableFuture<Void> ws1Stage = engine.handle(ws1).toCompletableFuture();
        RecordingSession session = factory.last();
        assertTrue(session.statefulReconnectNegotiated);
        session.callbacks.onHandshakeAccepted(1L, "json", 2, Format.TEXT, true);

        // Abrupt physical loss -> DETACHED (no session.end, 15s grace starts)
        ws1.socketListener().onError(new IOException("reset"));
        assertTrue(ws1Stage.isDone());
        assertEquals(List.of(1L), session.detachedEpochs());
        assertTrue(session.endCauses().isEmpty());
        assertEquals(1, engine.snapshot().detachedConnections());
        assertEquals(1, engine.snapshot().permitsInUse());

        // Late old-epoch callbacks after detach are completely ignored
        ws1.socketListener().onFragment(Format.TEXT, ByteBuffer.wrap("stale".getBytes(StandardCharsets.UTF_8)), true);
        ws1.socketListener().onClose(1000, "stale close");
        assertTrue(session.received().isEmpty());
        assertTrue(session.endCauses().isEmpty());

        // Advance 10s, race two replacements: first pending upgrade holds slot, second gets 409!
        clock.advanceMillis(10_000);
        scheduler.runDueTasks();
        ScriptedExchange repFail = new ScriptedExchange(new TransportRequest(
                        "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(tok)), Map.of(), true, true, alice))
                .withDelayWsUpgrade(true);
        CompletableFuture<Void> repFailStage = engine.handle(repFail).toCompletableFuture();
        assertEquals(1, repFail.upgradeCalls());

        ScriptedExchange repConflict = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(tok)), Map.of(), true, true, alice));
        await(engine.handle(repConflict));
        assertEquals(409, repConflict.status());

        // Failing repFail before onOpen leaves original 15s deadline UNCHANGED (still 5s left!)
        repFail.failWsUpgrade(new IOException("handshake fail"));
        await(repFailStage);
        assertEquals(1, engine.snapshot().detachedConnections());

        // Advance 4,999ms (total 14,999ms since detach) -> replacement SUCCEEDS!
        clock.advanceMillis(4_999);
        scheduler.runDueTasks();
        session.setDelayResume(true);
        ScriptedExchange ws2 = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(tok)), Map.of(), true, true, alice));
        CompletableFuture<Void> ws2Stage = engine.handle(ws2).toCompletableFuture();
        assertEquals(1, ws2.upgradeCalls());
        assertEquals(1, engine.snapshot().attachedConnections());
        assertEquals(0, engine.snapshot().detachedConnections());
        assertEquals(List.of(2L), session.resumedEpochs());
        assertEquals(2, factory.sessions().size(), "No second session or handshake on valid resume");

        // Concurrent inbound Sequence frame arrives BEFORE resume() finishes (avoids replay deadlock!)
        byte[] seqFrame = "{\"type\":9,\"sequenceId\":1}\u001e".getBytes(StandardCharsets.UTF_8);
        ws2.socketListener().onFragment(Format.TEXT, ByteBuffer.wrap(seqFrame), true);
        assertEquals(1, session.received().size());
        assertEquals(2L, session.received().get(0).epoch());
        assertArrayEquals(seqFrame, session.received().get(0).bytes());
        session.resumeFuture().complete(null);
        session.setDelayResume(false);

        // Stale timer from original detach (1ms later = 15,000ms) must NOT expire the resumed epoch 2!
        clock.advanceMillis(1);
        scheduler.runDueTasks();
        assertFalse(ws2Stage.isDone());
        assertEquals(1, engine.snapshot().attachedConnections());

        // Competing eligible upgrade supersedes live epoch 2 -> detaches epoch 2 BEFORE resuming epoch 3!
        ScriptedExchange ws3 = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(tok)), Map.of(), true, true, alice));
        CompletableFuture<Void> ws3Stage = engine.handle(ws3).toCompletableFuture();
        assertTrue(ws2Stage.isDone());
        assertEquals(List.of(1L, 2L), session.detachedEpochs());
        assertEquals(List.of(2L, 3L), session.resumedEpochs());

        // Distinct loss of epoch 3 starts a fresh 15s window; at exact 15,000ms (even with late scheduler!) expires!
        ws3.socketListener().onError(new IOException("lost again"));
        assertTrue(ws3Stage.isDone());
        assertEquals(1, engine.snapshot().detachedConnections());

        clock.advanceMillis(15_000); // Do NOT run scheduler yet -> test late scheduler caught at admission!
        ScriptedExchange tooLate = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(tok)), Map.of(), true, true, alice));
        await(engine.handle(tooLate));
        assertEquals(404, tooLate.status());
        assertEquals("No Connection with that ID", tooLate.bodyUtf8());
        assertEquals(List.of(TransportEndCause.INACTIVE_TIMEOUT), session.endCauses());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().scheduledTimers());

        // Peer Close frame on an active stateful v2 socket is ALWAYS terminal (never detaches!)
        String tok2 = negotiateStateful(engine, alice);
        ScriptedExchange wsPeerClose = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(tok2)), Map.of(), true, true, alice));
        CompletableFuture<Void> wsPeerCloseStage = engine.handle(wsPeerClose).toCompletableFuture();
        RecordingSession sClose = factory.last();
        sClose.callbacks.onHandshakeAccepted(1L, "json", 2, Format.TEXT, true);
        wsPeerClose.socketListener().onClose(1000, "client secret reason should never leak");
        assertTrue(wsPeerCloseStage.isDone());
        assertTrue(sClose.detachedEpochs().isEmpty());
        assertEquals(List.of(TransportEndCause.ORDERLY_CLOSE), sClose.endCauses());
        assertEquals(0, engine.snapshot().permitsInUse());
    }

    /**
     * Negotiates a v1 stateful-reconnect connection token on {@code /chat}.
     *
     * @param engine transport engine
     * @param identity verified caller identity
     * @return private v1 connection token
     */
    private static String negotiateStateful(TransportEngine engine, HubIdentity identity) {
        ScriptedExchange neg = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/chat/negotiate",
                Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("true")),
                Map.of(),
                true,
                false,
                identity));
        await(engine.handle(neg));
        return extractJsonString(neg.bodyUtf8(), "connectionToken");
    }

    /**
     * Unescapes simple backslash escape sequences used in CSV test fixtures.
     *
     * @param value escaped fixture string
     * @return decoded literal string
     */
    private static String unescape(String value) {
        return value.replace("\\r", "\r")
                .replace("\\n", "\n")
                .replace("\\u001e", "\u001e");
    }
}
