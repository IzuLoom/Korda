package io.github.izuloom.korda.signalr.internal.runtime.session;

import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.FAILURES;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.allowAllAccess;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.decodeMessages;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.encodeMessage;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.handshakeRequestBytes;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.userIdentity;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.binding.EndpointCatalog;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.TargetRegistration;
import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import io.github.izuloom.korda.signalr.internal.runtime.routing.HubDirectory;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.ManualClock;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.ManualExecutor;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.ManualScheduler;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.RecordingCallbacks;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.RecordingTransportOutput;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.SessionFixture;
import io.github.izuloom.korda.signalr.internal.transport.TransportEndCause;
import io.github.izuloom.korda.signalr.internal.transport.TransportKind;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.internal.wire.json.JsonBodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.pack.MessagePackBodyCodec;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Integration tests covering cross-connection reverse RPC parking and unwind, SR-C06 item 2 independent
 * per-connection capacity bounds (64 parked, 32 streams, 32 uploads, 64 outbound frames / 1 MiB bytes,
 * 8 MiB inbound retention), and end-to-end {@link ServerAssembly} execution over {@code TransportEngine}.
 */
final class ServerAssemblyIntegrationTest {

    /** Checks implicit renewal through the transport and session before the next handler starts. */
    @Test
    void firstCallOnReplacementSeesRenewedIdentity() {
        ManualClock clock = new ManualClock();
        ManualScheduler scheduler = new ManualScheduler(clock);
        ManualExecutor app = new ManualExecutor();
        AtomicInteger entropy = new AtomicInteger();
        List<HubIdentity> observed = new ArrayList<>();
        EndpointDescriptor endpoint = new EndpointDescriptor(
                "/chat", allowAllAccess(), ValueChecks.noOpLifecycle(), true, true, false,
                Map.of("echo", TargetRegistration.method(
                        "Echo", a -> a.next(HubCodecs.text()), HubCodecs.text(), (call, value) -> {
                            observed.add(call.identity());
                            return CompletableFuture.completedStage(value);
                        })));
        ServerAssembly server = new ServerAssembly(
                new EndpointCatalog(List.of(endpoint)), ServerOptions.defaults(), app, scheduler,
                FAILURES, clock, () -> Instant.parse("2026-12-19T12:00:00Z"),
                bytes -> java.util.Arrays.fill(bytes, (byte) entropy.incrementAndGet()));
        HubIdentity user = userIdentity("u", Map.of());
        HubIdentity renewed = new HubIdentity(true, user.issuer(), user.tenant(), user.subject(),
                user.userId(), user.claims(), Optional.of(Instant.parse("2031-01-01T00:00:00Z")));
        ScriptedExchange negotiate = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/chat/negotiate",
                Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("true")),
                Map.of(), true, false, user));
        server.handle(negotiate).toCompletableFuture().join();
        Map<String, List<String>> query = Map.of("id", List.of(extractJsonString(negotiate.bodyText(), "connectionToken")));
        ScriptedExchange initial = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", query, Map.of(), true, true, user));
        server.handle(initial);
        initial.deliverWsBytes(Format.TEXT, handshakeRequestBytes("json", 2));
        scheduler.pumpUntilIdle(app);
        initial.wsListener.onError(new IllegalStateException("socket lost"));
        scheduler.pumpUntilIdle(app);

        ScriptedExchange replacement = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", query, Map.of(), true, true, renewed));
        server.handle(replacement);
        replacement.deliverWsBytes(Format.TEXT, encodeMessage(HubProtocol.JSON, new WireMessage.Sequence(1)));
        replacement.deliverWsBytes(Format.TEXT, encodeMessage(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("1"), "Echo", List.of(WireValue.of(new HubValue.Text("hi"))), List.of())));
        scheduler.pumpUntilIdle(app);
        assertEquals(1, observed.size());
        assertEquals(renewed.expiresAt(), observed.getFirst().expiresAt());
        CompletionStage<Void> stopped = server.shutdown();
        scheduler.pumpUntilIdle(app);
        assertTrue(stopped.toCompletableFuture().isDone());
        stopped.toCompletableFuture().join();
        assertEquals(0, server.snapshot().transport().permitsInUse());
        assertEquals(0, server.snapshot().transport().scheduledTimers());
    }

    /** Verifies a replacement's first Sequence and invocation survive a still queued detach. */
    @Test
    void replacementIngressSurvivesPendingDetach() {
        for (HubProtocol protocol : HubProtocol.values()) {
            SessionFixture fx = replayFixture(protocol);
            fx.session.receive(1, ByteBuffer.wrap(new byte[] {1}));
            fx.session.detach(1);
            RecordingTransportOutput replacement = new RecordingTransportOutput();
            CompletionStage<Void> resumed = fx.session.resume(2, replacement);
            fx.session.receive(2, ByteBuffer.wrap(encodeMessage(protocol, new WireMessage.Sequence(1))));
            fx.session.receive(2, ByteBuffer.wrap(encodeMessage(protocol, new WireMessage.Invocation(
                    Map.of(), Optional.of("probe"), "Unknown", List.of(), List.of()))));
            fx.pump();

            assertTrue(resumed.toCompletableFuture().isDone());
            resumed.toCompletableFuture().join();
            List<WireMessage> messages = decodeMessages(protocol,
                    replacement.sent.stream().map(SessionTestHarness.SentFrame::payload).toList());
            assertEquals(2, messages.size(), protocol.name());
            assertEquals(new WireMessage.Sequence(1), messages.getFirst());
            assertEquals("probe", assertInstanceOf(WireMessage.Completion.class, messages.getLast()).invocationId());
            fx.session.end(TransportEndCause.ORDERLY_CLOSE);
            fx.pump();
            assertEquals(0, fx.session.snapshot().activeTimers());
        }
    }

    /**
     * Creates a resumable session with a completed version 2 handshake.
     *
     * @param protocol protocol selected by the peer
     * @return active fixture with an empty replay ledger
     */
    private static SessionFixture replayFixture(HubProtocol protocol) {
        SessionFixture fx = new SessionFixture(
                new EndpointDescriptor("/chat", allowAllAccess(), ValueChecks.noOpLifecycle(),
                        true, false, false, Map.of()),
                ServerOptions.defaults(), userIdentity("u", Map.of()), "c", TransportKind.WEBSOCKETS, true);
        fx.completeHandshake(protocol, 2);
        return fx;
    }

    /** A transport loss during an unfinished Sequence flush must permit another replacement. */
    @Test
    void lostReplayWriterDoesNotCloseTheNextEpoch() {
        SessionFixture fx = replayFixture(HubProtocol.JSON);
        fx.session.detach(1);
        fx.pump();
        RecordingTransportOutput stalled = new RecordingTransportOutput();
        stalled.setHoldWrites(true);
        CompletionStage<Void> second = fx.session.resume(2, stalled);
        fx.pump();
        assertEquals(1, stalled.pendingWrites.size());

        fx.session.detach(2);
        stalled.failNextWrite(new IllegalStateException("socket retired"));
        fx.pump();
        assertTrue(second.toCompletableFuture().isCompletedExceptionally());
        assertEquals(SessionLifecycleState.ACTIVE, fx.session.snapshot().state());
        RecordingTransportOutput replacement = new RecordingTransportOutput();
        CompletionStage<Void> third = fx.session.resume(3, replacement);
        fx.session.receive(3, ByteBuffer.wrap(encodeMessage(HubProtocol.JSON, new WireMessage.Sequence(1))));
        fx.pump();
        assertTrue(third.toCompletableFuture().isDone());
        third.toCompletableFuture().join();
        assertEquals(1, replacement.sent.size());
        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
        assertEquals(0, fx.session.snapshot().activeTimers());
        assertEquals(0, fx.session.snapshot().replayPendingEntries());
    }

    /**
     * Verifies cross-connection reverse RPC parking on target admission, unwinding of provisional park
     * reservation when the target rejects, and saturation of the 64-parked-call pool (RUN-11 + SR-C06).
     */
    @Test
    void crossConnectionReverseRpcParkingUnwindAnd64ParkedBound() {
        ManualClock clock = new ManualClock();
        ManualScheduler scheduler = new ManualScheduler(clock);
        ManualExecutor appExec = new ManualExecutor();

        EndpointDescriptor ep = new EndpointDescriptor(
                "/cross",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "askpeer",
                        TargetRegistration.method(
                                "AskPeer",
                                a -> a.next(HubCodecs.text()),
                                HubCodecs.text(),
                                (call, peerId) -> call.connection()
                                        .clients()
                                        .invoke(
                                                peerId,
                                                "PingPeer",
                                                List.of(),
                                                HubCodecs.text(),
                                                Duration.ofSeconds(5),
                                                call.cancellation()))));

        HubDirectory dir = new HubDirectory("/cross", FAILURES);
        RecordingTransportOutput outA = new RecordingTransportOutput();
        RecordingTransportOutput outB = new RecordingTransportOutput();
        HubSession sessionA = new HubSession(
                ep, dir, ServerOptions.defaults(), userIdentity("uA", Map.of()), "conn-A", 1L,
                TransportKind.WEBSOCKETS, false, outA, new RecordingCallbacks(outA),
                JsonBodyCodec.INSTANCE, MessagePackBodyCodec.INSTANCE, appExec, scheduler, FAILURES, clock, null);
        HubSession sessionB = new HubSession(
                ep, dir, ServerOptions.defaults(), userIdentity("uB", Map.of()), "conn-B", 1L,
                TransportKind.WEBSOCKETS, false, outB, new RecordingCallbacks(outB),
                JsonBodyCodec.INSTANCE, MessagePackBodyCodec.INSTANCE, appExec, scheduler, FAILURES, clock, null);

        sessionA.receive(1L, ByteBuffer.wrap(handshakeRequestBytes("json", 1)));
        sessionB.receive(1L, ByteBuffer.wrap(handshakeRequestBytes("json", 1)));
        scheduler.pumpUntilIdle(appExec);

        // 1. Target absent -> caller park reservation is never leaked and call fails cleanly.
        sessionA.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.Invocation(
                        Map.of(), Optional.of("miss"), "AskPeer",
                        List.of(WireValue.of(new HubValue.Text("absent-conn"))), List.of()))));
        scheduler.pumpUntilIdle(appExec);
        assertEquals(0, sessionA.snapshot().parkedOrdinaryCalls());
        assertEquals(0, sessionA.snapshot().activeOrdinaryCalls());

        // 2. Park 64 cross-connection calls on A targeting B (fills all 64 parked slots on A and 64 reverse on B!).
        for (int i = 0; i < HubSession.MAX_PARKED_ORDINARY_CALLS; i++) {
            sessionA.receive(1L, ByteBuffer.wrap(encodeMessage(
                    HubProtocol.JSON, new WireMessage.Invocation(
                            Map.of(), Optional.of("p" + i), "AskPeer",
                            List.of(WireValue.of(new HubValue.Text("conn-B"))), List.of()))));
            scheduler.pumpUntilIdle(appExec);
        }
        assertEquals(64, sessionA.snapshot().parkedOrdinaryCalls());
        assertEquals(0, sessionA.snapshot().activeOrdinaryCalls());
        assertEquals(64, sessionB.snapshot().pendingReverseCalls());

        // 65th call on A fails OVERLOADED before touching B!
        sessionA.receive(1L, ByteBuffer.wrap(encodeMessage(
                HubProtocol.JSON, new WireMessage.Invocation(
                        Map.of(), Optional.of("p65"), "AskPeer",
                        List.of(WireValue.of(new HubValue.Text("conn-B"))), List.of()))));
        scheduler.pumpUntilIdle(appExec);
        assertEquals(64, sessionA.snapshot().parkedOrdinaryCalls());
        assertEquals(64, sessionB.snapshot().pendingReverseCalls());

        // Complete all 64 reverse calls from B -> all 64 parked slots on A release to 0!
        for (int i = 1; i <= 64; i++) {
            sessionB.receive(1L, ByteBuffer.wrap(encodeMessage(
                    HubProtocol.JSON, new WireMessage.Completion(
                            Map.of(), "s" + i, new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("ok")))))));
        }
        scheduler.pumpUntilIdle(appExec);
        assertEquals(0, sessionA.snapshot().parkedOrdinaryCalls());
        assertEquals(0, sessionA.snapshot().activeOrdinaryCalls());
        assertEquals(0, sessionB.snapshot().pendingReverseCalls());

        sessionA.end(TransportEndCause.ORDERLY_CLOSE);
        sessionB.end(TransportEndCause.ORDERLY_CLOSE);
        scheduler.pumpUntilIdle(appExec);
    }

    /**
     * SR-C06 item 2: Exercises the remaining per-connection bounds independently below, at, and above
     * ceiling (32 streaming calls, 32 upload IDs, 64 outbound frames, 1 MiB outbound bytes, and 8 MiB
     * inbound retention) and verifies full credit restoration.
     */
    @Test
    void srC06IndependentPerConnectionStreamUploadAndByteBounds() {
        List<CompletableFuture<String>> uploadGates = new ArrayList<>();
        EndpointDescriptor ep = new EndpointDescriptor(
                "/bounds",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                false,
                false,
                false,
                Map.of(
                        "holdstream",
                        TargetRegistration.stream(
                                "HoldStream",
                                _ -> Boolean.TRUE,
                                HubCodecs.int32(),
                                // Keep outbound stream credit nonbinding so the 32-stream lane ceiling is tested independently.
                                (_, _) -> _ -> {}),
                        "twouploads",
                        TargetRegistration.method(
                                "TwoUploads",
                                a -> List.of(a.upload(HubCodecs.text()), a.upload(HubCodecs.text())),
                                HubCodecs.text(),
                                (_, _) -> {
                                    CompletableFuture<String> cf = new CompletableFuture<>();
                                    uploadGates.add(cf);
                                    return cf;
                                }),
                        "holdbig",
                        TargetRegistration.method(
                                "HoldBig",
                                a -> a.next(HubCodecs.text()),
                                HubCodecs.text(),
                                (_, _) -> new CompletableFuture<>())));

        // 1. 32 active streaming calls bound: 33rd fails with Hub is busy., cancelling 1 restores room.
        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-str",
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(HubProtocol.JSON, 1);
        for (int i = 0; i < HubSession.MAX_ACTIVE_STREAMING_CALLS; i++) {
            fx.sendInbound(HubProtocol.JSON, new WireMessage.StreamInvocation(
                    Map.of(), "st-" + i, "HoldStream", List.of(), List.of()));
        }
        assertEquals(32, fx.session.snapshot().activeStreamingCalls());
        fx.sendInbound(HubProtocol.JSON, new WireMessage.StreamInvocation(
                Map.of(), "st-over", "HoldStream", List.of(), List.of()));
        List<WireMessage> out = decodeMessages(HubProtocol.JSON, fx.output.postHandshakePayloads());
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "st-over", new WireMessage.Completion.Outcome.Error(HubErrorMessages.HUB_BUSY)),
                out.getLast());
        // Cancel one stream -> 32nd slot freed -> new stream succeeds!
        fx.sendInbound(HubProtocol.JSON, new WireMessage.CancelInvocation(Map.of(), "st-0"));
        assertEquals(31, fx.session.snapshot().activeStreamingCalls());
        fx.sendInbound(HubProtocol.JSON, new WireMessage.StreamInvocation(
                Map.of(), "st-new", "HoldStream", List.of(), List.of()));
        assertEquals(32, fx.session.snapshot().activeStreamingCalls());
        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
        assertEquals(0, fx.session.snapshot().activeStreamingCalls());

        // 2. 32 distinct upload IDs across 16 two-upload calls: 17th call (IDs 33..34) rejected atomically!
        SessionFixture upFx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-upl",
                TransportKind.WEBSOCKETS, false);
        upFx.completeHandshake(HubProtocol.JSON, 1);
        for (int i = 0; i < 16; i++) {
            upFx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                    Map.of(), Optional.of("u-" + i), "TwoUploads", List.of(), List.of("a-" + i, "b-" + i)));
        }
        assertEquals(32, upFx.session.snapshot().activeUploadStreams());
        upFx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("u-over"), "TwoUploads", List.of(), List.of("a-over", "b-over")));
        assertEquals(32, upFx.session.snapshot().activeUploadStreams());
        assertEquals(
                HubErrorMessages.HUB_BUSY,
                ((WireMessage.Completion.Outcome.Error) ((WireMessage.Completion)
                        decodeMessages(HubProtocol.JSON, upFx.output.postHandshakePayloads()).getLast()).outcome())
                        .error());
        upFx.session.end(TransportEndCause.ORDERLY_CLOSE);
        upFx.pump();
        assertEquals(0, upFx.session.snapshot().activeUploadStreams());

        // 3. 64 outbound ordinary frames & 1 MiB outbound ordinary bytes caps while writer is held.
        SessionFixture obFx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-ob",
                TransportKind.WEBSOCKETS, false);
        obFx.completeHandshake(HubProtocol.JSON, 1);
        obFx.output.setHoldWrites(true);
        HubAudience all = new HubAudience(HubAudience.Kind.ALL, Set.of(), Set.of());
        List<CompletionStage<Void>> sends = new ArrayList<>();
        for (int i = 0; i < HubSession.MAX_OUTBOUND_ORDINARY_FRAMES; i++) {
            sends.add(obFx.directory.clients().send(all, "N", List.of(new HubValue.Text("x"))));
        }
        obFx.pump();
        assertEquals(64, obFx.session.snapshot().queuedOutboundFrames());

        // 65th outbound frame rejects with OVERLOADED!
        CompletionStage<Void> overflowSend = obFx.directory.clients().send(all, "N", List.of(new HubValue.Text("x")));
        obFx.pump();
        CompletionException ex = assertThrows(CompletionException.class, () -> overflowSend.toCompletableFuture().join());
        assertEquals(HubFailure.Code.OVERLOADED, assertInstanceOf(HubFailure.class, ex.getCause()).code());

        // Drain held writes -> outbound frame & byte counts return to 0!
        obFx.output.setHoldWrites(false);
        while (!obFx.output.pendingWrites.isEmpty()) {
            obFx.output.completeNextWrite();
            obFx.pump();
        }
        for (CompletionStage<Void> s : sends) {
            s.toCompletableFuture().join();
        }
        assertEquals(0, obFx.session.snapshot().queuedOutboundFrames());
        assertEquals(0, obFx.session.snapshot().queuedOutboundBytes());

        // 1 MiB outbound bytes cap with 50 KiB payloads (20 * ~51 KiB fits, 21st exceeds 1 MiB!).
        obFx.output.setHoldWrites(true);
        String payload50k = "a".repeat(50_000);
        int admittedBig = 0;
        boolean hitByteCap = false;
        for (int i = 0; i < 30; i++) {
            CompletionStage<Void> st = obFx.directory.clients().send(all, "Big", List.of(new HubValue.Text(payload50k)));
            obFx.pump();
            if (st.toCompletableFuture().isCompletedExceptionally()) {
                hitByteCap = true;
                break;
            }
            admittedBig++;
        }
        assertTrue(hitByteCap, "1 MiB outbound byte ceiling must trigger before 64 frames");
        assertTrue(admittedBig > 0 && admittedBig < 64);
        obFx.session.end(TransportEndCause.ORDERLY_CLOSE);
        obFx.pump();
        assertEquals(0, obFx.session.snapshot().queuedOutboundBytes());

        // 4. 8 MiB inbound retention bound with 512 KiB queued calls (maxReceiveMessageBytes = 1 MiB).
        ServerOptions bigInOpts = new ServerOptions(
                Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(30),
                1_048_576, 1, 10, 100_000);
        SessionFixture inFx = new SessionFixture(
                ep, bigInOpts, userIdentity("u1", Map.of()), "c-in",
                TransportKind.WEBSOCKETS, false);
        inFx.completeHandshake(HubProtocol.JSON, 1);
        String chunk500k = "z".repeat(500_000);
        // Active call takes slot 1; then queue 500 KiB calls until 8 MiB cap triggers before 64 queued calls!
        inFx.sendInbound(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("active"), "HoldBig", List.of(WireValue.of(new HubValue.Text("h"))), List.of()));
        int queuedBig = 0;
        boolean hitInboundCap = false;
        for (int i = 0; i < 30; i++) {
            int beforeOut = inFx.output.postHandshakePayloads().size();
            byte[] rawBigFrame = ("{\"type\":1,\"invocationId\":\"b" + i
                    + "\",\"target\":\"HoldBig\",\"arguments\":[\"" + chunk500k + "\"]}\u001E")
                    .getBytes(StandardCharsets.UTF_8);
            inFx.session.receive(1L, ByteBuffer.wrap(rawBigFrame));
            inFx.pump();
            if (inFx.output.postHandshakePayloads().size() > beforeOut) {
                hitInboundCap = true;
                break;
            }
            queuedBig++;
        }
        assertTrue(hitInboundCap, "8 MiB inbound retention ceiling must trigger before 64 queued calls");
        assertTrue(queuedBig > 0 && queuedBig < 64);
        inFx.session.end(TransportEndCause.ORDERLY_CLOSE);
        inFx.pump();
        assertEquals(0, inFx.session.snapshot().retainedInboundBytes());
    }

    /**
     * End-to-end test wiring {@link ServerAssembly} directly through {@code TransportEngine}:
     * negotiates v1 with stateful reconnect, upgrades WS, performs JSON v2 handshake + Echo, closes cleanly,
     * and separately tests Long Polling handshake error drain (HTTP-11 / RUN-01), verifying all
     * transport, directory, session, and timer counters return to exact zero.
     */
    @Test
    void serverAssemblyEndToEndWebSocketAndLongPollingDrainViaTransportEngine() {
        ManualClock clock = new ManualClock();
        ManualScheduler scheduler = new ManualScheduler(clock);
        ManualExecutor appExec = new ManualExecutor();
        AtomicInteger randCounter = new AtomicInteger(1);

        EndpointDescriptor ep = new EndpointDescriptor(
                "/chat",
                allowAllAccess(),
                ValueChecks.noOpLifecycle(),
                true,
                false,
                false,
                Map.of(
                        "echo",
                        TargetRegistration.method(
                                "Echo",
                                a -> a.next(HubCodecs.text()),
                                HubCodecs.text(),
                                (_, text) -> CompletableFuture.completedStage(text))));

        ServerAssembly assembly = new ServerAssembly(
                new EndpointCatalog(List.of(ep)),
                ServerOptions.defaults(),
                appExec,
                scheduler,
                FAILURES,
                clock,
                () -> Instant.parse("2026-12-19T12:00:00Z"),
                bytes -> {
                    int n = randCounter.getAndIncrement();
                    for (int i = 0; i < bytes.length; i++) {
                        bytes[i] = (byte) (n * 31 + i);
                    }
                });

        HubIdentity user = userIdentity("userA", Map.of());

        // 1. Negotiate v1 -> WebSocket upgrade -> JSON v2 handshake -> Echo -> peer Close.
        ScriptedExchange neg = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/chat/negotiate",
                Map.of("negotiateversion", List.of("1"), "usestatefulreconnect", List.of("true")),
                Map.of(), true, false, user));
        CompletionStage<Void> negStage = assembly.handle(neg);
        scheduler.pumpUntilIdle(appExec);
        negStage.toCompletableFuture().join();
        assertEquals(200, neg.status);
        String negJson = neg.bodyText();
        assertTrue(negJson.contains("\"useStatefulReconnect\":true"));
        String token = extractJsonString(negJson, "connectionToken");

        ScriptedExchange wsEx = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat",
                Map.of("id", List.of(token)),
                Map.of(), true, true, user));
        CompletionStage<Void> wsStage = assembly.handle(wsEx);
        scheduler.pumpUntilIdle(appExec);
        assertTrue(wsEx.upgraded);

        wsEx.deliverWsBytes(Format.TEXT, handshakeRequestBytes("json", 2));
        scheduler.pumpUntilIdle(appExec);
        assertEquals(1, wsEx.wsSent.size());
        assertEquals("{}\u001E", new String(wsEx.wsSent.getFirst(), StandardCharsets.UTF_8));
        assertEquals(1, assembly.snapshot().liveSessions());

        wsEx.deliverWsBytes(Format.TEXT, encodeMessage(HubProtocol.JSON, new WireMessage.Invocation(
                Map.of(), Optional.of("1"), "Echo", List.of(WireValue.of(new HubValue.Text("hi"))), List.of())));
        scheduler.pumpUntilIdle(appExec);
        assertEquals(2, wsEx.wsSent.size());
        assertTrue(new String(wsEx.wsSent.get(1), StandardCharsets.UTF_8).contains("\"result\":\"hi\""));

        wsEx.deliverWsBytes(Format.TEXT, encodeMessage(HubProtocol.JSON, new WireMessage.Close(Optional.empty(), false)));
        scheduler.pumpUntilIdle(appExec);
        wsStage.toCompletableFuture().join();
        assertEquals(0, assembly.snapshot().liveSessions());
        assertEquals(0, assembly.snapshot().transport().permitsInUse());

        // 2. Long Polling bad handshake -> final handshake error delivered on next GET, then 404!
        ScriptedExchange lpNeg = new ScriptedExchange(new TransportRequest(
                "POST", "HTTP/1.1", "/chat/negotiate",
                Map.of("negotiateversion", List.of("1")),
                Map.of(), true, false, user));
        assembly.handle(lpNeg).toCompletableFuture().join();
        String lpToken = extractJsonString(lpNeg.bodyText(), "connectionToken");

        // Initial LP GET -> immediate empty 200.
        ScriptedExchange lpInit = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(lpToken)), Map.of(), true, false, user));
        assembly.handle(lpInit).toCompletableFuture().join();
        assertEquals(200, lpInit.status);
        assertEquals(0, lpInit.responseBytes.size());

        // POST invalid protocol handshake with no pending GET.
        ScriptedExchange lpPost = new ScriptedExchange(
                new TransportRequest("POST", "HTTP/1.1", "/chat",
                        Map.of("id", List.of(lpToken)), Map.of(), true, false, user),
                handshakeRequestBytes("nope", 1));
        CompletionStage<Void> postStage = assembly.handle(lpPost);
        scheduler.pumpUntilIdle(appExec);
        postStage.toCompletableFuture().join();
        assertEquals(200, lpPost.status);

        // Next LP GET retrieves the sealed handshake error once!
        ScriptedExchange lpFinal = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(lpToken)), Map.of(), true, false, user));
        CompletionStage<Void> finalStage = assembly.handle(lpFinal);
        scheduler.pumpUntilIdle(appExec);
        finalStage.toCompletableFuture().join();
        assertEquals(200, lpFinal.status);
        assertTrue(lpFinal.bodyText().contains("not supported"));

        // Subsequent GET sees 404.
        ScriptedExchange lpGone = new ScriptedExchange(new TransportRequest(
                "GET", "HTTP/1.1", "/chat", Map.of("id", List.of(lpToken)), Map.of(), true, false, user));
        assembly.handle(lpGone).toCompletableFuture().join();
        assertEquals(404, lpGone.status);

        // Shutdown cleanly -> zero timers, permits, directories, sessions!
        CompletionStage<Void> shut = assembly.shutdown();
        scheduler.pumpUntilIdle(appExec);
        shut.toCompletableFuture().join();
        ServerAssembly.Snapshot snap = assembly.snapshot();
        assertEquals(0, snap.liveSessions());
        assertEquals(0, snap.totalActiveTimers());
        assertEquals(0, snap.transport().permitsInUse());
        assertEquals(0, snap.transport().scheduledTimers());
        assertEquals(new HubDirectory.Snapshot(0, 0, 0, 0, 0), snap.directories().get("/chat"));
    }

    /**
     * Extracts a simple quoted JSON string field value from a compact negotiate JSON payload.
     *
     * @param json compact negotiate response JSON
     * @param field field name to extract
     * @return extracted string value
     */
    private static String extractJsonString(String json, String field) {
        String prefix = "\"" + field + "\":\"";
        int start = json.indexOf(prefix);
        assertTrue(start >= 0, "Missing field " + field + " in " + json);
        int end = json.indexOf('"', start + prefix.length());
        return json.substring(start + prefix.length(), end);
    }

    /** Minimal synchronous scripted {@link Exchange} for end-to-end {@link ServerAssembly} tests. */
    private static final class ScriptedExchange implements Exchange {

        private final TransportRequest request;
        private final byte[] requestBody;
        private final CompletableFuture<Void> disconnected = new CompletableFuture<>();
        final ByteArrayOutputStream responseBytes = new ByteArrayOutputStream();
        final List<byte[]> wsSent = new ArrayList<>();
        int status;
        Map<String, String> headers = new LinkedHashMap<>();
        boolean upgraded;
        SocketListener wsListener;

        /**
         * Creates a scripted exchange with an empty request body.
         *
         * @param request immutable transport request snapshot
         */
        private ScriptedExchange(TransportRequest request) {
            this(request, new byte[0]);
        }

        /**
         * Creates a scripted exchange with an explicit request body.
         *
         * @param request immutable transport request snapshot
         * @param requestBody raw request body octets
         */
        private ScriptedExchange(TransportRequest request, byte[] requestBody) {
            this.request = request;
            this.requestBody = requestBody;
        }

        /** Returns the response body decoded as UTF-8. */
        private String bodyText() {
            return responseBytes.toString(StandardCharsets.UTF_8);
        }

        /** Delivers one complete WebSocket fragment to the upgraded listener. */
        private void deliverWsBytes(Format format, byte[] data) {
            wsListener.onFragment(format, ByteBuffer.wrap(data).asReadOnlyBuffer(), true);
        }

        /** Returns the immutable transport request. */
        @Override
        public TransportRequest request() {
            return request;
        }

        /** Returns the configured request body immediately. */
        @Override
        public CompletionStage<ByteBuffer> readBody(int limit) {
            return CompletableFuture.completedStage(ByteBuffer.wrap(requestBody).asReadOnlyBuffer());
        }

        /** No-op read cancellation for synchronous test bodies. */
        @Override
        public void cancelRead() {}

        /** Records HTTP status and response headers. */
        @Override
        public CompletionStage<Void> start(int status, Map<String, String> headers) {
            this.status = status;
            this.headers = new LinkedHashMap<>(headers);
            return CompletableFuture.completedStage(null);
        }

        /** Appends written HTTP response bytes. */
        @Override
        public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
            ByteBuffer dup = bytes.asReadOnlyBuffer();
            byte[] copy = new byte[dup.remaining()];
            dup.get(copy);
            responseBytes.writeBytes(copy);
            return CompletableFuture.completedStage(null);
        }

        /** Upgrades to an in-memory WebSocket recording sent frames and firing {@code onOpen}. */
        @Override
        public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
            this.upgraded = true;
            this.wsListener = listener;
            SocketWriter writer = new SocketWriter() {
                /** Copies and records each sent WebSocket frame. */
                @Override
                public CompletionStage<Void> send(Format format, ByteBuffer bytes) {
                    ByteBuffer dup = bytes.asReadOnlyBuffer();
                    byte[] copy = new byte[dup.remaining()];
                    dup.get(copy);
                    wsSent.add(copy);
                    return CompletableFuture.completedStage(null);
                }

                /** Completes close immediately and signals peer close if needed. */
                @Override
                public CompletionStage<Void> close(int code, String reason) {
                    disconnected.complete(null);
                    return CompletableFuture.completedStage(null);
                }
            };
            listener.onOpen(writer);
            return CompletableFuture.completedStage(writer);
        }

        /** Returns the disconnect observation stage. */
        @Override
        public CompletionStage<Void> disconnected() {
            return disconnected.minimalCompletionStage();
        }

        /** Marks the exchange disconnected on abort. */
        @Override
        public void abort() {
            disconnected.complete(null);
        }
    }
}
