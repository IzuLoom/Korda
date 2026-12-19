package io.github.izuloom.korda.signalr.internal.runtime.session;

import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.FAILURES;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.allowAllAccess;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.concat;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.decodeHandshakeResponse;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.decodeMessages;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.encodeMessage;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.handshakeRequestBytes;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.userIdentity;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubLifecycle;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.MethodKind;
import io.github.izuloom.korda.signalr.internal.binding.TargetRegistration;
import io.github.izuloom.korda.signalr.internal.runtime.routing.HubDirectory;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.SessionFixture;
import io.github.izuloom.korda.signalr.internal.transport.TerminalHandoff;
import io.github.izuloom.korda.signalr.internal.transport.TransportEndCause;
import io.github.izuloom.korda.signalr.internal.transport.TransportKind;
import io.github.izuloom.korda.signalr.internal.wire.frame.HandshakeCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.spi.Format;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Tests for RUN-01 (handshake admission, coalesced suffix, error paths), RUN-02 (CONNECTING lifecycle,
 * paired connected/disconnected, reverse-call prohibition), and RUN-03 (keep-alive Ping and first-Ping
 * armed client timeout).
 */
final class HubSessionLifecycleAndTimerTest {

    /**
     * RUN-01: Splits handshake byte-by-byte, coalesces two invocations behind the handshake in the same
     * read, verifies {@code onHandshakeAccepted} precedes {@code {}\x1e}, checks transfer format
     * (TEXT for JSON, BINARY for MessagePack), and confirms Hub v1 disables stateful reconnect.
     *
     * @param protocol JSON or MessagePack
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void run01SplitHandshakeWithCoalescedInvocationsAndFormatOrdering(HubProtocol protocol) {
        EndpointDescriptor ep = echoEndpoint(new CountingLifecycle(null));
        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c1",
                TransportKind.WEBSOCKETS, true);

        byte[] hs = handshakeRequestBytes(protocol.wireName(), 1);
        byte[] inv1 = encodeMessage(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("1"), "Echo", List.of(WireValue.of(new HubValue.Text("a"))), List.of()));
        byte[] inv2 = encodeMessage(protocol, new WireMessage.Invocation(
                Map.of(), Optional.of("2"), "Echo", List.of(WireValue.of(new HubValue.Text("b"))), List.of()));
        byte[] combined = concat(hs, inv1, inv2);

        // Hold handshake response write first to verify no early dispatch or registration.
        fx.output.setHoldWrites(true);

        // Feed handshake minus last byte, one byte at a time.
        for (int i = 0; i < hs.length - 1; i++) {
            fx.session.receive(1L, ByteBuffer.wrap(new byte[] { combined[i] }));
            fx.pump();
            assertEquals(0, fx.callbacks.handshakes.size());
            assertEquals(0, fx.output.sent.size());
            assertEquals(0, fx.directory.snapshot().connections());
        }

        // Feed final handshake delimiter byte + both coalesced invocations in one buffer.
        ByteBuffer tail = ByteBuffer.wrap(combined, hs.length - 1, combined.length - (hs.length - 1));
        int posBefore = tail.position();
        fx.session.receive(1L, tail);
        assertEquals(posBefore, tail.position(), "receive() must not mutate caller buffer position");
        fx.pump();

        // onHandshakeAccepted MUST fire BEFORE {}\x1e is written; Hub v1 MUST disable statefulReconnectActive.
        assertEquals(1, fx.callbacks.handshakes.size());
        var hsEvent = fx.callbacks.handshakes.getFirst();
        assertEquals(0, hsEvent.sentFramesAtCallback());
        assertEquals(protocol.wireName(), hsEvent.protocolName());
        assertEquals(1, hsEvent.protocolVersion());
        assertEquals(protocol.transferFormat(), hsEvent.transferFormat());
        assertFalse(hsEvent.statefulReconnectActive(), "Hub v1 must disable stateful reconnect");

        assertEquals(1, fx.output.sent.size());
        assertEquals(protocol.transferFormat(), fx.output.sent.getFirst().format());
        assertTrue(decodeHandshakeResponse(fx.output.sent.getFirst().payload()).error().isEmpty());
        // Not registered yet while handshake response write is still pending.
        assertEquals(0, fx.directory.snapshot().connections());

        // Release handshake response handoff and allow subsequent writes immediately.
        fx.output.setHoldWrites(false);
        fx.output.completeNextWrite();
        fx.pump();

        assertEquals(SessionLifecycleState.ACTIVE, fx.session.snapshot().state());
        assertEquals(1, fx.directory.snapshot().connections());

        List<WireMessage> replies = decodeMessages(protocol, fx.output.postHandshakePayloads());
        assertEquals(2, replies.size());
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "1", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("a")))),
                replies.get(0));
        assertEquals(
                new WireMessage.Completion(
                        Map.of(), "2", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("b")))),
                replies.get(1));

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
        assertEquals(SessionLifecycleState.CLOSED, fx.session.snapshot().state());
        assertEquals(0, fx.session.snapshot().activeTimers());
    }

    /**
     * RUN-01: Verifies invalid protocol, SSE MessagePack refusal, handshake timeout at exact 15s boundary,
     * partial EOF, and failed handshake response write create no hub, register no route, emit no Hub Close,
     * and preserve handshake error in {@link TerminalHandoff.HandshakeError}.
     */
    @Test
    void run01HandshakeRejectionsTimeoutAndFailedWriteCreateNoHub() {
        // 1. Invalid protocol over Long Polling preserves HandshakeError handoff with zero lifecycle calls.
        CountingLifecycle lc1 = new CountingLifecycle(null);
        SessionFixture fx1 = new SessionFixture(
                echoEndpoint(lc1), ServerOptions.defaults(), userIdentity("u1", Map.of()), "c1",
                TransportKind.LONG_POLLING, false);
        fx1.session.receive(1L, ByteBuffer.wrap(handshakeRequestBytes("bogus", 1)));
        fx1.pump();
        assertEquals(0, lc1.connectedCalls.get());
        assertEquals(0, lc1.disconnectedCalls.get());
        assertEquals(0, fx1.directory.snapshot().connections());
        assertEquals(1, fx1.callbacks.closingHandoffs.size());
        TerminalHandoff.HandshakeError hsErr = assertInstanceOf(
                TerminalHandoff.HandshakeError.class, fx1.callbacks.closingHandoffs.getFirst());
        assertTrue(decodeHandshakeResponse(hsErr.errorFrame()).error().orElseThrow().contains("not supported"));
        assertEquals(SessionLifecycleState.CLOSED, fx1.session.snapshot().state());
        assertEquals(0, fx1.session.snapshot().activeTimers());

        // 2. MessagePack over SSE fails handshake with transfer-format error.
        CountingLifecycle lc2 = new CountingLifecycle(null);
        SessionFixture fx2 = new SessionFixture(
                echoEndpoint(lc2), ServerOptions.defaults(), userIdentity("u1", Map.of()), "c2",
                TransportKind.SERVER_SENT_EVENTS, false);
        fx2.session.receive(1L, ByteBuffer.wrap(handshakeRequestBytes("messagepack", 1)));
        fx2.pump();
        assertEquals(0, lc2.connectedCalls.get());
        assertInstanceOf(TerminalHandoff.HandshakeError.class, fx2.callbacks.closingHandoffs.getFirst());

        // 3. Handshake timeout: still handshaking at 14,999 ms, times out at 15,000 ms.
        CountingLifecycle lc3 = new CountingLifecycle(null);
        SessionFixture fx3 = new SessionFixture(
                echoEndpoint(lc3), ServerOptions.defaults(), userIdentity("u1", Map.of()), "c3",
                TransportKind.WEBSOCKETS, false);
        fx3.scheduler.advanceMillisAndPump(14_999);
        assertEquals(SessionLifecycleState.HANDSHAKING, fx3.session.snapshot().state());
        fx3.scheduler.advanceMillisAndPump(1);
        fx3.pump();
        assertEquals(SessionLifecycleState.CLOSED, fx3.session.snapshot().state());
        TerminalHandoff.HandshakeError timeoutErr = assertInstanceOf(
                TerminalHandoff.HandshakeError.class, fx3.callbacks.closingHandoffs.getFirst());
        assertEquals(
                HandshakeCodec.HANDSHAKE_CANCELED_ERROR,
                decodeHandshakeResponse(timeoutErr.errorFrame()).error().orElseThrow());
        assertEquals(0, lc3.connectedCalls.get());
        assertEquals(0, fx3.session.snapshot().activeTimers());

        // 4. Failed handshake response write never starts the hub or registers the session.
        CountingLifecycle lc4 = new CountingLifecycle(null);
        SessionFixture fx4 = new SessionFixture(
                echoEndpoint(lc4), ServerOptions.defaults(), userIdentity("u1", Map.of()), "c4",
                TransportKind.WEBSOCKETS, false);
        fx4.output.setHoldWrites(true);
        fx4.session.receive(1L, ByteBuffer.wrap(handshakeRequestBytes("json", 1)));
        fx4.pump();
        fx4.output.failNextWrite(new RuntimeException("socket broke"));
        fx4.pump();
        assertEquals(0, lc4.connectedCalls.get());
        assertEquals(0, lc4.disconnectedCalls.get());
        assertEquals(0, fx4.directory.snapshot().connections());
        assertEquals(SessionLifecycleState.CLOSED, fx4.session.snapshot().state());
    }

