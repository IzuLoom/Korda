package io.github.izuloom.korda.device.spring.internal;

import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.spring.DeviceGateway;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.SubProtocolCapable;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * Spring {@link TextWebSocketHandler} enforcing DEV-C01 Wire v1 session sizing, one-use pending
 * ticket consumption, 5-second registration timeout, duplicate-register rejection (close 1002),
 * binary-frame rejection, serialized off-callback writes, and lease withdrawal on close.
 */
public final class SessionHandler extends TextWebSocketHandler implements SubProtocolCapable {

    /** Negotiated WebSocket subprotocol identifier for DEV-C01 Wire v1. */
    public static final String SUBPROTOCOL = "korda.device.v1";

    /** Registration timeout after HTTP 101 Upgrade in milliseconds (5 seconds). */
    public static final long REGISTER_TIMEOUT_MS = 5_000L;

    private final GatewayBindings bindings;
    private final DeviceGateway gateway;
    private final HandshakeGuard guard;
    private final ConcurrentHashMap<String, SessionState> sessions = new ConcurrentHashMap<>();

    /**
     * Creates a servlet WebSocket session handler bound to {@code bindings}, {@code gateway} and
     * {@code guard}.
     *
     * @param bindings validated immutable gateway bindings
     * @param gateway active {@link DeviceGateway} (default or host replacement)
     * @param guard handshake guard managing one-use pending upgrade tickets
     */
    public SessionHandler(GatewayBindings bindings, DeviceGateway gateway, HandshakeGuard guard) {
        this.bindings = Objects.requireNonNull(bindings, "bindings");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.guard = Objects.requireNonNull(guard, "guard");
    }

    /**
     * Advertises the single DEV-C01 Wire v1 WebSocket subprotocol {@code korda.device.v1}.
     *
     * @return singleton list containing {@code korda.device.v1}
     */
    @Override
    public List<String> getSubProtocols() {
        return List.of(SUBPROTOCOL);
    }

    /**
     * Enforces the 65536-byte text limit, atomically consumes the single pending upgrade ticket,
     * attaches a bounded {@link SerialWriter}, and starts the 5-second {@code Register} timeout.
     *
     * @param session newly established Spring WebSocket session
     * @throws Exception if closing an invalid session fails
     */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        session.setTextMessageSizeLimit(EnvelopeCodec.MAX_ENVELOPE_BYTES);
        session.setBinaryMessageSizeLimit(0);
        Object rawConnId = session.getAttributes().remove(HandshakeGuard.ATTR_CONNECTION_ID);
        session.getAttributes().remove(HandshakeGuard.ATTR_TICKET);
        if (!(rawConnId instanceof String connectionId)) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        HandshakeGuard.PendingTicket ticket = guard.consumeTicket(connectionId);
        if (ticket == null) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        SerialWriter writer = new SerialWriter(
                new SerialWriter.SessionSink() {
                    /** Sends one complete UTF-8 text message on the writer worker. */
                    @Override
                    public void sendText(String text) throws Exception {
                        session.sendMessage(new TextMessage(text));
                    }

                    /** Aborts the session when a blocking send stalls beyond 5 seconds. */
                    @Override
                    public void closeOnAbort() {
                        closeQuietly(session, CloseStatus.SESSION_NOT_RELIABLE);
                    }
                },
                bindings.workers(),
                bindings.timers(),
                () -> cleanupSession(session.getId()));
        SessionState state = new SessionState(session, connectionId, ticket, writer);
        sessions.put(session.getId(), state);
        state.registerTimeout = bindings.timers().schedule(() -> {
            if (!state.registered.get()) {
                closeQuietly(session, CloseStatus.PROTOCOL_ERROR);
                cleanupSession(session.getId());
            }
        }, REGISTER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * Copies the inbound text payload, enforces negotiated UTF-8 byte bounds, decodes strictly
     * under Jackson Core 3.1.8, and dispatches handling onto {@code kordaDeviceWorkers}.
     *
     * @param session active WebSocket session
     * @param message inbound text message
     */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        SessionState state = sessions.get(session.getId());
        if (state == null) {
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        byte[] bytes = message.getPayload().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > state.negotiatedMaxBytes) {
            closeQuietly(session, CloseStatus.TOO_BIG_TO_PROCESS);
            cleanupSession(session.getId());
            return;
        }
        EnvelopeCodec.WireFrame frame;
        try {
            frame = EnvelopeCodec.decode(bytes, state.negotiatedMaxBytes);
        } catch (IllegalArgumentException ex) {
            closeQuietly(session, CloseStatus.PROTOCOL_ERROR);
            cleanupSession(session.getId());
            return;
        }
        bindings.workers().execute(() -> processFrame(state, frame));
    }

