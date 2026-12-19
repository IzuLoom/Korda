package io.github.izuloom.korda.signalr.internal.transport;

import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.allowAllAccess;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.authIdentity;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.await;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.createEngine;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.endpoint;
import static io.github.izuloom.korda.signalr.internal.transport.TransportTestSupport.extractJsonString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Regression tests targeting concurrency and contract invariants audited in Phase 1: lock-free I/O and listener
 * callbacks, single-owner FIFO inbound pause draining, replacement open-gate ordering, zero Hub writes after peer
 * WebSocket close, and HTTP-11 promoted successor disconnect plus decoupled closing handoff.
 */
final class VerifierAuditRegressionTest {

    /**
     * Verifies Finding 1: {@code terminateConnection} invokes Long Polling {@code onWritable} listeners outside
     * {@code stateLock}, and scheduler rejection during LP/WS/SSE timer rescheduling fails cleanly outside locks
     * without deadlock or timer/permit leaks.
     *
     * @throws Exception if cross-thread lock verification fails or times out
     */
    @Test
    void finding1NoLockHeldAcrossWritableListenersOrTimerRejection() throws Exception {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/lock", allowAllAccess(), false, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        // 1. LP paused onWritable listener invoked on DELETE runs OUTSIDE stateLock (cross-thread stateLock probe)
        ScriptedExchange neg = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/lock/negotiate",
                Map.of("negotiateversion", List.of("1")),
                Map.of(),
                true,
                false,
                HubIdentity.anonymous()));
        await(engine.handle(neg));
        String tok = extractJsonString(neg.bodyUtf8(), "connectionToken");
        await(engine.handle(new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/lock", Map.of("id", List.of(tok)), Map.of(), true, false, HubIdentity.anonymous()))));
        RecordingSession lpSession = factory.last();
        await(lpSession.writer().send(Format.TEXT, FramedPayload.copyOf(new byte[65_536])));
        assertTrue(lpSession.writer().isPaused());

        ExecutorService probePool = Executors.newSingleThreadExecutor();
        AtomicBoolean crossThreadSucceeded = new AtomicBoolean(false);
        try {
            lpSession.writer().onWritable(() -> {
                // If stateLock were held while calling this listener, acquiring it on another thread would deadlock!
                try {
                    Integer buffered = probePool
                            .submit(() -> lpSession.writer().bufferedBytes())
                            .get(2, TimeUnit.SECONDS);
                    crossThreadSucceeded.set(buffered == 0);
                } catch (Exception ex) {
                    throw new AssertionError("Deadlock detected: stateLock was held during onWritable callback", ex);
                }
            });

            ScriptedExchange del = new ScriptedExchange(new TransportRequest(
                    "DELETE",
                    "HTTP/1.1",
                    "/lock",
                    Map.of("id", List.of(tok)),
                    Map.of(),
                    true,
                    false,
                    HubIdentity.anonymous()));
            await(engine.handle(del));
            assertEquals(202, del.status());
            assertTrue(crossThreadSucceeded.get());
        } finally {
            probePool.shutdownNow();
        }
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().scheduledTimers());

        // 2. Early-fired WS send timer facing RejectedExecutionException fails cleanly outside writeLock
        ScriptedExchange ws = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/lock", Map.of(), Map.of(), true, true, HubIdentity.anonymous()));
        ws.socketWriter().setDelaySends(true);
        CompletableFuture<Void> wsStage = engine.handle(ws).toCompletableFuture();
        RecordingSession wsSession = factory.last();
        CompletableFuture<Void> sendStage = wsSession.writer()
                .send(Format.TEXT, FramedPayload.copyOf("{\"type\":6}\u001e".getBytes(StandardCharsets.UTF_8)))
                .toCompletableFuture();
        scheduler.setRejectSubmissions(true);
        assertTrue(scheduler.fireNextTaskEarly());
        assertTrue(sendStage.isCompletedExceptionally());
        assertTrue(wsStage.isDone());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0, engine.snapshot().scheduledTimers());
        assertEquals(0L, engine.snapshot().queuedOutboundBytes());
        scheduler.setRejectSubmissions(false);

        await(engine.shutdown());
    }

    /**
     * Verifies Finding 2: reentrant {@code onIntakePaused(epoch, true)} during pause-drain preserves all remaining
     * queued fragments without dropping any, and newly arriving fragments stay strictly FIFO behind queued items.
     */
    @Test
    void finding2InboundWsPauseDrainPreservesRemainingAndStrictFifoOrder() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        List<String> delivered = new ArrayList<>();
        AtomicReference<SessionCallbacks> callbacksRef = new AtomicReference<>();
        AtomicBoolean pauseAfterFirst = new AtomicBoolean(true);

        SessionFactory customFactory =
                (ep, id, connId, epoch, kind, stateful, writer, callbacks) -> {
                    callbacksRef.set(callbacks);
                    return new TransportSession() {
                        /**
                         * Records each delivered chunk and reentrantly re-pauses intake on the first chunk.
                         *
                         * @param epEpoch physical epoch
                         * @param bytes delivered bytes
                         */
                        @Override
                        public void receive(long epEpoch, ByteBuffer bytes) {
                            byte[] copy = new byte[bytes.remaining()];
                            bytes.duplicate().get(copy);
                            delivered.add(new String(copy, StandardCharsets.UTF_8));
                            if (pauseAfterFirst.compareAndSet(true, false)) {
                                callbacks.onIntakePaused(epEpoch, true);
                            }
                        }

                        /**
                         * No-op refresh for test session.
                         *
                         * @param epEpoch epoch
                         * @param identity identity
                         * @return completed stage
                         */
                        @Override
                        public CompletionStage<Void> refresh(long epEpoch, HubIdentity identity) {
                            return CompletableFuture.completedStage(null);
                        }

                        /**
                         * No-op detach for test session.
                         *
                         * @param epEpoch epoch
                         */
                        @Override
                        public void detach(long epEpoch) {}

                        /**
                         * No-op resume for test session.
                         *
                         * @param newEpoch epoch
                         * @param newWriter writer
                         * @return completed stage
                         */
                        @Override
                        public CompletionStage<Void> resume(long newEpoch, TransportOutput newWriter) {
                            return CompletableFuture.completedStage(null);
                        }

                        /**
                         * Completes session closure immediately.
                         *
                         * @param cause end cause
                         * @return completed stage
                         */
                        @Override
                        public CompletionStage<Void> end(TransportEndCause cause) {
                            callbacks.onSessionClosed();
                            return CompletableFuture.completedStage(null);
                        }
                    };
                };

        EndpointDescriptor ep = endpoint("/pause", allowAllAccess(), false, false, false);
        TransportEngine engine = createEngine(List.of(ep), customFactory, clock, scheduler, entropy);

        ScriptedExchange ws = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/pause", Map.of(), Map.of(), true, true, HubIdentity.anonymous()));
        engine.handle(ws);

        callbacksRef.get().onIntakePaused(1L, true);
        ws.socketListener().onFragment(Format.TEXT, ByteBuffer.wrap("A".getBytes(StandardCharsets.UTF_8)), false);
        ws.socketListener().onFragment(Format.TEXT, ByteBuffer.wrap("B".getBytes(StandardCharsets.UTF_8)), false);
        ws.socketListener().onFragment(Format.TEXT, ByteBuffer.wrap("C".getBytes(StandardCharsets.UTF_8)), false);
        assertEquals(List.of(), delivered);

        // Resume triggers delivery of A, which reentrantly re-pauses intake; B and C MUST remain queued!
        callbacksRef.get().onIntakePaused(1L, false);
        assertEquals(List.of("A"), delivered);

        // Fragment D arrives while re-paused -> must queue strictly after B and C
        ws.socketListener().onFragment(Format.TEXT, ByteBuffer.wrap("D".getBytes(StandardCharsets.UTF_8)), true);
        assertEquals(List.of("A"), delivered);

        // Second resume delivers B, C, D in strict FIFO order without loss
        callbacksRef.get().onIntakePaused(1L, false);
        assertEquals(List.of("A", "B", "C", "D"), delivered);

        await(engine.shutdown());
        assertEquals(0, engine.snapshot().permitsInUse());
    }

    /**
     * Verifies Finding 3: an inbound fragment arriving on a superseding replacement WebSocket before
     * {@code detach(oldEpoch)} and {@code resume(newEpoch, newOut)} complete installation is buffered behind the open
     * gate and delivered strictly AFTER {@code resume(newEpoch, newOut)} returns (while still running concurrently
     * with an incomplete {@code resumeStage}).
     */
    @Test
    void finding3WsReplacementOpenGateOrdersDetachResumeBeforeInboundFragment() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        List<String> events = new CopyOnWriteArrayList<>();
        AtomicReference<SessionCallbacks> callbacksRef = new AtomicReference<>();
        AtomicReference<ScriptedExchange> replacementRef = new AtomicReference<>();
        CompletableFuture<Void> delayedResumeStage = new CompletableFuture<>();

        SessionFactory customFactory =
                (ep, id, connId, epoch, kind, stateful, writer, callbacks) -> {
                    callbacksRef.set(callbacks);
                    return new TransportSession() {
                        /**
                         * Records inbound delivery with epoch and UTF-8 text.
                         *
                         * @param epEpoch physical epoch
                         * @param bytes inbound bytes
                         */
                        @Override
                        public void receive(long epEpoch, ByteBuffer bytes) {
                            byte[] copy = new byte[bytes.remaining()];
                            bytes.duplicate().get(copy);
                            events.add("receive:" + epEpoch + ":" + new String(copy, StandardCharsets.UTF_8));
                        }

                        /**
                         * No-op refresh.
                         *
                         * @param epEpoch epoch
                         * @param identity identity
                         * @return completed stage
                         */
                        @Override
                        public CompletionStage<Void> refresh(long epEpoch, HubIdentity identity) {
                            return CompletableFuture.completedStage(null);
                        }

                        /**
                         * Records detach and injects an immediate replacement fragment BEFORE {@code resume} runs.
                         *
                         * @param epEpoch detached old epoch
                         */
                        @Override
                        public void detach(long epEpoch) {
                            events.add("detach:" + epEpoch);
                            ScriptedExchange rep = replacementRef.get();
                            if (rep != null) {
                                rep.socketListener()
                                        .onFragment(
                                                Format.TEXT,
                                                ByteBuffer.wrap("EARLY_SEQ".getBytes(StandardCharsets.UTF_8)),
                                                true);
                            }
                        }

                        /**
                         * Records resume and returns an incomplete stage to prove delivery happens immediately after
                         * {@code resume} returns without waiting for replay completion.
                         *
                         * @param newEpoch newly installed epoch
                         * @param newWriter fresh writer
                         * @return incomplete resume stage
                         */
                        @Override
                        public CompletionStage<Void> resume(long newEpoch, TransportOutput newWriter) {
                            events.add("resume:" + newEpoch);
                            return delayedResumeStage;
                        }

                        /**
                         * Marks session closed.
                         *
                         * @param cause end cause
                         * @return completed stage
                         */
                        @Override
                        public CompletionStage<Void> end(TransportEndCause cause) {
                            callbacks.onSessionClosed();
                            return CompletableFuture.completedStage(null);
                        }
                    };
                };

        EndpointDescriptor ep = endpoint("/chat", allowAllAccess(), true, false, false);
        TransportEngine engine = createEngine(List.of(ep), customFactory, clock, scheduler, entropy);
        HubIdentity alice = authIdentity("alice", "t1", "u-alice", Map.of(), null);

        ScriptedExchange neg = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/chat/negotiate",
                Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("true")),
                Map.of(),
                true,
                false,
                alice));
        await(engine.handle(neg));
        String tok = extractJsonString(neg.bodyUtf8(), "connectionToken");

        ScriptedExchange ws1 = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(tok)), Map.of(), true, true, alice));
        engine.handle(ws1);
        callbacksRef.get().onHandshakeAccepted(1L, "json", 2, Format.TEXT, true);

        ScriptedExchange ws2 = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(tok)), Map.of(), true, true, alice));
        replacementRef.set(ws2);
        engine.handle(ws2);

        // Even while delayedResumeStage is still pending, order MUST be detach:1 -> resume:2 -> receive:2:EARLY_SEQ!
        assertFalse(delayedResumeStage.isDone());
        assertEquals(List.of("detach:1", "resume:2", "receive:2:EARLY_SEQ"), events);
        delayedResumeStage.complete(null);

        await(engine.shutdown());
        assertEquals(0, engine.snapshot().permitsInUse());
    }

    /**
     * Verifies Finding 4: after a physical peer WebSocket {@code onClose}, a subsequent
     * {@code onSessionClosing(ServerClose(closeFrame))} MUST NOT write any Hub Close frame onto the socket.
     */
    @Test
    void finding4PeerWsCloseNeverFollowedByHubCloseWrite() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        FramedPayload hubClose = FramedPayload.copyOf("{\"type\":7}\u001e".getBytes(StandardCharsets.UTF_8));

        SessionFactory customFactory =
                (ep, id, connId, epoch, kind, stateful, writer, callbacks) -> new TransportSession() {
                    /**
                     * No-op receive.
                     *
                     * @param epEpoch epoch
                     * @param bytes bytes
                     */
                    @Override
                    public void receive(long epEpoch, ByteBuffer bytes) {}

                    /**
                     * No-op refresh.
                     *
                     * @param epEpoch epoch
                     * @param identity identity
                     * @return completed stage
                     */
                    @Override
                    public CompletionStage<Void> refresh(long epEpoch, HubIdentity identity) {
                        return CompletableFuture.completedStage(null);
                    }

                    /**
                     * No-op detach.
                     *
                     * @param epEpoch epoch
                     */
                    @Override
                    public void detach(long epEpoch) {}

                    /**
                     * No-op resume.
                     *
                     * @param newEpoch epoch
                     * @param newWriter writer
                     * @return completed stage
                     */
                    @Override
                    public CompletionStage<Void> resume(long newEpoch, TransportOutput newWriter) {
                        return CompletableFuture.completedStage(null);
                    }

                    /**
                     * Simulates a session calling {@code onSessionClosing(ServerClose(hubClose))} on peer close.
                     *
                     * @param cause end cause
                     * @return closing stage
                     */
                    @Override
                    public CompletionStage<Void> end(TransportEndCause cause) {
                        return callbacks
                                .onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(hubClose), true, false))
                                .thenRun(callbacks::onSessionClosed);
                    }
                };

        EndpointDescriptor ep = endpoint("/ws", allowAllAccess(), false, false, false);
        TransportEngine engine = createEngine(List.of(ep), customFactory, clock, scheduler, entropy);

        ScriptedExchange ws = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/ws", Map.of(), Map.of(), true, true, HubIdentity.anonymous()));
        CompletableFuture<Void> wsStage = engine.handle(ws).toCompletableFuture();

        ws.socketListener().onClose(1000, "peer closing");
        assertTrue(wsStage.isDone());
        assertEquals(0, ws.socketWriter().sentFrames().size(), "No Hub frame may be written after peer WS close");
        assertEquals(1000, ws.socketWriter().closeCode());
        assertEquals(0, engine.snapshot().permitsInUse());
    }

    /**
     * Verifies Finding 5: (a) a {@code queuedSuccessor} promoted to {@code drainReservedReader} during HTTP-11 sealing
     * cleans up cleanly on disconnect so a later GET can claim the batch (and anonymous v0 discards immediately), and
     * (b) {@code onSessionClosing} completes immediately even when an {@code immediateWinner} write is still stalled.
     */
    @Test
    void finding5PromotedSuccessorDisconnectAndDecoupledImmediateWinnerHandoff() {
        ManualClock clock = new ManualClock();
        DeterministicScheduler scheduler = new DeterministicScheduler(clock);
        ScriptedEntropy entropy = new ScriptedEntropy();
        RecordingSessionFactory factory = new RecordingSessionFactory();
        EndpointDescriptor ep = endpoint("/lp", allowAllAccess(), false, false, false);
        TransportEngine engine = createEngine(List.of(ep), factory, clock, scheduler, entropy);

        HubIdentity alice = authIdentity("alice", "t1", "u-alice", Map.of(), null);
        FramedPayload closeFrame = FramedPayload.copyOf("{\"type\":7}\u001e".getBytes(StandardCharsets.UTF_8));

        // 5a: Authenticated v1: queuedSuccessor promoted to drainReservedReader disconnects before earlier write finishes
        ScriptedExchange neg1 = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/lp/negotiate",
                Map.of("negotiateversion", List.of("1")),
                Map.of(),
                true,
                false,
                alice));
        await(engine.handle(neg1));
        String tok1 = extractJsonString(neg1.bodyUtf8(), "connectionToken");
        await(engine.handle(new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/lp", Map.of("id", List.of(tok1)), Map.of(), true, false, alice))));
        RecordingSession s1 = factory.last();

        ScriptedExchange earlierPoll = new ScriptedExchange(new TransportRequest(
                        "GET", "HTTP/1.1", "/lp", Map.of("id", List.of(tok1)), Map.of(), true, false, alice))
                .withDelayWrites(true);
        CompletableFuture<Void> earlierStage = engine.handle(earlierPoll).toCompletableFuture();
        await(s1.writer().send(Format.TEXT, FramedPayload.copyOf("OLD\u001e".getBytes(StandardCharsets.UTF_8))));

        ScriptedExchange promotedSuccessor = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/lp", Map.of("id", List.of(tok1)), Map.of(), true, false, alice));
        CompletableFuture<Void> promotedStage = engine.handle(promotedSuccessor).toCompletableFuture();

        // Seal while earlierPoll is writing -> promotes promotedSuccessor -> drainReservedReader
        await(s1.callbacks.onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, true)));
        s1.callbacks.onSessionClosed();

        // Promoted successor disconnects -> must clear drainReservedReader and settle promotedStage!
        promotedSuccessor.triggerDisconnect();
        assertTrue(promotedStage.isDone());

        // Complete earlierPoll -> new GET is NOT blocked with 409 and claims the sealed Close batch!
        assertTrue(earlierPoll.completeNextWrite());
        assertTrue(earlierStage.isDone());
        ScriptedExchange freshWinner = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/lp", Map.of("id", List.of(tok1)), Map.of(), true, false, alice));
        await(engine.handle(freshWinner));
        assertEquals(200, freshWinner.status());
        assertEquals("{\"type\":7}\u001e", freshWinner.bodyUtf8());
        assertEquals(0, engine.snapshot().permitsInUse());

        // 5b: Decoupled onSessionClosing when immediateWinner write is stalled
        ScriptedExchange neg2 = new ScriptedExchange(new TransportRequest(
                "POST",
                "HTTP/1.1",
                "/lp/negotiate",
                Map.of("negotiateversion", List.of("1")),
                Map.of(),
                true,
                false,
                alice));
        await(engine.handle(neg2));
        String tok2 = extractJsonString(neg2.bodyUtf8(), "connectionToken");
        await(engine.handle(new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/lp", Map.of("id", List.of(tok2)), Map.of(), true, false, alice))));
        RecordingSession s2 = factory.last();

        ScriptedExchange waitingPoll = new ScriptedExchange(new TransportRequest(
                        "GET", "HTTP/1.1", "/lp", Map.of("id", List.of(tok2)), Map.of(), true, false, alice))
                .withDelayWrites(true);
        CompletableFuture<Void> waitingStage = engine.handle(waitingPoll).toCompletableFuture();

        CompletableFuture<Void> closingStage = s2.callbacks
                .onSessionClosing(new TerminalHandoff.ServerClose(Optional.of(closeFrame), true, true))
                .toCompletableFuture();
        // onSessionClosing completes IMMEDIATELY even while waitingPoll's write is still stalled!
        assertTrue(closingStage.isDone(), "Session cleanup must complete independently of final LP GET write");
        assertFalse(waitingStage.isDone());
        s2.callbacks.onSessionClosed();
        assertEquals(1, engine.snapshot().permitsInUse(), "Permit held until final LP GET finishes writing");

        assertTrue(waitingPoll.completeNextWrite());
        assertTrue(waitingStage.isDone());
        assertEquals(200, waitingPoll.status());
        assertEquals("{\"type\":7}\u001e", waitingPoll.bodyUtf8());
        assertEquals(0, engine.snapshot().permitsInUse());
        assertEquals(0L, engine.snapshot().queuedOutboundBytes());
        assertEquals(0, engine.snapshot().scheduledTimers());
    }
}