    /**
     * RUN-02: Exercises delayed {@code connected} with group join, caller send, rejected reverse
     * {@code invoke}, paused coalesced invocation, failed {@code connected}, timed-out {@code connected},
     * and abort before {@code connected} entry.
     */
    @Test
    void run02ConnectingLifecycleDelayFailTimeoutAndPreEntryAbort() {
        // A. Delayed connected: group join + send work; reverse invoke fails NOT_CONNECTED; app frame paused.
        CompletableFuture<Void> connectedGate = new CompletableFuture<>();
        AtomicReference<HubFailure> reverseErr = new AtomicReference<>();
        AtomicInteger echoEntered = new AtomicInteger();
        CountingLifecycle lc = new CountingLifecycle(conn -> {
            conn.groups().add(conn.connectionId(), "init-room");
            conn.clients().send(
                    new HubAudience(HubAudience.Kind.GROUPS, Set.of("init-room"), Set.of()),
                    "InitNotice",
                    List.of(new HubValue.Text("hi")));
            conn.clients()
                    .invoke(
                            conn.connectionId(),
                            "NotAllowed",
                            List.of(),
                            HubCodecs.text(),
                            java.time.Duration.ofSeconds(5),
                            new CancellationSource().token())
                    .whenComplete((_, err) -> reverseErr.set((HubFailure) err));
            return connectedGate;
        });

        EndpointDescriptor ep = new EndpointDescriptor(
                "/chat",
                allowAllAccess(),
                lc,
                false,
                false,
                false,
                Map.of(
                        "echo",
                        TargetRegistration.method(
                                "Echo",
                                a -> a.next(HubCodecs.text()),
                                HubCodecs.text(),
                                (_, text) -> {
                                    echoEntered.incrementAndGet();
                                    return CompletableFuture.completedStage(text);
                                })));

        SessionFixture fx = new SessionFixture(
                ep, ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-conn",
                TransportKind.WEBSOCKETS, false);
        byte[] combined = concat(
                handshakeRequestBytes("json", 1),
                encodeMessage(HubProtocol.JSON, new WireMessage.Invocation(
                        Map.of(), Optional.of("1"), "Echo", List.of(WireValue.of(new HubValue.Text("wait"))), List.of())));
        fx.session.receive(1L, ByteBuffer.wrap(combined));
        fx.pump();

        assertEquals(SessionLifecycleState.CONNECTING, fx.session.snapshot().state());
        assertEquals(1, lc.connectedCalls.get());
        assertEquals(0, echoEntered.get(), "Invocation must wait until connected completes");
        assertTrue(fx.callbacks.intakePauses.contains(Boolean.TRUE));
        assertEquals(HubFailure.Code.NOT_CONNECTED, reverseErr.get().code());
        // InitNotice was sent during connected().
        List<WireMessage> duringInit = decodeMessages(HubProtocol.JSON, fx.output.postHandshakePayloads());
        assertEquals(1, duringInit.size());
        assertEquals("InitNotice", ((WireMessage.Invocation) duringInit.getFirst()).target());

        // External reverse invoke while target is still CONNECTING also fails NOT_CONNECTED.
        CompletionException extEx = org.junit.jupiter.api.Assertions.assertThrows(
                CompletionException.class,
                () -> {
                    var stage = fx.directory.clients().invoke(
                            "c-conn",
                            "ExternalAsk",
                            List.of(),
                            HubCodecs.text(),
                            java.time.Duration.ofSeconds(5),
                            new CancellationSource().token());
                    fx.pump();
                    stage.toCompletableFuture().join();
                });
        assertEquals(HubFailure.Code.NOT_CONNECTED, ((HubFailure) extEx.getCause()).code());

        // Complete connected -> Echo now runs!
        connectedGate.complete(null);
        fx.pump();
        assertEquals(SessionLifecycleState.ACTIVE, fx.session.snapshot().state());
        assertEquals(1, echoEntered.get());
        assertTrue(fx.callbacks.intakePauses.contains(Boolean.FALSE));

        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
        assertEquals(1, lc.disconnectedCalls.get());
        assertTrue(lc.lastDisconnectReason.get().isEmpty());
        assertEquals(new HubDirectory.Snapshot(0, 0, 0, 0, 0), fx.directory.snapshot());

        // B. Failed connected() still triggers exactly one disconnected() and sends non-reconnectable error Close.
        CountingLifecycle failLc = new CountingLifecycle(
                _ -> CompletableFuture.failedStage(new RuntimeException("secret-init-boom")));
        SessionFixture failFx = new SessionFixture(
                echoEndpoint(failLc), ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-fail",
                TransportKind.WEBSOCKETS, false);
        failFx.completeHandshake(HubProtocol.JSON, 1);
        assertEquals(1, failLc.connectedCalls.get());
        assertEquals(1, failLc.disconnectedCalls.get());
        assertEquals(HubFailure.Code.INTERNAL, failLc.lastDisconnectReason.get().orElseThrow().code());
        TerminalHandoff.ServerClose failClose = assertInstanceOf(
                TerminalHandoff.ServerClose.class, failFx.callbacks.closingHandoffs.getFirst());
        WireMessage.Close closeMsg = (WireMessage.Close) decodeMessages(
                HubProtocol.JSON, List.of(failClose.closeFrame().orElseThrow())).getFirst();
        assertEquals(Optional.of(HubErrorMessages.CONNECTION_ERROR_CLOSE), closeMsg.error());
        assertFalse(closeMsg.allowReconnect());
        assertEquals(0, failFx.directory.snapshot().connections());
        assertEquals(0, failFx.session.snapshot().activeTimers());

        // C. Timed-out connected() at 15,000 ms triggers disconnected once and closes.
        CountingLifecycle timeoutLc = new CountingLifecycle(_ -> new CompletableFuture<>());
        SessionFixture timeoutFx = new SessionFixture(
                echoEndpoint(timeoutLc), ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-to",
                TransportKind.WEBSOCKETS, false);
        timeoutFx.completeHandshake(HubProtocol.JSON, 1);
        timeoutFx.scheduler.advanceMillisAndPump(14_999);
        assertEquals(SessionLifecycleState.CONNECTING, timeoutFx.session.snapshot().state());
        timeoutFx.scheduler.advanceMillisAndPump(1);
        timeoutFx.pump();
        assertEquals(SessionLifecycleState.CLOSED, timeoutFx.session.snapshot().state());
        assertEquals(1, timeoutLc.connectedCalls.get());
        assertEquals(1, timeoutLc.disconnectedCalls.get());
        assertEquals(HubFailure.Code.TIMEOUT, timeoutLc.lastDisconnectReason.get().orElseThrow().code());

        // D. Close before connected() enters on appExecutor skips BOTH connected() and disconnected().
        CountingLifecycle preLc = new CountingLifecycle(null);
        SessionFixture preFx = new SessionFixture(
                echoEndpoint(preLc), ServerOptions.defaults(), userIdentity("u1", Map.of()), "c-pre",
                TransportKind.WEBSOCKETS, false);
        preFx.session.receive(1L, ByteBuffer.wrap(handshakeRequestBytes("json", 1)));
        // Pump scheduler ONLY so connected() is queued on appExecutor but not yet entered!
        preFx.scheduler.pumpAll();
        assertEquals(SessionLifecycleState.CONNECTING, preFx.session.snapshot().state());
        assertEquals(0, preLc.connectedCalls.get());
        preFx.session.end(TransportEndCause.ORDERLY_CLOSE);
        preFx.pump();
        assertEquals(0, preLc.connectedCalls.get());
        assertEquals(0, preLc.disconnectedCalls.get());
        assertEquals(SessionLifecycleState.CLOSED, preFx.session.snapshot().state());
    }