    /**
     * Rejects binary WebSocket frames with RFC 6455 protocol error 1002.
     *
     * @param session active WebSocket session
     * @param message inbound binary message
     */
    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        closeQuietly(session, CloseStatus.PROTOCOL_ERROR);
        cleanupSession(session.getId());
    }

    /**
     * Cleans up session state, writer and authoritative lease on transport error.
     *
     * @param session active WebSocket session
     * @param exception transport error
     */
    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        closeQuietly(session, CloseStatus.SERVER_ERROR);
        cleanupSession(session.getId());
    }

    /**
     * Cleans up session state, writer and authoritative lease on connection close.
     *
     * @param session closed WebSocket session
     * @param status close status
     */
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        cleanupSession(session.getId());
    }

    /** Processes one decoded Wire v1 frame on the borrowed worker executor. */
    private void processFrame(SessionState state, EnvelopeCodec.WireFrame frame) {
        if (!state.registered.get()) {
            if (!(frame instanceof EnvelopeCodec.RegisterFrame reg)) {
                closeQuietly(state.session, CloseStatus.PROTOCOL_ERROR);
                cleanupSession(state.session.getId());
                return;
            }
            handleRegister(state, reg);
            return;
        }
        if (frame instanceof EnvelopeCodec.RegisterFrame) {
            // Duplicate Register on an established session closes with 1002.
            closeQuietly(state.session, CloseStatus.PROTOCOL_ERROR);
            cleanupSession(state.session.getId());
            return;
        }
        if (!(gateway instanceof DispatchCoordinator coordinator)) {
            return;
        }
        switch (frame) {
            case EnvelopeCodec.HeartbeatFrame hb -> coordinator.handleHeartbeat(state.connectionId, hb)
                    .whenComplete((echoBytes, err) -> {
                        if (err != null) {
                            closeQuietly(state.session, CloseStatus.POLICY_VIOLATION);
                            cleanupSession(state.session.getId());
                        } else {
                            state.writer.enqueueControl(echoBytes);
                        }
                    });
            case EnvelopeCodec.ResumeFrame resume -> {
                DispatchCoordinator.LiveSession live = coordinator.liveSession(state.connectionId);
                if (live == null) {
                    closeQuietly(state.session, CloseStatus.POLICY_VIOLATION);
                    return;
                }
                coordinator.recoveryGate()
                        .handleResume(live.principal, live.lease, live.manifest.revision(), resume, state.negotiatedMaxBytes)
                        .whenComplete((snapBytes, err) -> {
                            if (err != null) {
                                closeQuietly(state.session, CloseStatus.POLICY_VIOLATION);
                                cleanupSession(state.session.getId());
                            } else {
                                state.writer.enqueueControl(snapBytes);
                            }
                        });
            }
            case EnvelopeCodec.ReceiptFrame receipt -> {
                DispatchCoordinator.LiveSession live = coordinator.liveSession(state.connectionId);
                if (live == null) {
                    closeQuietly(state.session, CloseStatus.POLICY_VIOLATION);
                    return;
                }
                coordinator.recoveryGate().handleReceipt(live.principal, live.lease, receipt)
                        .whenComplete((ackBytes, err) -> {
                            if (err == null) {
                                state.writer.enqueueControl(ackBytes);
                            }
                        });
            }
            case EnvelopeCodec.TransferOfferFrame offer -> {
                DispatchCoordinator.LiveSession live = coordinator.liveSession(state.connectionId);
                if (live == null) {
                    closeQuietly(state.session, CloseStatus.POLICY_VIOLATION);
                    return;
                }
                coordinator.recoveryGate().handleTransferOffer(live.principal, live.lease, offer)
                        .whenComplete((replyBytes, err) -> {
                            if (err == null) {
                                state.writer.enqueueControl(replyBytes);
                            }
                        });
            }
            case EnvelopeCodec.InvokeFrame inv -> coordinator.handleInboundUpInvoke(state.connectionId, inv);
            case EnvelopeCodec.CancelFrame cancel -> coordinator.handleInboundUpCancel(state.connectionId, cancel);
            case EnvelopeCodec.AcceptedFrame ignored -> coordinator.handleWorkerFrame(state.connectionId, frame);
            case EnvelopeCodec.ProgressFrame ignored -> coordinator.handleWorkerFrame(state.connectionId, frame);
            case EnvelopeCodec.ResultFrame ignored -> coordinator.handleWorkerFrame(state.connectionId, frame);
            case EnvelopeCodec.ErrorFrame ignored -> coordinator.handleWorkerFrame(state.connectionId, frame);
            case EnvelopeCodec.CancelAckFrame ignored -> coordinator.handleWorkerFrame(state.connectionId, frame);
            default -> {
                closeQuietly(state.session, CloseStatus.PROTOCOL_ERROR);
                cleanupSession(state.session.getId());
            }
        }
    }

    /** Negotiates wire v1, registers via {@link DeviceGateway#register}, and replies extended Registered. */
    private void handleRegister(SessionState state, EnvelopeCodec.RegisterFrame reg) {
        if (reg.min() > EnvelopeCodec.WIRE_VERSION || reg.max() < EnvelopeCodec.WIRE_VERSION) {
            closeQuietly(state.session, CloseStatus.PROTOCOL_ERROR);
            cleanupSession(state.session.getId());
            return;
        }
        int negotiated = Math.min(reg.maxBytes(), EnvelopeCodec.MAX_ENVELOPE_BYTES);
        if (negotiated < EnvelopeCodec.MIN_MAX_BYTES) {
            closeQuietly(state.session, CloseStatus.PROTOCOL_ERROR);
            cleanupSession(state.session.getId());
            return;
        }
        if (!state.registering.compareAndSet(false, true)) {
            closeQuietly(state.session, CloseStatus.PROTOCOL_ERROR);
            cleanupSession(state.session.getId());
            return;
        }
        Manifest manifest = new Manifest(reg.instance(), reg.methods(), reg.revision());
        gateway.register(state.ticket.principal(), manifest, state.connectionId).whenComplete((lease, err) -> {
            state.cancelRegisterTimeout();
            if (err != null || lease == null) {
                closeQuietly(state.session, CloseStatus.POLICY_VIOLATION);
                cleanupSession(state.session.getId());
                return;
            }
            state.negotiatedMaxBytes = negotiated;
            state.lease = lease;
            state.registered.set(true);
            if (gateway instanceof DispatchCoordinator coordinator) {
                coordinator.attachSessionTransport(state.connectionId, state.writer, negotiated);
            }
            byte[] registeredBytes = EnvelopeCodec.encodeRegistered(new EnvelopeCodec.RegisteredFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    lease.connectionId(),
                    lease.epoch(),
                    negotiated,
                    DispatchCoordinator.HEARTBEAT_MS,
                    DispatchCoordinator.LEASE_TTL_MS,
                    manifest.revision(),
                    Optional.of(lease.node()),
                    Optional.of(lease.expiresMs())));
            state.writer.enqueueControl(registeredBytes);
        });
    }

    /** Removes session state, cancels timers, closes writer, discards ticket, and disconnects gateway. */
    private void cleanupSession(String wsSessionId) {
        SessionState removed = sessions.remove(wsSessionId);
        if (removed == null) {
            return;
        }
        removed.cancelRegisterTimeout();
        removed.writer.close(new IllegalStateException("Session closed"));
        guard.discardTicket(removed.connectionId);
        gateway.disconnect(removed.connectionId);
    }

    /** Closes a WebSocketSession quietly without propagating IOException. */
    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        if (session == null || !session.isOpen()) {
            return;
        }
        try {
            session.close(status);
        } catch (IOException ignored) {
            // Session already closed.
        }
    }

    /** Mutable per-WebSocketSession state. */
    private static final class SessionState {
        final WebSocketSession session;
        final String connectionId;
        final HandshakeGuard.PendingTicket ticket;
        final SerialWriter writer;
        final AtomicBoolean registering = new AtomicBoolean();
        final AtomicBoolean registered = new AtomicBoolean();
        volatile int negotiatedMaxBytes = EnvelopeCodec.MAX_ENVELOPE_BYTES;
        volatile Lease lease;
        volatile ScheduledFuture<?> registerTimeout;

        /** Creates session state for an authenticated WebSocket connection. */
        SessionState(
                WebSocketSession session,
                String connectionId,
                HandshakeGuard.PendingTicket ticket,
                SerialWriter writer) {
            this.session = session;
            this.connectionId = connectionId;
            this.ticket = ticket;
            this.writer = writer;
        }

        /** Cancels the 5-second registration timeout if armed. */
        void cancelRegisterTimeout() {
            ScheduledFuture<?> f = registerTimeout;
            registerTimeout = null;
            if (f != null) {
                f.cancel(false);
            }
        }
    }
}
