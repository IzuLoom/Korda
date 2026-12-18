package io.github.izuloom.korda.device.jdk.internal;

import io.github.izuloom.korda.device.jdk.Connection;
import io.github.izuloom.korda.device.jdk.ConnectionEvent;
import io.github.izuloom.korda.device.jdk.CredentialProvider;
import io.github.izuloom.korda.device.jdk.Profile;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptReplay;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.TransferOffer;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe DEV-C01 Wire v1 WebSocket device connector built on {@link HttpClient}.
 *
 * <p>Instances start {@link Connection.Status#OFFLINE} without performing I/O. Hosts supply a
 * no-redirect {@link HttpClient}, {@link CredentialProvider}, reverse-call authorities, durable
 * {@link DispatchJournal}, {@link ReceiptReplay}, borrowed scheduler, worker executor and UTC
 * clock. Exactly one {@link #register(Services)} call must precede {@link #connect(Profile)}.
 * Reconnects reuse the same logical {@link Connection} while installing fresh waiter tables.
 * {@link #drain(Duration)} and {@link #close()} share one terminal shutdown lifecycle and never
 * close borrowed host executors or HTTP clients.
 */
public final class ConnectorRuntime implements AutoCloseable {

    /** Maximum permissible drain grace period in milliseconds (60 seconds). */
    private static final long MAX_DRAIN_MS = 60_000L;

    /** Default drain grace period used by {@link #close()} (10 seconds). */
    private static final Duration CLOSE_GRACE = Duration.ofSeconds(10);

    /** Maximum per-call deadline clamp in milliseconds (60 seconds). */
    private static final long MAX_CALL_CLAMP_MS = 60_000L;

    /** Registration response timeout in milliseconds (5 seconds). */
    private static final long REGISTER_TIMEOUT_MS = 5_000L;

    /** Maximum buffered pending events per {@link #events()} subscriber before overflow. */
    private static final int MAX_EVENT_BUFFER = 64;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final HttpClient http;
    private final CredentialProvider credentials;
    private final DeviceAuthenticator verifier;
    private final DeviceAuthorizer localAuthorizer;
    private final DispatchJournal journal;
    private final ReceiptReplay replay;
    private final ScheduledExecutorService timers;
    private final Executor workers;
    private final Clock clock;
    private final Reconnect reconnect;
    private final RecoveryGate recoveryGate;
    private final Object lifecycleLock = new Object();
    private final CopyOnWriteArrayList<EventSubscription> eventSubscriptions = new CopyOnWriteArrayList<>();
    private final Set<String> usedAttemptIds = ConcurrentHashMap.newKeySet();

    private Services services;
    private Profile profile;
    private Manifest manifest;
    private ReverseControl reverseControl;
    private LogicalConnection logicalConnection;
    private CompletableFuture<Connection> initialConnectFuture;
    private CompletableFuture<Void> drainFuture;
    private boolean connectStarted;
    private boolean draining;
    private boolean closed;

    private volatile Connection.Status status = Connection.Status.OFFLINE;
    private volatile String lastCode = "OK";
    private final AtomicLong lastInstalledEpoch = new AtomicLong(0L);
    private final AtomicReference<TransportSession> activeSession = new AtomicReference<>();
    private final AtomicReference<ScheduledFuture<?>> reconnectTimer = new AtomicReference<>();
    private final AtomicReference<ScheduledFuture<?>> drainTimer = new AtomicReference<>();

    /**
     * Creates an {@link Connection.Status#OFFLINE} connector borrowing host transport, authority,
     * persistence, scheduling and clock dependencies without starting any I/O.
     *
     * @param http host HTTP client configured with {@link HttpClient.Redirect#NEVER} and host TLS trust
     * @param credentials host credential provider issuing short-lived handshake proofs
     * @param verifier host authenticator resolving forwarded reverse-call grant references
     * @param local local authorizer deciding reverse-call admission and cancellation
     * @param journal durable dispatch journal for worker-side join, consume and complete
     * @param replay host outbox replay port for stream recovery and receipt upper bounds
     * @param timers borrowed scheduler for heartbeats, timeouts and reconnect backoff
     * @param workers borrowed worker executor for application handlers and event delivery
     * @param clock host UTC clock
     * @throws NullPointerException if any dependency is null
     * @throws IllegalArgumentException if {@code http.followRedirects()} is not {@code NEVER}
     */
    public ConnectorRuntime(
            HttpClient http,
            CredentialProvider credentials,
            DeviceAuthenticator verifier,
            DeviceAuthorizer local,
            DispatchJournal journal,
            ReceiptReplay replay,
            ScheduledExecutorService timers,
            Executor workers,
            Clock clock) {
        Handshake.requireNoRedirects(http);
        this.http = http;
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.localAuthorizer = Objects.requireNonNull(local, "local");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.replay = Objects.requireNonNull(replay, "replay");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.workers = Objects.requireNonNull(workers, "workers");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.reconnect = new Reconnect(RANDOM::nextDouble);
        this.recoveryGate = new RecoveryGate(replay, timers, clock);
    }

    /**
     * Registers the single {@link Services} table that will be frozen when {@link #connect(Profile)}
     * runs. Must be called exactly once before {@link #connect(Profile)} and before shutdown.
     *
     * @param services service table containing zero to 64 registered methods
     * @throws NullPointerException if {@code services} is null
     * @throws IllegalStateException if services were already registered, connect started, or closed
     */
    public void register(Services services) {
        Objects.requireNonNull(services, "services");
        synchronized (lifecycleLock) {
            if (closed || draining) {
                throw new IllegalStateException("Connector is draining or closed");
            }
            if (connectStarted) {
                throw new IllegalStateException("Cannot register services after connect");
            }
            if (this.services != null) {
                throw new IllegalStateException("Services already registered");
            }
            this.services = services;
        }
    }

    /**
     * Claims the single active {@link Profile}, freezes the registered {@link Services} table at
     * manifest revision 1, verifies that the {@code Register} frame fits within
     * {@code profile.maxBytes()}, and initiates authenticated WSS connection and stream recovery.
     *
     * <p>The returned stage completes only after {@code Registered} and any required
     * {@code Resume}/{@code Snapshot} reconciliation succeed. Overlapping connect attempts fail
     * immediately with {@link IllegalStateException}.
     *
     * @param profile validated WSS profile
     * @return stage resolving to the logical {@link Connection}
     * @throws NullPointerException if {@code profile} is null
     * @throws IllegalStateException if {@link #register(Services)} was not called, connect was
     *     already started, or this connector is draining or closed
     * @throws IllegalArgumentException if the frozen {@code Register} frame exceeds {@code profile.maxBytes()}
     */
    public CompletionStage<Connection> connect(Profile profile) {
        Objects.requireNonNull(profile, "profile");
        CompletableFuture<Connection> connectFuture;
        synchronized (lifecycleLock) {
            if (closed || draining) {
                throw new IllegalStateException("Connector is draining or closed");
            }
            if (services == null) {
                throw new IllegalStateException("Services must be registered before connect");
            }
            if (connectStarted) {
                throw new IllegalStateException("Connector already has an active connect attempt");
            }
            Manifest frozen = services.manifest(profile.instance(), 1L);
            byte[] probeRegister = EnvelopeCodec.encodeRegister(frozen, profile.maxBytes(), List.of());
            if (probeRegister.length > profile.maxBytes()) {
                throw new IllegalArgumentException("Register frame exceeds profile.maxBytes()");
            }
            this.profile = profile;
            this.manifest = frozen;
            this.reverseControl = new ReverseControl(
                    frozen, services, verifier, localAuthorizer, journal, workers, clock, profile.maxCalls());
            this.logicalConnection = new LogicalConnection();
            this.initialConnectFuture = new CompletableFuture<>();
            this.connectStarted = true;
            connectFuture = this.initialConnectFuture;
        }
        startTransportAttempt(false);
        return connectFuture.minimalCompletionStage();
    }

    /**
     * Returns a single-subscriber {@link Flow.Publisher} emitting the current
     * {@link ConnectionEvent} first followed by ordered lifecycle transitions.
     *
     * <p>Buffers at most 64 pending events per subscriber; overflow terminates that subscription
     * with {@code RESYNC_REQUIRED} without disturbing the connection. A second subscription on
     * the same publisher or nonpositive demand signals {@code onSubscribe} followed by
     * {@link IllegalStateException} or {@link IllegalArgumentException}.
     *
     * @return single-subscriber lifecycle event publisher
     */
    public Flow.Publisher<ConnectionEvent> events() {
        return new SingleSubscriberEventPublisher();
    }

    /**
     * Seals new admissions, stops reconnect scheduling, awaits in-flight calls up to {@code grace},
     * preserves unacknowledged outbox receipts, closes owned transport and subscriptions, and
     * completes once disposal finishes.
     *
     * <p>Repeated {@code drain} and {@link #close()} invocations share the first started drain
     * stage. Borrowed executors, HTTP client and authorities remain open.
     *
     * @param grace bounded wait duration in {@code 0..60000} whole milliseconds
     * @return shared drain completion stage
     * @throws NullPointerException if {@code grace} is null
     * @throws IllegalArgumentException if {@code grace} is negative, exceeds 60000 ms, or has
     *     sub-millisecond fractional nanoseconds
     */
    public CompletionStage<Void> drain(Duration grace) {
        Objects.requireNonNull(grace, "grace");
        if (grace.isNegative() || grace.toMillis() > MAX_DRAIN_MS || (grace.toNanosPart() % 1_000_000) != 0) {
            throw new IllegalArgumentException("drain grace must be 0..60000 whole milliseconds");
        }
        long graceMs = grace.toMillis();
        CompletableFuture<Void> shared;
        boolean startNow;
        synchronized (lifecycleLock) {
            if (drainFuture != null) {
                return drainFuture.minimalCompletionStage();
            }
            draining = true;
            drainFuture = new CompletableFuture<>();
            shared = drainFuture;
            startNow = true;
        }
        if (startNow) {
            beginDrain(graceMs, shared);
        }
        return shared.minimalCompletionStage();
    }

    /**
     * Initiates the shared drain lifecycle with a 10-second grace ceiling and returns immediately
     * without blocking any event or transport callback.
     */
    @Override
    public void close() {
        drain(CLOSE_GRACE);
    }

    /** Initiates a single WSS handshake, registration and recovery sequence. */
    private void startTransportAttempt(boolean isReconnect) {
        synchronized (lifecycleLock) {
            if (draining || closed) {
                return;
            }
        }
        transition(Connection.Status.CONNECTING, "OK");
        TransportSession session = new TransportSession();
        activeSession.set(session);
        Handshake.open(
                        http,
                        credentials,
                        profile,
                        session.listener,
                        () -> {
                            if (activeSession.get() == session && !draining && !closed) {
                                transition(Connection.Status.AUTHENTICATING, "OK");
                            }
                        })
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        handleHandshakeFailure(session, unwrap(err), isReconnect);
                        return;
                    }
                    if (draining || closed || activeSession.get() != session) {
                        closeSocketQuietly(ws, WebSocket.NORMAL_CLOSURE, "Draining");
                        return;
                    }
                    session.attachSocket(ws);
                    beginRegistration(session);
                });
    }

    /** Handles handshake errors, distinguishing permanent failures from transient backoff retries. */
    private void handleHandshakeFailure(TransportSession session, Throwable error, boolean isReconnect) {
        activeSession.compareAndSet(session, null);
        DeviceException safe;
        Handshake.FailureKind kind;
        if (error instanceof Handshake.HandshakeException he) {
            safe = he.deviceException();
            kind = he.kind();
        } else {
            safe = new DeviceException(new Problem("OFFLINE", "Handshake failed", true, 1_000L, "local"));
            kind = Handshake.FailureKind.TRANSIENT;
        }
        if (draining || closed) {
            failInitialConnect(safe);
            return;
        }
        boolean permanent = kind != Handshake.FailureKind.TRANSIENT;
        transition(Connection.Status.OFFLINE, safe.problem().code());
        if (permanent) {
            synchronized (lifecycleLock) {
                closed = true;
            }
            failInitialConnect(safe);
            transition(Connection.Status.CLOSED, safe.problem().code());
            completeAllEventSubscriptions();
            return;
        }
        if (!isReconnect) {
            // Initial connect fails fast if caller doesn't want infinite hang on permanent refusal;
            // transient failures still fail initial connect or retry if already established.
            failInitialConnect(safe);
            return;
        }
        scheduleReconnect();
    }

    /** Sends Register with pending stream recovery hints and arms the 5-second register timeout. */
    private void beginRegistration(TransportSession session) {
        if (draining || closed || activeSession.get() != session) {
            session.closeNormal();
            return;
        }
        transition(Connection.Status.REGISTERING, "OK");
        recoveryGate.loadPendingForRegister(profile.instance(), profile.maxBytes())
                .whenComplete((pendingStreams, err) -> {
                    if (err != null) {
                        DeviceException de = toDeviceException(unwrap(err), "RESYNC_REQUIRED");
                        session.abortAndFail(de, true);
                        return;
                    }
                    if (draining || closed || activeSession.get() != session) {
                        session.closeNormal();
                        return;
                    }
                    session.pendingStreams = pendingStreams;
                    byte[] registerBytes = EnvelopeCodec.encodeRegister(manifest, profile.maxBytes(), pendingStreams);
                    if (registerBytes.length > profile.maxBytes()) {
                        session.abortAndFail(
                                new DeviceException(new Problem(
                                        "RESYNC_REQUIRED", "Register frame exceeds maxBytes", false, 0L, "local")),
                                true);
                        return;
                    }
                    session.armRegisterTimeout();
                    CompletionStage<Void> write = session.writer.enqueueControl(registerBytes);
                    if (write == null) {
                        session.abortAndFail(
                                new DeviceException(new Problem("BUSY", "Control queue full", true, 1_000L, "local")),
                                false);
                        return;
                    }
                    write.whenComplete((ignored, wErr) -> {
                        if (wErr != null) {
                            session.abortAndFail(
                                    new DeviceException(new Problem("OFFLINE", "Failed to write Register", true, 1_000L, "local")),
                                    false);
                        }
                    });
                });
    }

    /** Processes an assembled Wire v1 text frame received on {@code session}. */
    private void onFrameReceived(TransportSession session, byte[] utf8Bytes) {
        if (activeSession.get() != session) {
            return;
        }
        EnvelopeCodec.WireFrame frame;
        try {
            frame = EnvelopeCodec.decode(utf8Bytes, session.negotiatedMaxBytes);
        } catch (IllegalArgumentException ex) {
            session.closeWithViolation(JdkListener.CLOSE_PROTOCOL_ERROR, "Malformed Wire v1 envelope");
            return;
        }
        if (!session.registered) {
            if (frame instanceof EnvelopeCodec.RegisteredFrame reg) {
                onRegistered(session, reg);
            } else {
                session.closeWithViolation(JdkListener.CLOSE_PROTOCOL_ERROR, "Expected Registered frame");
            }
            return;
        }
        switch (frame) {
            case EnvelopeCodec.RegisteredFrame ignored ->
                    session.closeWithViolation(JdkListener.CLOSE_PROTOCOL_ERROR, "Duplicate Registered frame");
            case EnvelopeCodec.RegisterFrame ignored ->
                    session.closeWithViolation(JdkListener.CLOSE_PROTOCOL_ERROR, "Unexpected Register frame");
            case EnvelopeCodec.SnapshotFrame snap -> recoveryGate.onSnapshot(snap);
            case EnvelopeCodec.AcceptedFrame acc -> onAccepted(session, acc);
            case EnvelopeCodec.ResultFrame res -> onResult(session, res);
            case EnvelopeCodec.ErrorFrame err -> onErrorFrame(session, err);
            case EnvelopeCodec.ProgressFrame prog -> onProgressFrame(session, prog);
            case EnvelopeCodec.CancelAckFrame cack -> onCancelAckFrame(session, cack);
            case EnvelopeCodec.AckFrame ack -> recoveryGate.onAck(ack, session.connectionId, session.epoch);
            case EnvelopeCodec.TransferReadyFrame ready ->
                    recoveryGate.onTransferReady(ready, session.connectionId, session.epoch);
            case EnvelopeCodec.HeartbeatFrame hb -> onHeartbeatEcho(session, hb);
            case EnvelopeCodec.InvokeFrame inv ->
                    reverseControl.handleInvoke(inv, () -> session.lease, session.negotiatedMaxBytes, session.writer);
            case EnvelopeCodec.CancelFrame cancel ->
                    reverseControl.handleCancel(cancel, lastInstalledEpoch::get, session.connectionId, session.writer);
            case EnvelopeCodec.ReceiptFrame ignored ->
                    session.closeWithViolation(JdkListener.CLOSE_PROTOCOL_ERROR, "Unexpected inbound Receipt");
            case EnvelopeCodec.ResumeFrame ignored ->
                    session.closeWithViolation(JdkListener.CLOSE_PROTOCOL_ERROR, "Unexpected inbound Resume");
            case EnvelopeCodec.TransferOfferFrame ignored ->
                    session.closeWithViolation(JdkListener.CLOSE_PROTOCOL_ERROR, "Unexpected inbound TransferOffer");
        }
    }

    /** Validates Registered, installs negotiated limits and lease, and executes RecoveryGate. */
    private void onRegistered(TransportSession session, EnvelopeCodec.RegisteredFrame reg) {
        session.cancelRegisterTimeout();
        if (reg.v() != EnvelopeCodec.WIRE_VERSION
                || reg.maxBytes() > profile.maxBytes()
                || reg.revision() != manifest.revision()) {
            session.abortAndFail(
                    new DeviceException(new Problem("PROTOCOL", "Incompatible Registered parameters", false, 0L, "local")),
                    true);
            return;
        }
        session.registered = true;
        session.connectionId = reg.connectionId();
        session.epoch = reg.epoch();
        session.negotiatedMaxBytes = reg.maxBytes();
        session.heartbeatMs = Math.min(reg.heartbeatMs(), Reconnect.HEARTBEAT_INTERVAL_MS);
        session.ttlMs = reg.ttlMs();
        session.lastRenewalMs = clock.millis();
        session.listener.updateMaxBytes(reg.maxBytes());
        if (reg.ownerNode().isPresent() && reg.ownerExpiresMs().isPresent()) {
            session.lease = new Lease(
                    profile.instance(),
                    reg.ownerNode().get(),
                    reg.connectionId(),
                    reg.epoch(),
                    reg.ownerExpiresMs().get());
        } else {
            session.lease = null;
        }
        lastInstalledEpoch.set(reg.epoch());
        recoveryGate.reconcileAfterRegistered(
                        session.lease,
                        session.connectionId,
                        session.epoch,
                        reg.revision(),
                        session.pendingStreams,
                        session.negotiatedMaxBytes,
                        session.writer)
                .whenComplete((ignored, err) -> {
                    if (err != null) {
                        DeviceException de = toDeviceException(unwrap(err), "RESYNC_REQUIRED");
                        session.abortAndFail(de, true);
                        return;
                    }
                    if (draining || closed || activeSession.get() != session) {
                        session.closeNormal();
                        return;
                    }
                    session.online = true;
                    reconnect.markOnline(clock.millis());
                    transition(Connection.Status.ONLINE, "OK");
                    session.startHeartbeatLoop();
                    CompletableFuture<Connection> init = initialConnectFuture;
                    if (init != null && !init.isDone()) {
                        init.complete(logicalConnection);
                    }
                });
    }

    /** Routes Accepted to matching outbound waiter. */
    private void onAccepted(TransportSession session, EnvelopeCodec.AcceptedFrame frame) {
        if (!session.matches(frame.connectionId(), frame.epoch()) || !"up".equals(frame.direction())) {
            return;
        }
        session.waiters.markAccepted(new Waiters.Key(frame.connectionId(), frame.epoch(), "up", frame.requestId()));
    }

    /** Routes Result to matching outbound waiter. */
    private void onResult(TransportSession session, EnvelopeCodec.ResultFrame frame) {
        if (!session.matches(frame.connectionId(), frame.epoch()) || !"up".equals(frame.direction())) {
            return;
        }
        session.waiters.completeResult(
                new Waiters.Key(frame.connectionId(), frame.epoch(), "up", frame.requestId()),
                frame.payload());
    }

    /** Routes Error to matching TransferOffer or outbound CallHandle waiter. */
    private void onErrorFrame(TransportSession session, EnvelopeCodec.ErrorFrame frame) {
        if (!session.matches(frame.connectionId(), frame.epoch()) || !"up".equals(frame.direction())) {
            return;
        }
        Waiters.Key key = new Waiters.Key(frame.connectionId(), frame.epoch(), "up", frame.requestId());
        if (!recoveryGate.onTransferError(key, frame.problem())) {
            session.waiters.completeError(key, frame.problem());
        }
    }

    /** Routes Progress to matching outbound waiter. */
    private void onProgressFrame(TransportSession session, EnvelopeCodec.ProgressFrame frame) {
        if (!session.matches(frame.connectionId(), frame.epoch()) || !"up".equals(frame.direction())) {
            return;
        }
        session.waiters.deliverProgress(
                new Waiters.Key(frame.connectionId(), frame.epoch(), "up", frame.requestId()),
                frame.progress());
    }

    /** Routes CancelAck to matching outbound waiter. */
    private void onCancelAckFrame(TransportSession session, EnvelopeCodec.CancelAckFrame frame) {
        if (!session.matches(frame.connectionId(), frame.epoch()) || !"up".equals(frame.direction())) {
            return;
        }
        session.waiters.completeCancelAck(
                new Waiters.Key(frame.connectionId(), frame.epoch(), "up", frame.requestId()),
                new CancelAck(frame.requestId(), frame.state()));
    }

    /** Verifies a gateway Heartbeat echo against the single outstanding nonce and refreshes lease. */
    private void onHeartbeatEcho(TransportSession session, EnvelopeCodec.HeartbeatFrame hb) {
        if (!session.matches(hb.connectionId(), hb.epoch())) {
            return;
        }
        if (hb.ttlMs().isEmpty()) {
            return;
        }
        String expectedNonce = session.outstandingNonce.getAndSet(null);
        if (expectedNonce == null || !expectedNonce.equals(hb.nonce())) {
            return;
        }
        if (hb.ownerNode().isPresent() && hb.ownerExpiresMs().isPresent()) {
            Lease current = session.lease;
            if (current != null && !current.node().equals(hb.ownerNode().get())) {
                session.closeWithViolation(JdkListener.CLOSE_POLICY_VIOLATION, "Owner changed under same epoch");
                return;
            }
            session.lease = new Lease(
                    profile.instance(),
                    hb.ownerNode().get(),
                    session.connectionId,
                    session.epoch,
                    hb.ownerExpiresMs().get());
        }
        long now = clock.millis();
        session.lastRenewalMs = now;
        reconnect.checkHealthyReset(now);
        if (status == Connection.Status.SUSPECT && !draining && !closed) {
            transition(Connection.Status.ONLINE, "OK");
        }
    }

    /** Handles session termination, reconciling waiters and scheduling reconnect when eligible. */
    private void onSessionTerminated(TransportSession session, int statusCode, boolean permanentFailure, DeviceException explicit) {
        if (!activeSession.compareAndSet(session, null)) {
            return;
        }
        session.disposeLocalState();
        recoveryGate.resetForReconnect();
        if (reverseControl != null && session.connectionId != null) {
            reverseControl.clearSession(session.connectionId, session.epoch);
        }
        reconnect.markUnhealthy();
        DeviceException failure = explicit != null
                ? explicit
                : new DeviceException(new Problem("OFFLINE", "Transport closed", true, 1_000L, "local"));
        boolean isPermanent = permanentFailure
                || statusCode == 1002
                || statusCode == 1008
                || statusCode == JdkListener.CLOSE_PROTOCOL_ERROR
                || statusCode == JdkListener.CLOSE_POLICY_VIOLATION;

        if (draining || closed) {
            failInitialConnect(failure);
            return;
        }
        transition(Connection.Status.OFFLINE, failure.problem().code());
        CompletableFuture<Connection> init = initialConnectFuture;
        if (init != null && !init.isDone()) {
            failInitialConnect(failure);
            if (isPermanent) {
                synchronized (lifecycleLock) {
                    closed = true;
                }
                transition(Connection.Status.CLOSED, failure.problem().code());
                completeAllEventSubscriptions();
            }
            return;
        }
        if (isPermanent) {
            synchronized (lifecycleLock) {
                closed = true;
            }
            transition(Connection.Status.CLOSED, failure.problem().code());
            completeAllEventSubscriptions();
            return;
        }
        scheduleReconnect();
    }

    /** Schedules one backoff reconnect task unless draining or closed. */
    private void scheduleReconnect() {
        synchronized (lifecycleLock) {
            if (draining || closed) {
                return;
            }
        }
        long delayMs = reconnect.nextDelayMillis();
        ScheduledFuture<?> next = timers.schedule(() -> startTransportAttempt(true), delayMs, TimeUnit.MILLISECONDS);
        ScheduledFuture<?> prev = reconnectTimer.getAndSet(next);
        if (prev != null) {
            prev.cancel(false);
        }
    }

    /** Executes the single shared drain sequence without blocking caller callbacks. */
    private void beginDrain(long graceMs, CompletableFuture<Void> shared) {
        ScheduledFuture<?> rc = reconnectTimer.getAndSet(null);
        if (rc != null) {
            rc.cancel(false);
        }
        transition(Connection.Status.DRAINING, "OK");
        failInitialConnect(new DeviceException(new Problem("CLOSED", "Connector is draining", false, 0L, "local")));
        TransportSession session = activeSession.get();
        if (graceMs == 0L || session == null || !hasActiveWork(session)) {
            finishDrain(shared);
            return;
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs);
        ScheduledFuture<?> poller = timers.scheduleAtFixedRate(() -> {
            TransportSession current = activeSession.get();
            if (current == null || !hasActiveWork(current) || System.nanoTime() >= deadlineNanos) {
                ScheduledFuture<?> self = drainTimer.getAndSet(null);
                if (self != null) {
                    self.cancel(false);
                }
                finishDrain(shared);
            }
        }, 10L, 10L, TimeUnit.MILLISECONDS);
        drainTimer.set(poller);
    }

    /** Checks whether active outbound or reverse calls remain in flight. */
    private boolean hasActiveWork(TransportSession session) {
        int reverse = reverseControl != null ? reverseControl.activeCount() : 0;
        return session.waiters.activeCount() > 0 || reverse > 0;
    }

    /** Completes disposal of owned socket, timers and subscriptions, then resolves drain stage. */
    private void finishDrain(CompletableFuture<Void> shared) {
        Throwable disposalError = null;
        try {
            ScheduledFuture<?> rc = reconnectTimer.getAndSet(null);
            if (rc != null) {
                rc.cancel(false);
            }
            ScheduledFuture<?> dt = drainTimer.getAndSet(null);
            if (dt != null) {
                dt.cancel(false);
            }
            TransportSession session = activeSession.getAndSet(null);
            if (session != null) {
                session.closeNormal();
                session.disposeLocalState();
            }
            recoveryGate.resetForReconnect();
            synchronized (lifecycleLock) {
                closed = true;
            }
            transition(Connection.Status.CLOSED, "OK");
            completeAllEventSubscriptions();
        } catch (Throwable ex) {
            disposalError = ex;
        }
        if (disposalError != null) {
            shared.completeExceptionally(new DeviceException(
                    new Problem("INTERNAL", "Drain disposal failed", false, 0L, "local")));
        } else {
            shared.complete(null);
        }
    }

    /** Fails the initial connect stage if still pending. */
    private void failInitialConnect(DeviceException ex) {
        CompletableFuture<Connection> init = initialConnectFuture;
        if (init != null && !init.isDone()) {
            init.completeExceptionally(ex);
        }
    }

    /** Records a lifecycle status change and enqueues it to all active event subscribers. */
    private void transition(Connection.Status nextStatus, String code) {
        ConnectionEvent event;
        synchronized (lifecycleLock) {
            if (status == nextStatus && Objects.equals(lastCode, code)) {
                return;
            }
            status = nextStatus;
            lastCode = code;
            event = new ConnectionEvent(nextStatus, lastInstalledEpoch.get(), code);
        }
        for (EventSubscription sub : eventSubscriptions) {
            sub.offer(event);
        }
    }

    /** Completes all active event subscriptions during terminal shutdown. */
    private void completeAllEventSubscriptions() {
        for (EventSubscription sub : eventSubscriptions) {
            sub.complete();
        }
        eventSubscriptions.clear();
    }

    /** Closes a JDK WebSocket quietly without throwing. */
    private static void closeSocketQuietly(WebSocket ws, int code, String reason) {
        if (ws == null) {
            return;
        }
        try {
            ws.sendClose(code, reason);
        } catch (Throwable ignored) {
            try {
                ws.abort();
            } catch (Throwable ignoredAbort) {
                // Socket already closed.
            }
        }
    }

    /** Generates a fresh 128-bit lowercase hex token for heartbeat nonces. */
    private static String randomHex128() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** Converts a throwable into a sanitized DeviceException. */
    private static DeviceException toDeviceException(Throwable t, String fallbackCode) {
        if (t instanceof DeviceException de) {
            return de;
        }
        return new DeviceException(new Problem(fallbackCode, "Connector operation failed", false, 0L, "local"));
    }

    /** Unwraps nested CompletionException wrappers. */
    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    /**
     * Logical {@link Connection} exposed to callers across authenticated reconnects.
     */
    private final class LogicalConnection implements Connection {

        /** Returns the last installed positive lease epoch, or 0 before initial registration. */
        @Override
        public long leaseEpoch() {
            return lastInstalledEpoch.get();
        }

        /** Returns the instantaneous connector status. */
        @Override
        public Status status() {
            return status;
        }

        /**
         * Admits an outbound typed RPC call when {@link Status#ONLINE} and recovered.
         *
         * @param <I> input type
         * @param <O> output type
         * @param target exact target endpoint
         * @param method method definition with deterministic codecs
         * @param input request payload object
         * @param options validated call options with unique attempt ID
         * @return call handle observing result, coalesced progress and explicit cancellation
         */
        @Override
        public <I, O> CallHandle<O> call(Endpoint target, Method<I, O> method, I input, CallOptions options) {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(input, "input");
            Objects.requireNonNull(options, "options");
            Connection.Status currentStatus = status;
            if (currentStatus == Status.DRAINING || currentStatus == Status.CLOSED) {
                return failedCallHandle(options, new Problem("CLOSED", "Connection is closed or draining", false, 0L, options.traceId()));
            }
            TransportSession session = activeSession.get();
            if (currentStatus != Status.ONLINE || session == null || !session.online || !recoveryGate.isRecovered()) {
                return failedCallHandle(options, new Problem("OFFLINE", "Connection is not online", true, 1_000L, options.traceId()));
            }
            long now = clock.millis();
            long remaining = options.deadlineMs() - now;
            if (remaining <= 0L) {
                return failedCallHandle(options, new Problem("DEADLINE_EXCEEDED", "Call deadline already expired", false, 0L, options.traceId()));
            }
            if (!usedAttemptIds.add(options.requestId())) {
                throw new IllegalArgumentException("Duplicate attempt requestId on this connector incarnation");
            }
            byte[] encodedInput;
            try {
                encodedInput = method.inputCodec().encode(input);
                if (encodedInput == null) {
                    throw new IllegalArgumentException("Input codec returned null");
                }
                EnvelopeCodec.validateDecodedJsonPayload(encodedInput);
            } catch (Throwable ex) {
                return failedCallHandle(options, new Problem("INVALID_ARGUMENT", "Input codec encoding failed", false, 0L, options.traceId()));
            }
            byte[] invokeFrame = EnvelopeCodec.encodeInvoke(new EnvelopeCodec.InvokeFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    session.connectionId,
                    session.epoch,
                    "up",
                    options.requestId(),
                    target,
                    method.service(),
                    method.methodId(),
                    method.version(),
                    options.deadlineMs(),
                    options.idempotencyKey(),
                    options.traceId(),
                    options.grantRef(),
                    encodedInput));
            if (invokeFrame.length > session.negotiatedMaxBytes) {
                return failedCallHandle(options, new Problem("INVALID_ARGUMENT", "Invoke frame exceeds negotiated maxBytes", false, 0L, options.traceId()));
            }
            long timeoutMs = Math.min(remaining, MAX_CALL_CLAMP_MS);
            Waiters.Key key = new Waiters.Key(session.connectionId, session.epoch, "up", options.requestId());
            Waiters.PendingCall<O> waiter = session.waiters.install(
                    key,
                    method,
                    options.traceId(),
                    timeoutMs,
                    (k, reason) -> sendCancelFrame(session, k, reason));
            if (waiter == null) {
                return failedCallHandle(options, new Problem("BUSY", "Active call capacity saturated", true, 1_000L, options.traceId()));
            }
            CompletionStage<Void> write = session.writer.enqueueOrdinary(invokeFrame);
            if (write == null) {
                waiter.abortBeforeSend(new DeviceException(
                        new Problem("BUSY", "Outbound ordinary frame queue saturated", true, 1_000L, options.traceId())));
                return waiter;
            }
            write.whenComplete((ignored, err) -> {
                if (err != null) {
                    waiter.abortBeforeSend(new DeviceException(
                            new Problem("UNKNOWN", "Invoke send aborted before confirmation", false, 0L, options.traceId())));
                }
            });
            return waiter;
        }

        /** Sends an immutable outbox receipt via {@link RecoveryGate}. */
        @Override
        public CompletionStage<Ack> sendReceipt(Receipt receipt) {
            Objects.requireNonNull(receipt, "receipt");
            Connection.Status currentStatus = status;
            if (currentStatus == Status.DRAINING || currentStatus == Status.CLOSED) {
                return CompletableFuture.failedFuture(new DeviceException(
                        new Problem("CLOSED", "Connection is closed or draining", false, 0L, "local")));
            }
            TransportSession session = activeSession.get();
            if (currentStatus != Status.ONLINE || session == null || !session.online || session.lease == null) {
                return CompletableFuture.failedFuture(new DeviceException(
                        new Problem("OFFLINE", "Connection is not online with extended lease", true, 1_000L, "local")));
            }
            return recoveryGate.sendReceipt(receipt, session.lease, session.negotiatedMaxBytes, session.writer);
        }

        /** Sends a single TransferOffer metadata negotiation via {@link RecoveryGate}. */
        @Override
        public CompletionStage<Long> offer(TransferOffer offer) {
            Objects.requireNonNull(offer, "offer");
            Connection.Status currentStatus = status;
            if (currentStatus == Status.DRAINING || currentStatus == Status.CLOSED) {
                return CompletableFuture.failedFuture(new DeviceException(
                        new Problem("CLOSED", "Connection is closed or draining", false, 0L, "local")));
            }
            TransportSession session = activeSession.get();
            if (currentStatus != Status.ONLINE || session == null || !session.online || session.lease == null) {
                return CompletableFuture.failedFuture(new DeviceException(
                        new Problem("OFFLINE", "Connection is not online with extended lease", true, 1_000L, "local")));
            }
            return recoveryGate.sendOffer(offer, session.lease, session.negotiatedMaxBytes, session.writer);
        }

        /** Sends a wire Cancel control frame for an active outbound call. */
        private CompletionStage<CancelAck> sendCancelFrame(TransportSession session, Waiters.Key key, String reason) {
            byte[] cancelBytes = EnvelopeCodec.encodeCancel(new EnvelopeCodec.CancelFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    key.connectionId(),
                    key.epoch(),
                    key.direction(),
                    key.requestId(),
                    reason));
            CompletionStage<Void> write = session.writer.enqueueControl(cancelBytes);
            if (write == null) {
                return CompletableFuture.completedFuture(new CancelAck(key.requestId(), CancelState.UNKNOWN));
            }
            CompletableFuture<CancelAck> pending = new CompletableFuture<>();
            write.whenComplete((ignored, err) -> {
                if (err != null) {
                    pending.complete(new CancelAck(key.requestId(), CancelState.UNKNOWN));
                }
            });
            return pending;
        }

        /** Constructs a pre-failed CallHandle for synchronous admission rejections. */
        private <O> CallHandle<O> failedCallHandle(CallOptions options, Problem problem) {
            CompletableFuture<O> failed = CompletableFuture.failedFuture(new DeviceException(problem));
            return new CallHandle<>() {
                /** Returns the pre-failed result stage. */
                @Override
                public CompletionStage<O> result() {
                    return failed.minimalCompletionStage();
                }

                /** Returns an empty completed single-subscriber progress publisher. */
                @Override
                public Flow.Publisher<Progress> progress() {
                    AtomicBoolean subOnce = new AtomicBoolean();
                    return subscriber -> {
                        Objects.requireNonNull(subscriber, "subscriber");
                        subscriber.onSubscribe(new Flow.Subscription() {
                            /** Signals error on nonpositive demand or immediate completion. */
                            @Override
                            public void request(long n) {
                                if (n <= 0L) {
                                    subscriber.onError(new IllegalArgumentException("Demand must be positive"));
                                } else {
                                    subscriber.onComplete();
                                }
                            }

                            /** Ignores cancellation on an already-failed handle. */
                            @Override
                            public void cancel() {}
                        });
                        if (!subOnce.compareAndSet(false, true)) {
                            subscriber.onError(new IllegalStateException("Single subscriber only"));
                        }
                    };
                }

                /** Returns FINISHED because the call failed before dispatch. */
                @Override
                public CompletionStage<CancelAck> cancel(String reason) {
                    EnvelopeCodec.requirePlainId(reason, "reason");
                    return CompletableFuture.completedFuture(new CancelAck(options.requestId(), CancelState.FINISHED))
                            .minimalCompletionStage();
                }
            };
        }
    }

    /**
     * Per-transport-attempt state isolating one WebSocket, listener, writer, waiter table and
     * liveness timers so reconnects never leak old waiters or timers.
     */
    private final class TransportSession implements JdkListener.FrameSink {
        final JdkListener listener;
        final Waiters waiters;
        final AtomicReference<String> outstandingNonce = new AtomicReference<>();
        final AtomicBoolean terminated = new AtomicBoolean();

        volatile WebSocket webSocket;
        volatile SerialWriter writer;
        volatile boolean registered;
        volatile boolean online;
        volatile String connectionId;
        volatile long epoch;
        volatile int negotiatedMaxBytes;
        volatile long heartbeatMs = Reconnect.HEARTBEAT_INTERVAL_MS;
        volatile long ttlMs = Reconnect.LEASE_EXPIRY_MS;
        volatile long lastRenewalMs;
        volatile Lease lease;
        volatile List<Ack> pendingStreams = List.of();
        volatile ScheduledFuture<?> registerTimeout;
        volatile ScheduledFuture<?> heartbeatTask;
        volatile ScheduledFuture<?> livenessTask;

        /** Creates a fresh per-transport session with isolated listener and waiter table. */
        TransportSession() {
            this.negotiatedMaxBytes = profile.maxBytes();
            this.listener = new JdkListener(profile.maxBytes(), this);
            this.waiters = new Waiters(profile.maxCalls(), timers, workers);
        }

        /** Binds the upgraded WebSocket and its serialized frame writer. */
        void attachSocket(WebSocket ws) {
            this.webSocket = ws;
            this.writer = new SerialWriter(
                    new SerialWriter.Transport() {
                        /** Sends a complete UTF-8 JSON text frame over the JDK WebSocket. */
                        @Override
                        public CompletionStage<?> sendText(String text) {
                            return ws.sendText(text, true);
                        }

                        /** Aborts the JDK WebSocket immediately on send stall. */
                        @Override
                        public void abort() {
                            ws.abort();
                        }
                    },
                    timers,
                    () -> onSessionTerminated(
                            TransportSession.this,
                            -1,
                            false,
                            new DeviceException(new Problem("UNKNOWN", "Write stalled or aborted", false, 0L, "local"))));
        }

        /** Checks whether an inbound frame matches this session's connection ID and epoch. */
        boolean matches(String connId, long frameEpoch) {
            return registered && Objects.equals(connectionId, connId) && epoch == frameEpoch;
        }

        /** Arms the 5-second registration completion timeout. */
        void armRegisterTimeout() {
            registerTimeout = timers.schedule(
                    () -> abortAndFail(
                            new DeviceException(new Problem("DEADLINE_EXCEEDED", "Registration timed out", false, 0L, "local")),
                            false),
                    REGISTER_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS);
        }

        /** Cancels the registration timeout once Registered arrives. */
        void cancelRegisterTimeout() {
            ScheduledFuture<?> f = registerTimeout;
            registerTimeout = null;
            if (f != null) {
                f.cancel(false);
            }
        }

        /** Starts periodic business heartbeats and 20s suspect / 30s lease-expiry monitoring. */
        void startHeartbeatLoop() {
            heartbeatTask = timers.scheduleAtFixedRate(
                    this::sendHeartbeat, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
            long checkPeriod = Math.max(50L, Math.min(1_000L, heartbeatMs / 4L));
            livenessTask = timers.scheduleAtFixedRate(
                    this::checkLiveness, checkPeriod, checkPeriod, TimeUnit.MILLISECONDS);
        }

        /** Sends one Heartbeat control frame with a fresh 128-bit hex challenge nonce. */
        private void sendHeartbeat() {
            if (!online || draining || closed || activeSession.get() != this) {
                return;
            }
            String nonce = randomHex128();
            outstandingNonce.set(nonce);
            long load = (long) waiters.activeCount() + (reverseControl != null ? reverseControl.activeCount() : 0L);
            byte[] hbBytes = EnvelopeCodec.encodeHeartbeat(new EnvelopeCodec.HeartbeatFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    connectionId,
                    epoch,
                    manifest.revision(),
                    load,
                    nonce,
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty()));
            if (writer.enqueueControl(hbBytes) == null) {
                abortAndFail(new DeviceException(new Problem("BUSY", "Control queue full for heartbeat", true, 1_000L, "local")), false);
            }
        }

        /** Enforces 20-second suspect admission suspension and 30-second lease expiry. */
        private void checkLiveness() {
            if (!online || draining || closed || activeSession.get() != this) {
                return;
            }
            long now = clock.millis();
            long elapsed = now - lastRenewalMs;
            Lease curLease = lease;
            long expiryThreshold = Math.min(ttlMs, Reconnect.LEASE_EXPIRY_MS);
            long suspectThreshold = Math.min(Reconnect.SUSPECT_THRESHOLD_MS, (expiryThreshold * 2L) / 3L);
            boolean leaseExpired = (curLease != null && now >= curLease.expiresMs()) || elapsed >= expiryThreshold;
            if (leaseExpired) {
                abortAndFail(new DeviceException(new Problem("OFFLINE", "Lease expired without renewal", true, 1_000L, "local")), false);
                return;
            }
            if (elapsed >= suspectThreshold && status == Connection.Status.ONLINE) {
                transition(Connection.Status.SUSPECT, "SUSPECT");
            }
        }

        /** Aborts socket and reports session termination once. */
        void abortAndFail(DeviceException ex, boolean permanent) {
            if (terminated.compareAndSet(false, true)) {
                WebSocket ws = webSocket;
                if (ws != null) {
                    try {
                        ws.abort();
                    } catch (Throwable ignored) {
                        // Already aborted.
                    }
                }
                onSessionTerminated(this, -1, permanent, ex);
            }
        }

        /** Closes socket with a private DEV-C01 violation code. */
        void closeWithViolation(int code, String reason) {
            if (terminated.compareAndSet(false, true)) {
                closeSocketQuietly(webSocket, code, reason);
                onSessionTerminated(
                        this,
                        code,
                        true,
                        new DeviceException(new Problem("PROTOCOL", reason, false, 0L, "local")));
            }
        }

        /** Closes the socket cleanly with RFC 6455 normal closure 1000. */
        void closeNormal() {
            terminated.set(true);
            closeSocketQuietly(webSocket, WebSocket.NORMAL_CLOSURE, "Normal drain");
        }

        /** Cancels all session timers, closes the writer and fails remaining waiters with UNKNOWN. */
        void disposeLocalState() {
            online = false;
            cancelRegisterTimeout();
            ScheduledFuture<?> hb = heartbeatTask;
            heartbeatTask = null;
            if (hb != null) {
                hb.cancel(false);
            }
            ScheduledFuture<?> lv = livenessTask;
            livenessTask = null;
            if (lv != null) {
                lv.cancel(false);
            }
            SerialWriter w = writer;
            if (w != null) {
                w.close(new IllegalStateException("Session closed"));
            }
            waiters.failAll("UNKNOWN", "Transport terminated before response");
        }

        /** Captures socket reference when JDK listener opens. */
        @Override
        public void onOpen(WebSocket ws) {
            this.webSocket = ws;
        }

        /** Dispatches complete reassembled JSON envelopes. */
        @Override
        public void onCompleteText(byte[] utf8Bytes) {
            onFrameReceived(this, utf8Bytes);
        }

        /** Transport Ping/Pong never renews the business lease. */
        @Override
        public void onControlFrame(boolean pong, byte[] payload) {
            // Transport pongs intentionally do NOT advance lastRenewalMs per DEV-T02.
        }

        /** Handles listener framing violation. */
        @Override
        public void onFrameViolation(int closeCode, String reason) {
            if (terminated.compareAndSet(false, true)) {
                onSessionTerminated(
                        this,
                        closeCode,
                        true,
                        new DeviceException(new Problem("PROTOCOL", reason, false, 0L, "local")));
            }
        }

        /** Handles socket close or error notification. */
        @Override
        public void onTerminated(int statusCode, Throwable error) {
            if (terminated.compareAndSet(false, true)) {
                onSessionTerminated(this, statusCode, false, null);
            }
        }
    }

    /**
     * Single-subscriber {@link Flow.Publisher} for {@link DeviceConnector#events()}.
     */
    private final class SingleSubscriberEventPublisher implements Flow.Publisher<ConnectionEvent> {
        private final AtomicBoolean subscribed = new AtomicBoolean();

        /** Registers one subscriber, sending current status first and rejecting any second subscriber. */
        @Override
        public void subscribe(Flow.Subscriber<? super ConnectionEvent> subscriber) {
            Objects.requireNonNull(subscriber, "subscriber");
            if (!subscribed.compareAndSet(false, true)) {
                subscriber.onSubscribe(new Flow.Subscription() {
                    /** Ignores demand on rejected duplicate subscription. */
                    @Override
                    public void request(long n) {}

                    /** Ignores cancel on rejected duplicate subscription. */
                    @Override
                    public void cancel() {}
                });
                subscriber.onError(new IllegalStateException("Events publisher admits only one subscriber"));
                return;
            }
            ConnectionEvent initial;
            boolean alreadyClosed;
            synchronized (lifecycleLock) {
                initial = new ConnectionEvent(status, lastInstalledEpoch.get(), lastCode);
                alreadyClosed = closed;
            }
            EventSubscription sub = new EventSubscription(subscriber, initial, alreadyClosed);
            eventSubscriptions.add(sub);
            subscriber.onSubscribe(sub);
            sub.scheduleDrain();
        }
    }

    /**
     * Bounded 64-event subscription terminating with {@code RESYNC_REQUIRED} on overflow while
     * leaving the underlying connection intact.
     */
    private final class EventSubscription implements Flow.Subscription {
        private final Object lock = new Object();
        private final Flow.Subscriber<? super ConnectionEvent> subscriber;
        private final Deque<ConnectionEvent> queue = new ArrayDeque<>();
        private long demand;
        private boolean cancelled;
        private boolean completed;
        private Throwable terminalError;
        private boolean draining;

        /** Creates a subscription seeded with the initial current status event. */
        EventSubscription(Flow.Subscriber<? super ConnectionEvent> subscriber, ConnectionEvent initial, boolean alreadyClosed) {
            this.subscriber = subscriber;
            this.queue.addLast(initial);
            this.completed = alreadyClosed;
        }

        /** Adds positive demand or terminates the subscription with {@link IllegalArgumentException}. */
        @Override
        public void request(long n) {
            if (n <= 0L) {
                synchronized (lock) {
                    if (cancelled) {
                        return;
                    }
                    terminalError = new IllegalArgumentException("Demand must be positive");
                    queue.clear();
                }
                eventSubscriptions.remove(this);
                scheduleDrain();
                return;
            }
            synchronized (lock) {
                if (cancelled) {
                    return;
                }
                long updated = demand + n;
                demand = updated < 0L ? Long.MAX_VALUE : updated;
            }
            scheduleDrain();
        }

        /** Stops event delivery without affecting active requests or the connection. */
        @Override
        public void cancel() {
            synchronized (lock) {
                cancelled = true;
                queue.clear();
            }
            eventSubscriptions.remove(this);
        }

        /** Enqueues a transition or overflows with {@code RESYNC_REQUIRED} at the 65th pending event. */
        void offer(ConnectionEvent event) {
            synchronized (lock) {
                if (cancelled || completed || terminalError != null) {
                    return;
                }
                if (queue.size() >= MAX_EVENT_BUFFER) {
                    queue.clear();
                    terminalError = new DeviceException(
                            new Problem("RESYNC_REQUIRED", "ConnectionEvent buffer overflow", false, 0L, "local"));
                    eventSubscriptions.remove(this);
                } else {
                    queue.addLast(event);
                }
            }
            scheduleDrain();
        }

        /** Signals normal stream completion on connector shutdown. */
        void complete() {
            synchronized (lock) {
                if (cancelled || terminalError != null) {
                    return;
                }
                completed = true;
            }
            scheduleDrain();
        }

        /** Schedules at most one worker drain loop for this subscriber. */
        void scheduleDrain() {
            synchronized (lock) {
                if (draining || cancelled) {
                    return;
                }
                if (terminalError == null && (!completed || !queue.isEmpty()) && (queue.isEmpty() || demand <= 0L)) {
                    return;
                }
                draining = true;
            }
            workers.execute(this::drainLoop);
        }

        /** Delivers buffered events, error or completion strictly in order on the worker pool. */
        private void drainLoop() {
            while (true) {
                ConnectionEvent next = null;
                Throwable err = null;
                boolean finish = false;
                synchronized (lock) {
                    if (cancelled) {
                        draining = false;
                        return;
                    }
                    if (terminalError != null) {
                        err = terminalError;
                        cancelled = true;
                        draining = false;
                    } else if (!queue.isEmpty() && demand > 0L) {
                        next = queue.pollFirst();
                        if (demand != Long.MAX_VALUE) {
                            demand--;
                        }
                    } else if (completed && queue.isEmpty()) {
                        finish = true;
                        cancelled = true;
                        draining = false;
                    } else {
                        draining = false;
                        return;
                    }
                }
                if (err != null) {
                    try {
                        subscriber.onError(err);
                    } catch (Throwable ignored) {
                        // Isolate subscriber failure.
                    }
                    return;
                }
                if (next != null) {
                    try {
                        subscriber.onNext(next);
                    } catch (Throwable ex) {
                        cancel();
                        synchronized (lock) {
                            draining = false;
                        }
                        return;
                    }
                }
                if (finish) {
                    try {
                        subscriber.onComplete();
                    } catch (Throwable ignored) {
                        // Isolate subscriber failure.
                    }
                    return;
                }
            }
        }
    }
}