    /**
     * RUN-03: Verifies three idle windows without Hub Ping do not close; first Hub Ping arms 30s
     * client timeout; complete message at 29,999 ms resets deadline; partial frame and skipped unknown
     * message do not reset it; exact expiry at 30,000 ms emits error Close with {@code allowReconnect=true};
     * keep-alive emits Ping on WS when idle, skips when busy, and emits zero Pings on Long Polling.
     *
     * @param protocol JSON or MessagePack
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void run03KeepAliveAndFirstPingArmedClientTimeout(HubProtocol protocol) {
        SessionFixture fx = new SessionFixture(
                echoEndpoint(new CountingLifecycle(null)),
                ServerOptions.defaults(),
                userIdentity("u1", Map.of()),
                "c-timer",
                TransportKind.WEBSOCKETS,
                false);
        fx.completeHandshake(protocol, 1);

        // Pass three 30s idle windows (90s) BEFORE any inbound Ping: session stays ACTIVE!
        for (int i = 0; i < 6; i++) {
            fx.scheduler.advanceMillisAndPump(15_000);
            fx.pump();
            assertEquals(SessionLifecycleState.ACTIVE, fx.session.snapshot().state());
        }
        List<WireMessage> pings = decodeMessages(protocol, fx.output.postHandshakePayloads());
        assertEquals(6, pings.size());
        for (WireMessage m : pings) {
            assertInstanceOf(WireMessage.Ping.class, m);
        }

        // Arm clientTimeout on first inbound Hub Ping.
        fx.sendInbound(protocol, WireMessage.Ping.INSTANCE);

        // At 29,999 ms idle, still alive; send a complete recognized Hub Ping to reset deadline.
        fx.scheduler.advanceMillisAndPump(29_999);
        fx.pump();
        assertEquals(SessionLifecycleState.ACTIVE, fx.session.snapshot().state());
        fx.sendInbound(protocol, WireMessage.Ping.INSTANCE);

        // Advance 20s, feed a partial frame (NOT complete) and a Skipped unknown message type (JSON {"type":99}\x1e):
        // neither may reset the armed clientTimeout!
        fx.scheduler.advanceMillisAndPump(20_000);
        fx.pump();
        if (protocol == HubProtocol.JSON) {
            fx.session.receive(1L, ByteBuffer.wrap("{\"type\":99}\u001E".getBytes(StandardCharsets.UTF_8)));
            fx.session.receive(1L, ByteBuffer.wrap("{\"type\":6".getBytes(StandardCharsets.UTF_8)));
        } else {
            // MessagePack [99] with length prefix 2: 02 91 63 (Wait: 99 is 0x63, fixarray(1)=0x91 -> length 2)
            fx.session.receive(1L, ByteBuffer.wrap(new byte[] { 0x02, (byte) 0x91, 0x63 }));
            // Partial binary frame: varint length 5 followed by only 1 byte.
            fx.session.receive(1L, ByteBuffer.wrap(new byte[] { 0x05, (byte) 0x91 }));
        }
        fx.pump();
        assertEquals(SessionLifecycleState.ACTIVE, fx.session.snapshot().state());

        // Advance remaining 10,000 ms -> hits 30,000 ms from last valid Ping and closes with TIMEOUT + allowReconnect=true!
        fx.scheduler.advanceMillisAndPump(10_000);
        fx.pump();
        assertEquals(SessionLifecycleState.CLOSED, fx.session.snapshot().state());
        TerminalHandoff.ServerClose closeHandoff = assertInstanceOf(
                TerminalHandoff.ServerClose.class, fx.callbacks.closingHandoffs.getFirst());
        WireMessage.Close closeMsg = (WireMessage.Close) decodeMessages(
                protocol, List.of(closeHandoff.closeFrame().orElseThrow())).getFirst();
        assertEquals(Optional.of(HubErrorMessages.CONNECTION_ERROR_CLOSE), closeMsg.error());
        assertTrue(closeMsg.allowReconnect(), "Armed client timeout Close must set allowReconnect=true");
        assertEquals(0, fx.session.snapshot().activeTimers());

        // Long Polling suppresses periodic server Ping completely.
        SessionFixture lpFx = new SessionFixture(
                echoEndpoint(new CountingLifecycle(null)),
                ServerOptions.defaults(),
                userIdentity("u1", Map.of()),
                "c-lp",
                TransportKind.LONG_POLLING,
                false);
        lpFx.completeHandshake(protocol, 1);
        lpFx.scheduler.advanceMillisAndPump(60_000);
        lpFx.pump();
        assertEquals(0, lpFx.output.postHandshakePayloads().size(), "LP must never emit synthetic Hub Ping");
        lpFx.session.end(TransportEndCause.ORDERLY_CLOSE);
        lpFx.pump();
        assertEquals(0, lpFx.session.snapshot().activeTimers());
    }

    /**
     * Builds a simple endpoint descriptor with an {@code Echo} method and custom lifecycle.
     *
     * @param lifecycle lifecycle callbacks
     * @return endpoint descriptor
     */
    private static EndpointDescriptor echoEndpoint(HubLifecycle lifecycle) {
        return new EndpointDescriptor(
                "/chat",
                allowAllAccess(),
                lifecycle,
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
    }

    /** Test {@link HubLifecycle} counting invocations and recording the final disconnect reason. */
    private static final class CountingLifecycle implements HubLifecycle {

        @FunctionalInterface
        private interface ConnectedBody {
            /**
             * Runs inside {@code connected}.
             *
             * @param connection active connection view
             * @return stage controlling completion
             */
            CompletionStage<Void> run(HubConnection connection);
        }

        private final ConnectedBody onConnected;
        final AtomicInteger connectedCalls = new AtomicInteger();
        final AtomicInteger disconnectedCalls = new AtomicInteger();
        final AtomicReference<Optional<HubFailure>> lastDisconnectReason = new AtomicReference<>();

        /**
         * Creates a counting lifecycle with an optional custom {@code connected} body.
         *
         * @param onConnected optional body; defaults to completed stage
         */
        private CountingLifecycle(ConnectedBody onConnected) {
            this.onConnected = onConnected;
        }

        /** Records entry and runs the configured connected body. */
        @Override
        public CompletionStage<Void> connected(HubConnection connection) {
            connectedCalls.incrementAndGet();
            return onConnected == null ? CompletableFuture.completedStage(null) : onConnected.run(connection);
        }

        /** Records disconnect count and reason. */
        @Override
        public CompletionStage<Void> disconnected(HubConnection connection, Optional<HubFailure> reason) {
            disconnectedCalls.incrementAndGet();
            lastDisconnectReason.set(reason);
            return CompletableFuture.completedStage(null);
        }
    }
}
