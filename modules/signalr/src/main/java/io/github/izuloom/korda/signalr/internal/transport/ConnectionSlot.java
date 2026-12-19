package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.spi.BodyTooLargeException;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-connection state machine owning logical lifetime, transport binding, physical WebSocket epochs, SSE framing,
 * Long Polling replacement and final drain, FIFO POST upload admission, authentication refresh fencing, deadlines,
 * and single-release capacity ownership. Never invokes host I/O, policy callbacks, scheduler submissions, session
 * callbacks, or writability listeners while holding any lock.
 */
final class ConnectionSlot {

    /** Lifecycle states of one logical connection slot. */
    enum State {
        RESERVED,
        ATTACHED,
        BETWEEN_POLLS,
        DETACHED,
        CLOSING,
        DRAINING_LP,
        REMOVED
    }

    private final TransportEngine engine;
    private final EndpointDescriptor endpoint;
    private final String connectionId;
    private final String lookupToken;
    private final boolean hasPrivateToken;
    private final boolean directWebSocket;

    private final Object stateLock = new Object();
    private final AtomicBoolean permitReleased = new AtomicBoolean(false);
    private final CompletableFuture<Void> retiredFuture = new CompletableFuture<>();
    private final SessionCallbacks sessionCallbacks;

    private State state;
    private TransportKind transportKind;
    private boolean statefulReconnectNegotiated;
    private boolean statefulReconnectActive;
    private Format activeTransferFormat = Format.TEXT;

    private HubIdentity currentIdentity;
    private long identityRevision = 1L;
    private EngineTimer authExpiryTimer;
    private CompletableFuture<Void> refreshChain = CompletableFuture.completedFuture(null);

    private long epochCounter = 0L;
    private long currentEpoch = 0L;
    private TransportSession session;
    private boolean sessionOpened = false;
    private boolean sessionEndRequested = false;
    private boolean sessionClosedNotified = false;
    private boolean closingHandled = false;
    private boolean transportClosed = false;
    private boolean allowFinalPollDrain = true;

    private long inactiveDeadlineNanos = 0L;
    private long inactiveTimerGen = 0L;
    private EngineTimer inactiveTimer;

    private WsEpoch activeWs;
    private boolean wsReplacementInProgress = false;
    private SseOutput activeSse;

    private LongPollOutput lpOutput;
    private PollAttempt activePoll;
    private PollAttempt queuedSuccessor;
    private long pollGenCounter = 0L;

    private byte[] sealedDrainBatch;
    private int sealedDrainBytesCharged = 0;
    private PollAttempt drainReservedReader;
    private boolean drainClaimed = false;

    private UploadAttempt activeUpload;
    private final ArrayDeque<UploadAttempt> uploadQueue = new ArrayDeque<>();

    /**
     * Creates a new connection slot in either {@link State#RESERVED} (for negotiated connections) or
     * {@link State#ATTACHED} (for direct WebSocket upgrades).
     *
     * @param engine owning transport engine
     * @param endpoint immutable registered endpoint descriptor
     * @param connectionId public 22-character connection identifier
     * @param lookupToken lookup key (same as {@code connectionId} for v0/direct WS, distinct private token for v1)
     * @param hasPrivateToken {@code true} for v1 negotiated connections carrying a distinct private token
     * @param directWebSocket {@code true} for direct WebSocket connections opened without negotiation
     * @param statefulReconnectNegotiated {@code true} if negotiation enabled stateful reconnect
     * @param initialIdentity verified initial caller identity
     * @param initialState initial lifecycle state ({@link State#RESERVED} or {@link State#ATTACHED})
     */
    ConnectionSlot(
            TransportEngine engine,
            EndpointDescriptor endpoint,
            String connectionId,
            String lookupToken,
            boolean hasPrivateToken,
            boolean directWebSocket,
            boolean statefulReconnectNegotiated,
            HubIdentity initialIdentity,
            State initialState) {
        this.engine = engine;
        this.endpoint = endpoint;
        this.connectionId = connectionId;
        this.lookupToken = lookupToken;
        this.hasPrivateToken = hasPrivateToken;
        this.directWebSocket = directWebSocket;
        this.statefulReconnectNegotiated = statefulReconnectNegotiated;
        this.currentIdentity = initialIdentity;
        this.state = initialState;
        this.sessionCallbacks = new SlotSessionCallbacks();
        if (directWebSocket) {
            this.transportKind = TransportKind.WEBSOCKETS;
        }
        engine.onStateEnter(initialState);
    }

    /**
     * Returns the registered endpoint descriptor to which this connection has permanent affinity.
     *
     * @return immutable endpoint descriptor
     */
    EndpointDescriptor endpoint() {
        return endpoint;
    }

    /**
     * Returns the public 22-character connection identifier.
     *
     * @return public connection ID
     */
    String connectionId() {
        return connectionId;
    }

    /**
     * Returns the registry lookup token for this connection.
     *
     * @return lookup token
     */
    String lookupToken() {
        return lookupToken;
    }

    /**
     * Returns whether this connection was negotiated with v1 and owns a distinct private token.
     *
     * @return {@code true} if v1 private token is present
     */
    boolean hasPrivateToken() {
        return hasPrivateToken;
    }

    /**
     * Returns a future settling once this slot has reached {@link State#REMOVED} and released its permit.
     *
     * @return retirement future
     */
    CompletableFuture<Void> retiredFuture() {
        return retiredFuture;
    }

    /**
     * Starts the 15-second reservation inactivity deadline immediately after publishing a negotiated slot.
     */
    void armReservationTimer() {
        long gen;
        long deadline;
        synchronized (stateLock) {
            if (state != State.RESERVED) {
                return;
            }
            cancelInactiveTimerLocked();
            gen = ++inactiveTimerGen;
            deadline = engine.nanoNow() + TransportConstants.INACTIVE_TIMEOUT_NANOS;
            inactiveDeadlineNanos = deadline;
        }
        scheduleInactiveTimerOutsideLock(gen, deadline, TransportConstants.INACTIVE_TIMEOUT_NANOS);
    }

    /**
     * Removes an unclaimed negotiated reservation if delivery of the negotiate HTTP response failed.
     */
    void removeIfUnclaimedReservation() {
        boolean shouldFinalize = false;
        synchronized (stateLock) {
            if (state == State.RESERVED) {
                cancelInactiveTimerLocked();
                cancelAuthExpiryTimerLocked();
                engine.removeLookup(this);
                transitionStateLocked(State.REMOVED);
                shouldFinalize = true;
            }
        }
        if (shouldFinalize) {
            completeRetirement();
        }
    }

    /**
     * Checks whether this slot has already passed its monotonic inactivity/drain deadline or UTC authentication
     * expiration deadline even if the scheduler has not fired yet, retiring it immediately if expired.
     *
     * @return {@code true} if the slot was expired and retired
     */
    boolean expireIfOverdue() {
        long nowNanos = engine.nanoNow();
        Instant nowUtc = engine.utcNow();
        boolean expiredInactive = false;
        boolean expiredDrain = false;
        boolean expiredAuth = false;
        synchronized (stateLock) {
            if (state == State.REMOVED) {
                return true;
            }
            if ((state == State.RESERVED || state == State.BETWEEN_POLLS || state == State.DETACHED)
                    && inactiveDeadlineNanos > 0L
                    && nowNanos >= inactiveDeadlineNanos) {
                expiredInactive = true;
            } else if (state == State.DRAINING_LP
                    && inactiveDeadlineNanos > 0L
                    && nowNanos >= inactiveDeadlineNanos) {
                expiredDrain = true;
            } else if (endpoint.closeOnAuthenticationExpiration()
                    && (state == State.ATTACHED || state == State.BETWEEN_POLLS || state == State.DETACHED
                            || state == State.DRAINING_LP)
                    && currentIdentity != null
                    && currentIdentity.expiresAt().isPresent()
                    && !currentIdentity.expiresAt().get().isAfter(nowUtc)) {
                expiredAuth = true;
            }
        }
        if (expiredInactive) {
            handleInactiveExpiration();
            return true;
        }
        if (expiredDrain) {
            expireDrainingLp();
            return true;
        }
        if (expiredAuth) {
            terminateConnection(TransportEndCause.UNAUTHORIZED, false, false);
            return true;
        }
        return false;
    }

    /**
     * Handles a direct WebSocket upgrade on a newly allocated slot, invoking {@link Exchange#upgrade(SocketListener)}
     * synchronously on the calling request thread.
     *
     * @param exchange host WebSocket exchange
     * @return observation-only completion stage tracking the upgraded socket lifetime
     */
    CompletionStage<Void> handleDirectWebSocket(Exchange exchange) {
        return startInitialWebSocketUpgrade(exchange, currentIdentity);
    }

    /**
     * Handles a negotiated WebSocket upgrade (initial activation or stateful reconnect replacement) synchronously
     * choosing either {@link Exchange#start(int, java.util.Map)} or {@link Exchange#upgrade(SocketListener)} before
     * returning on the caller thread.
     *
     * @param exchange host WebSocket exchange
     * @return observation-only completion stage tracking this exchange
     */
    CompletionStage<Void> handleNegotiatedWebSocket(Exchange exchange) {
        HubIdentity incoming = exchange.request().identity();
        if (expireIfOverdue()) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }

        State snapState;
        TransportKind snapKind;
        HubIdentity snapIdentity;
        long snapRevision;
        long snapEpoch;
        boolean snapStatefulActive;
        synchronized (stateLock) {
            snapState = state;
            snapKind = transportKind;
            snapIdentity = currentIdentity;
            snapRevision = identityRevision;
            snapEpoch = currentEpoch;
            snapStatefulActive = statefulReconnectActive;
        }

        if (snapState == State.DRAINING_LP || snapState == State.REMOVED) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }
        if (snapState == State.CLOSING) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, false);
        }
        if (!TransportConstants.sameStableOwner(snapIdentity, incoming)) {
            return TransportConstants.writePlainResponse(exchange, 403, TransportConstants.BODY_USER_CHANGED, false);
        }
        if (snapState != State.RESERVED && snapKind != TransportKind.WEBSOCKETS) {
            return TransportConstants.writePlainResponse(
                    exchange, 400, TransportConstants.BODY_CANNOT_CHANGE_TRANSPORTS, false);
        }

        if (snapState == State.RESERVED) {
            boolean claimedInitial = false;
            int rejectStatus = 0;
            byte[] rejectBody = TransportConstants.EMPTY_BYTES;
            synchronized (stateLock) {
                if (state != State.RESERVED) {
                    if (state == State.CLOSING || state == State.REMOVED || state == State.DRAINING_LP) {
                        rejectStatus = 404;
                    } else if (transportKind != TransportKind.WEBSOCKETS) {
                        rejectStatus = 400;
                        rejectBody = TransportConstants.BODY_CANNOT_CHANGE_TRANSPORTS;
                    } else {
                        rejectStatus = 409;
                    }
                } else if (inactiveDeadlineNanos <= 0L || engine.nanoNow() < inactiveDeadlineNanos) {
                    cancelInactiveTimerLocked();
                    transportKind = TransportKind.WEBSOCKETS;
                    currentIdentity = incoming;
                    transitionStateLocked(State.ATTACHED);
                    claimedInitial = true;
                }
            }
            if (rejectStatus != 0) {
                return TransportConstants.writePlainResponse(exchange, rejectStatus, rejectBody, false);
            }
            if (claimedInitial) {
                return startInitialWebSocketUpgrade(exchange, incoming);
            }
            handleInactiveExpiration();
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }

        // Already bound to WebSockets: only eligible stateful reconnect may replace
        if (!snapStatefulActive) {
            return TransportConstants.writePlainResponse(exchange, 409, TransportConstants.EMPTY_BYTES, false);
        }

        // Perform synchronous implicit refresh policy evaluation outside stateLock if enabled
        PendingRefresh pendingRefresh = null;
        if (endpoint.authenticationRefresh()) {
            ImplicitRefreshOutcome outcome = evaluateImplicitRefresh(snapIdentity, incoming, snapRevision, snapEpoch);
            switch (outcome.kind) {
                case PERMISSION_DENIED -> {
                    terminateConnection(TransportEndCause.UNAUTHORIZED, false, false);
                    return TransportConstants.writeJsonResponse(
                            exchange,
                            403,
                            NegotiationCodec.encodeRefreshError("permission_change_rejected"),
                            false);
                }
                case EXPIRED -> {
                    return TransportConstants.writePlainResponse(exchange, 401, TransportConstants.EMPTY_BYTES, false);
                }
                case REMOVED -> {
                    return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, false);
                }
                case APPLY -> pendingRefresh = new PendingRefresh(snapRevision, incoming);
                case SKIP -> {}
            }
        }

        if (expireIfOverdue()) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }

        boolean claimedReplacement = false;
        int rejectStatus = 0;
        synchronized (stateLock) {
            if (state == State.CLOSING || state == State.REMOVED || state == State.DRAINING_LP) {
                rejectStatus = 404;
            } else if (!statefulReconnectActive || wsReplacementInProgress) {
                rejectStatus = 409;
            } else if (state != State.DETACHED
                    || inactiveDeadlineNanos <= 0L
                    || engine.nanoNow() < inactiveDeadlineNanos) {
                wsReplacementInProgress = true;
                claimedReplacement = true;
            }
        }
        if (rejectStatus != 0) {
            return TransportConstants.writePlainResponse(exchange, rejectStatus, TransportConstants.EMPTY_BYTES, false);
        }
        if (claimedReplacement) {
            return startReplacementWebSocketUpgrade(exchange, pendingRefresh);
        }
        handleInactiveExpiration();
        return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
    }

    /**
     * Handles an SSE {@code GET P?id=...} attachment request.
     *
     * @param exchange host SSE exchange
     * @return observation-only completion stage tracking the SSE stream lifetime
     */
    CompletionStage<Void> handleSse(Exchange exchange) {
        HubIdentity incoming = exchange.request().identity();
        if (expireIfOverdue()) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }

        State snapState;
        TransportKind snapKind;
        HubIdentity snapIdentity;
        synchronized (stateLock) {
            snapState = state;
            snapKind = transportKind;
            snapIdentity = currentIdentity;
        }

        if (snapState == State.DRAINING_LP || snapState == State.REMOVED) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }
        if (snapState == State.CLOSING) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, false);
        }
        if (!TransportConstants.sameStableOwner(snapIdentity, incoming)) {
            return TransportConstants.writePlainResponse(exchange, 403, TransportConstants.BODY_USER_CHANGED, false);
        }
        if (snapState != State.RESERVED && snapKind != TransportKind.SERVER_SENT_EVENTS) {
            return TransportConstants.writePlainResponse(
                    exchange, 400, TransportConstants.BODY_CANNOT_CHANGE_TRANSPORTS, false);
        }

        SseOutput sseOut = null;
        int rejectStatus = 0;
        byte[] rejectBody = TransportConstants.EMPTY_BYTES;
        synchronized (stateLock) {
            if (state != State.RESERVED) {
                if (state == State.CLOSING || state == State.REMOVED || state == State.DRAINING_LP) {
                    rejectStatus = 404;
                } else if (transportKind != TransportKind.SERVER_SENT_EVENTS) {
                    rejectStatus = 400;
                    rejectBody = TransportConstants.BODY_CANNOT_CHANGE_TRANSPORTS;
                } else {
                    rejectStatus = 409;
                }
            } else if (inactiveDeadlineNanos <= 0L || engine.nanoNow() < inactiveDeadlineNanos) {
                cancelInactiveTimerLocked();
                transportKind = TransportKind.SERVER_SENT_EVENTS;
                statefulReconnectNegotiated = false;
                statefulReconnectActive = false;
                currentIdentity = incoming;
                long assignedEpoch = ++epochCounter;
                currentEpoch = assignedEpoch;
                transitionStateLocked(State.ATTACHED);
                sseOut = new SseOutput(exchange, assignedEpoch);
                activeSse = sseOut;
            }
        }
        if (rejectStatus != 0) {
            return TransportConstants.writePlainResponse(exchange, rejectStatus, rejectBody, false);
        }
        if (sseOut == null) {
            handleInactiveExpiration();
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }

        scheduleAuthExpiryTimerOutsideLock();
        sseOut.startOpeningAndSession(incoming);
        return sseOut.exchangeDone.minimalCompletionStage();
    }

    /**
     * Handles a Long Polling {@code GET P?id=...} request (initial activation, live poll, replacement, or HTTP-11
     * final drain claim).
     *
     * @param exchange host LP GET exchange
     * @return observation-only completion stage tracking this poll exchange
     */
    CompletionStage<Void> handleLongPollGet(Exchange exchange) {
        HubIdentity incoming = exchange.request().identity();
        if (expireIfOverdue()) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, true);
        }

        State snapState;
        TransportKind snapKind;
        HubIdentity snapIdentity;
        long snapRevision;
        long snapEpoch;
        synchronized (stateLock) {
            snapState = state;
            snapKind = transportKind;
            snapIdentity = currentIdentity;
            snapRevision = identityRevision;
            snapEpoch = currentEpoch;
        }

        if (snapState == State.REMOVED) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, true);
        }
        if (snapState == State.DRAINING_LP) {
            return handleDrainingLongPollGet(exchange, incoming);
        }
        if (snapState == State.CLOSING) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, true);
        }
        if (!TransportConstants.sameStableOwner(snapIdentity, incoming)) {
            return TransportConstants.writePlainResponse(exchange, 403, TransportConstants.BODY_USER_CHANGED, true);
        }
        if (snapState != State.RESERVED && snapKind != TransportKind.LONG_POLLING) {
            return TransportConstants.writePlainResponse(
                    exchange, 400, TransportConstants.BODY_CANNOT_CHANGE_TRANSPORTS, true);
        }

        // Initial activation
        if (snapState == State.RESERVED) {
            PollAttempt initialPoll = null;
            LongPollOutput output = null;
            long assignedEpoch = 0L;
            synchronized (stateLock) {
                if (state == State.RESERVED
                        && (inactiveDeadlineNanos <= 0L || engine.nanoNow() < inactiveDeadlineNanos)) {
                    cancelInactiveTimerLocked();
                    transportKind = TransportKind.LONG_POLLING;
                    statefulReconnectNegotiated = false;
                    statefulReconnectActive = false;
                    currentIdentity = incoming;
                    assignedEpoch = ++epochCounter;
                    currentEpoch = assignedEpoch;
                    output = new LongPollOutput(assignedEpoch);
                    lpOutput = output;
                    initialPoll = new PollAttempt(exchange, ++pollGenCounter, true);
                    initialPoll.claimedData = true;
                    activePoll = initialPoll;
                    transitionStateLocked(State.ATTACHED);
                }
            }
            if (initialPoll != null) {
                scheduleAuthExpiryTimerOutsideLock();
                openSessionOutsideLock(incoming, assignedEpoch, TransportKind.LONG_POLLING, false, output);
                runInitialEmptyLongPoll(initialPoll);
                return initialPoll.exchangeDone.minimalCompletionStage();
            }
            if (expireIfOverdue()) {
                return TransportConstants.writePlainResponse(
                        exchange, 404, TransportConstants.BODY_NO_CONNECTION, true);
            }
            synchronized (stateLock) {
                snapState = state;
                snapKind = transportKind;
                snapIdentity = currentIdentity;
                snapRevision = identityRevision;
                snapEpoch = currentEpoch;
            }
            if (snapState == State.DRAINING_LP) {
                return handleDrainingLongPollGet(exchange, incoming);
            }
            if (snapState == State.CLOSING || snapState == State.REMOVED) {
                return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, true);
            }
            if (snapKind != TransportKind.LONG_POLLING) {
                return TransportConstants.writePlainResponse(
                        exchange, 400, TransportConstants.BODY_CANNOT_CHANGE_TRANSPORTS, true);
            }
        }

        // Subsequent live LP poll: evaluate implicit refresh if enabled
        if (endpoint.authenticationRefresh()) {
            ImplicitRefreshOutcome outcome = evaluateImplicitRefresh(snapIdentity, incoming, snapRevision, snapEpoch);
            switch (outcome.kind) {
                case PERMISSION_DENIED -> {
                    terminateConnection(TransportEndCause.UNAUTHORIZED, false, false);
                    return TransportConstants.writeJsonResponse(
                            exchange,
                            403,
                            NegotiationCodec.encodeRefreshError("permission_change_rejected"),
                            true);
                }
                case EXPIRED -> {
                    return TransportConstants.writePlainResponse(exchange, 401, TransportConstants.EMPTY_BYTES, true);
                }
                case REMOVED -> {
                    return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, true);
                }
                case APPLY -> commitAcceptedRefresh(snapRevision, snapEpoch, incoming);
                case SKIP -> {}
            }
        }

        if (expireIfOverdue()) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, true);
        }

        PollAttempt incomingPoll = null;
        PollAttempt pollToCancel204 = null;
        byte[] immediateBatch = null;
        boolean needsWaitTimer = false;
        long waitDeadline = 0L;
        boolean delegateToDrain = false;
        int rejectStatus = 0;

        synchronized (stateLock) {
            if (state == State.DRAINING_LP) {
                delegateToDrain = true;
            } else if (state == State.CLOSING || state == State.REMOVED) {
                rejectStatus = 404;
            } else if (activePoll == null) {
                cancelInactiveTimerLocked();
                transitionStateLocked(State.ATTACHED);
                incomingPoll = new PollAttempt(exchange, ++pollGenCounter, false);
                activePoll = incomingPoll;
                immediateBatch = lpOutput.drainQueueForPollLocked();
                if (immediateBatch != null) {
                    incomingPoll.claimedData = true;
                } else {
                    waitDeadline = engine.nanoNow() + TransportConstants.POLL_WAIT_TIMEOUT_NANOS;
                    incomingPoll.waitDeadlineNanos = waitDeadline;
                    needsWaitTimer = true;
                }
            } else if (queuedSuccessor == null) {
                incomingPoll = new PollAttempt(exchange, ++pollGenCounter, false);
                queuedSuccessor = incomingPoll;
                if (!activePoll.claimedData && activePoll.claimOutcome()) {
                    cancelPollWaitTimerLocked(activePoll);
                    pollToCancel204 = activePoll;
                }
            } else {
                rejectStatus = 409;
            }
        }

        if (rejectStatus != 0) {
            return TransportConstants.writePlainResponse(exchange, rejectStatus, TransportConstants.EMPTY_BYTES, true);
        }
        if (delegateToDrain) {
            return handleDrainingLongPollGet(exchange, incoming);
        }

        if (needsWaitTimer) {
            schedulePollWaitTimerOutsideLock(incomingPoll, waitDeadline, TransportConstants.POLL_WAIT_TIMEOUT_NANOS);
        }
        if (pollToCancel204 != null) {
            watchPollDisconnect(incomingPoll);
            finishReplacedPoll204(pollToCancel204);
        } else if (immediateBatch != null) {
            writeLongPollDataBatch(incomingPoll, immediateBatch, false);
        } else {
            watchPollDisconnect(incomingPoll);
        }

        return incomingPoll.exchangeDone.minimalCompletionStage();
    }

    /**
     * Handles an LP GET arriving while this slot is in {@link State#DRAINING_LP} (HTTP-11 single final response).
     *
     * @param exchange incoming LP GET exchange
     * @param incoming verified caller identity
     * @return observation-only completion stage
     */
    private CompletionStage<Void> handleDrainingLongPollGet(Exchange exchange, HubIdentity incoming) {
        if (expireIfOverdue()) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, true);
        }

        PollAttempt winner = null;
        byte[] claimedBatch = null;
        boolean expired = false;
        int rejectStatus = 0;
        byte[] rejectBody = TransportConstants.EMPTY_BYTES;

        synchronized (stateLock) {
            if (state != State.DRAINING_LP || drainClaimed || sealedDrainBatch == null) {
                rejectStatus = 404;
                rejectBody = TransportConstants.BODY_NO_CONNECTION;
            } else if (inactiveDeadlineNanos > 0L && engine.nanoNow() >= inactiveDeadlineNanos) {
                expired = true;
            } else if (!TransportConstants.sameStableOwner(currentIdentity, incoming)) {
                rejectStatus = 403;
                rejectBody = TransportConstants.BODY_USER_CHANGED;
            } else if (!currentIdentity.authenticated() && !hasPrivateToken) {
                rejectStatus = 404;
                rejectBody = TransportConstants.BODY_NO_CONNECTION;
            } else if (drainReservedReader != null) {
                rejectStatus = 409;
            } else if (activePoll != null) {
                winner = new PollAttempt(exchange, ++pollGenCounter, false);
                drainReservedReader = winner;
            } else {
                drainClaimed = true;
                claimedBatch = sealedDrainBatch;
                sealedDrainBatch = null;
                cancelInactiveTimerLocked();
                engine.removeLookup(this);
                transitionStateLocked(State.CLOSING);
                winner = new PollAttempt(exchange, ++pollGenCounter, false);
                winner.claimedData = true;
                activePoll = winner;
            }
        }

        if (rejectStatus != 0) {
            return TransportConstants.writePlainResponse(exchange, rejectStatus, rejectBody, true);
        }
        if (expired) {
            expireDrainingLp();
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, true);
        }

        if (claimedBatch != null) {
            writeLongPollDataBatch(winner, claimedBatch, true);
        } else {
            watchPollDisconnect(winner);
        }
        return winner.exchangeDone.minimalCompletionStage();
    }

    /**
     * Handles {@code POST P?id=...} raw byte upload for an activated SSE or Long Polling connection with FIFO
     * single-reader admission, bounded queue of 16, 10-second active read timeout, and 65,536-byte cap.
     *
     * @param exchange host POST exchange
     * @return observation-only completion stage
     */
    CompletionStage<Void> handlePostUpload(Exchange exchange) {
        HubIdentity incoming = exchange.request().identity();
        if (expireIfOverdue()) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }

        State snapState;
        TransportKind snapKind;
        HubIdentity snapIdentity;
        synchronized (stateLock) {
            snapState = state;
            snapKind = transportKind;
            snapIdentity = currentIdentity;
        }

        if (snapState == State.DRAINING_LP || snapState == State.REMOVED) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }
        if (snapState == State.CLOSING) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, false);
        }
        if (!TransportConstants.sameStableOwner(snapIdentity, incoming)) {
            return TransportConstants.writePlainResponse(exchange, 403, TransportConstants.BODY_USER_CHANGED, false);
        }
        if (snapState == State.RESERVED) {
            return TransportConstants.writePlainResponse(exchange, 409, TransportConstants.EMPTY_BYTES, false);
        }
        if (snapKind == TransportKind.WEBSOCKETS) {
            return TransportConstants.writePlainResponse(
                    exchange, 405, TransportConstants.BODY_POST_NOT_ALLOWED_WS, false);
        }

        UploadAttempt attempt = new UploadAttempt(exchange, incoming);
        boolean startNow = false;
        int rejectStatus = 0;
        byte[] rejectBody = TransportConstants.EMPTY_BYTES;
        synchronized (stateLock) {
            if (state == State.DRAINING_LP || state == State.REMOVED) {
                rejectStatus = 404;
                rejectBody = TransportConstants.BODY_NO_CONNECTION;
            } else if (state == State.CLOSING) {
                rejectStatus = 404;
            } else if (state == State.RESERVED) {
                rejectStatus = 409;
            } else if (activeUpload == null) {
                activeUpload = attempt;
                startNow = true;
            } else if (uploadQueue.size() < TransportConstants.MAX_QUEUED_UPLOADS) {
                uploadQueue.addLast(attempt);
            } else {
                rejectStatus = 503;
            }
        }
        if (rejectStatus != 0) {
            return TransportConstants.writePlainResponse(exchange, rejectStatus, rejectBody, false);
        }

        if (startNow) {
            beginUploadRead(attempt);
        } else {
            watchQueuedUploadDisconnect(attempt);
        }
        return attempt.exchangeDone.minimalCompletionStage();
    }

    /**
     * Handles {@code DELETE P?id=...} termination for Long Polling connections.
     *
     * @param exchange host DELETE exchange
     * @return observation-only completion stage
     */
    CompletionStage<Void> handleDelete(Exchange exchange) {
        HubIdentity incoming = exchange.request().identity();
        if (expireIfOverdue()) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }

        State snapState;
        TransportKind snapKind;
        HubIdentity snapIdentity;
        synchronized (stateLock) {
            snapState = state;
            snapKind = transportKind;
            snapIdentity = currentIdentity;
        }

        if (snapState == State.DRAINING_LP || snapState == State.REMOVED) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }
        if (snapState == State.CLOSING) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, false);
        }
        if (!TransportConstants.sameStableOwner(snapIdentity, incoming)) {
            return TransportConstants.writePlainResponse(exchange, 403, TransportConstants.BODY_USER_CHANGED, false);
        }
        if (snapKind != TransportKind.LONG_POLLING) {
            return TransportConstants.writePlainResponse(
                    exchange, 400, TransportConstants.BODY_CANNOT_DELETE_NON_LP, false);
        }

        boolean wonTermination;
        synchronized (stateLock) {
            if (state == State.CLOSING || state == State.DRAINING_LP || state == State.REMOVED) {
                wonTermination = false;
            } else {
                allowFinalPollDrain = false;
                wonTermination = true;
            }
        }
        if (!wonTermination) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, false);
        }

        terminateConnection(TransportEndCause.ORDERLY_CLOSE, false, false);
        return TransportConstants.writePlainResponse(exchange, 202, TransportConstants.EMPTY_BYTES, false);
    }

    /**
     * Handles explicit {@code POST P/refresh?id=...} credential renewal when enabled on the endpoint.
     *
     * @param exchange host refresh exchange
     * @return observation-only completion stage
     */
    CompletionStage<Void> handleExplicitRefresh(Exchange exchange) {
        HubIdentity proposed = exchange.request().identity();
        if (expireIfOverdue()) {
            return TransportConstants.writeJsonResponse(
                    exchange, 404, NegotiationCodec.encodeRefreshError("connection_not_found"), false);
        }

        if (!hasPrivateToken || directWebSocket) {
            return TransportConstants.writeJsonResponse(
                    exchange, 400, NegotiationCodec.encodeRefreshError("unsupported_negotiate_version"), false);
        }

        State snapState;
        HubIdentity snapIdentity;
        long snapRevision;
        long snapEpoch;
        synchronized (stateLock) {
            snapState = state;
            snapIdentity = currentIdentity;
            snapRevision = identityRevision;
            snapEpoch = currentEpoch;
        }

        if (snapState == State.CLOSING || snapState == State.DRAINING_LP || snapState == State.REMOVED) {
            return TransportConstants.writeJsonResponse(
                    exchange, 404, NegotiationCodec.encodeRefreshError("connection_not_found"), false);
        }

        if (!TransportConstants.sameStableOwner(snapIdentity, proposed)) {
            return TransportConstants.writeJsonResponse(
                    exchange, 403, NegotiationCodec.encodeRefreshError("user_changed"), false);
        }

        if (isStaleExpiration(snapIdentity.expiresAt(), proposed.expiresAt())) {
            OptionalInt ttl = NegotiationCodec.computeTokenLifetimeSeconds(proposed, engine.utcNow());
            return TransportConstants.writeJsonResponse(
                    exchange, 200, NegotiationCodec.encodeRefreshSuccess(ttl), false);
        }

        boolean allowed;
        try {
            allowed = endpoint.access().allowRefresh(endpoint.path(), snapIdentity, proposed);
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
            allowed = false;
        }

        Instant now = engine.utcNow();
        if (proposed.expiresAt().isPresent() && !proposed.expiresAt().get().isAfter(now)) {
            return TransportConstants.writePlainResponse(exchange, 401, TransportConstants.EMPTY_BYTES, false);
        }

        boolean superseded = false;
        boolean removed = false;
        boolean committed = false;
        boolean shouldNotifySession = false;
        long targetEpoch = 0L;
        synchronized (stateLock) {
            if (state == State.CLOSING || state == State.DRAINING_LP || state == State.REMOVED) {
                removed = true;
            } else if (identityRevision != snapRevision
                    || currentEpoch != snapEpoch
                    || isStaleExpiration(currentIdentity.expiresAt(), proposed.expiresAt())) {
                superseded = true;
            } else if (allowed) {
                identityRevision++;
                currentIdentity = proposed;
                committed = true;
                if (sessionOpened && session != null) {
                    shouldNotifySession = true;
                    targetEpoch = currentEpoch;
                }
            }
        }

        if (removed) {
            return TransportConstants.writeJsonResponse(
                    exchange, 404, NegotiationCodec.encodeRefreshError("connection_not_found"), false);
        }
        if (superseded) {
            OptionalInt ttl = NegotiationCodec.computeTokenLifetimeSeconds(proposed, engine.utcNow());
            return TransportConstants.writeJsonResponse(
                    exchange, 200, NegotiationCodec.encodeRefreshSuccess(ttl), false);
        }
        if (!allowed) {
            return TransportConstants.writeJsonResponse(
                    exchange, 403, NegotiationCodec.encodeRefreshError("permission_change_rejected"), false);
        }
        if (committed) {
            scheduleAuthExpiryTimerOutsideLock();
        }

        if (!shouldNotifySession) {
            OptionalInt ttl = NegotiationCodec.computeTokenLifetimeSeconds(proposed, engine.utcNow());
            return TransportConstants.writeJsonResponse(
                    exchange, 200, NegotiationCodec.encodeRefreshSuccess(ttl), false);
        }

        CompletionStage<Void> refreshStage = enqueueSessionRefresh(targetEpoch, proposed);
        CompletableFuture<Void> done = new CompletableFuture<>();
        refreshStage.whenComplete((ignored, err) -> {
            OptionalInt ttl = NegotiationCodec.computeTokenLifetimeSeconds(proposed, engine.utcNow());
            TransportConstants.writeJsonResponse(exchange, 200, NegotiationCodec.encodeRefreshSuccess(ttl), false)
                    .whenComplete((wIgnored, wErr) -> done.complete(null));
        });
        return done.minimalCompletionStage();
    }

    /**
     * Terminates this connection during server shutdown, releasing reservations and draining polls immediately and
     * ending any active hub session with {@link TransportEndCause#SERVER_SHUTDOWN}.
     */
    void shutdownSlot() {
        State current;
        synchronized (stateLock) {
            current = state;
            if (current == State.REMOVED) {
                return;
            }
            allowFinalPollDrain = false;
        }
        if (current == State.RESERVED) {
            removeIfUnclaimedReservation();
            return;
        }
        if (current == State.DRAINING_LP) {
            expireDrainingLp();
            return;
        }
        terminateConnection(TransportEndCause.SERVER_SHUTDOWN, false, true);
    }

    /**
     * Initiates the first WebSocket upgrade synchronously on the request thread, installing epoch 1 on {@code onOpen}
     * and retiring the slot completely if the upgrade fails before opening.
     *
     * @param exchange host WebSocket exchange
     * @param initialIdentity verified caller identity
     * @return observation-only exchange completion stage
     */
    private CompletionStage<Void> startInitialWebSocketUpgrade(Exchange exchange, HubIdentity initialIdentity) {
        long assignedEpoch;
        synchronized (stateLock) {
            assignedEpoch = ++epochCounter;
            currentEpoch = assignedEpoch;
        }
        WsEpoch wsEpoch = new WsEpoch(exchange, assignedEpoch, true, initialIdentity, null);
        return invokeWebSocketUpgradeSynchronously(wsEpoch);
    }

    /**
     * Initiates a stateful WebSocket replacement upgrade synchronously on the request thread without disturbing the
     * existing detached deadline or live socket until {@code onOpen} fires.
     *
     * @param exchange replacement WebSocket exchange
     * @param pendingRefresh optional accepted implicit refresh for replacement
     * @return observation-only exchange completion stage
     */
    private CompletionStage<Void> startReplacementWebSocketUpgrade(Exchange exchange, PendingRefresh pendingRefresh) {
        WsEpoch wsEpoch = new WsEpoch(exchange, 0L, false, exchange.request().identity(), pendingRefresh);
        return invokeWebSocketUpgradeSynchronously(wsEpoch);
    }

    /**
     * Calls {@link Exchange#upgrade(SocketListener)} synchronously on the calling thread and wires pre-open disconnect,
     * upgrade stage completion, and reentrant {@code onOpen} arbitration.
     *
     * @param wsEpoch pending WebSocket epoch controller
     * @return observation-only exchange completion stage
     */
    private CompletionStage<Void> invokeWebSocketUpgradeSynchronously(WsEpoch wsEpoch) {
        wsEpoch.exchange.disconnected().whenComplete((ignored, err) -> wsEpoch.onDisconnected());
        CompletionStage<SocketWriter> upgradeStage;
        try {
            upgradeStage = wsEpoch.exchange.upgrade(wsEpoch);
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
            wsEpoch.onPreOpenFailure();
            return wsEpoch.exchangeDone.minimalCompletionStage();
        }
        upgradeStage.whenComplete((writer, err) -> {
            if (err != null) {
                wsEpoch.onPreOpenFailure();
            } else if (writer != null) {
                wsEpoch.onOpen(writer);
            } else {
                wsEpoch.onPreOpenFailure();
            }
        });
        return wsEpoch.exchangeDone.minimalCompletionStage();
    }

    /**
     * Evaluates an implicit refresh policy decision outside {@code stateLock} for an LP poll or WS replacement.
     *
     * @param snapIdentity snapshotted current identity
     * @param proposed incoming verified request identity
     * @param snapRevision snapshotted identity revision
     * @param snapEpoch snapshotted physical epoch
     * @return categorized outcome indicating apply, skip, permission denial, expiry, or removal
     */
    private ImplicitRefreshOutcome evaluateImplicitRefresh(
            HubIdentity snapIdentity, HubIdentity proposed, long snapRevision, long snapEpoch) {
        if (proposed.equals(snapIdentity)) {
            return new ImplicitRefreshOutcome(ImplicitRefreshKind.SKIP);
        }
        if (isStaleExpiration(snapIdentity.expiresAt(), proposed.expiresAt())) {
            return new ImplicitRefreshOutcome(ImplicitRefreshKind.SKIP);
        }
        boolean allowed;
        try {
            allowed = endpoint.access().allowRefresh(endpoint.path(), snapIdentity, proposed);
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
            allowed = false;
        }
        Instant now = engine.utcNow();
        if (proposed.expiresAt().isPresent() && !proposed.expiresAt().get().isAfter(now)) {
            return new ImplicitRefreshOutcome(ImplicitRefreshKind.EXPIRED);
        }
        synchronized (stateLock) {
            if (state == State.CLOSING || state == State.REMOVED || state == State.DRAINING_LP) {
                return new ImplicitRefreshOutcome(ImplicitRefreshKind.REMOVED);
            }
            if (identityRevision != snapRevision
                    || currentEpoch != snapEpoch
                    || isStaleExpiration(currentIdentity.expiresAt(), proposed.expiresAt())) {
                return new ImplicitRefreshOutcome(ImplicitRefreshKind.SKIP);
            }
        }
        return new ImplicitRefreshOutcome(allowed ? ImplicitRefreshKind.APPLY : ImplicitRefreshKind.PERMISSION_DENIED);
    }

    /**
     * Atomically commits an accepted implicit refresh if the snapshot revision is still current and publishes it to
     * the hub session in serialized revision order.
     *
     * @param snapRevision snapshotted identity revision
     * @param snapEpoch snapshotted physical epoch
     * @param proposed accepted replacement identity
     */
    private void commitAcceptedRefresh(long snapRevision, long snapEpoch, HubIdentity proposed) {
        boolean committed = false;
        boolean notifySession = false;
        long targetEpoch = 0L;
        synchronized (stateLock) {
            if (state == State.CLOSING || state == State.REMOVED || state == State.DRAINING_LP) {
                return;
            }
            if (identityRevision != snapRevision
                    || currentEpoch != snapEpoch
                    || isStaleExpiration(currentIdentity.expiresAt(), proposed.expiresAt())) {
                return;
            }
            identityRevision++;
            currentIdentity = proposed;
            committed = true;
            if (sessionOpened && session != null) {
                notifySession = true;
                targetEpoch = currentEpoch;
            }
        }
        if (committed) {
            scheduleAuthExpiryTimerOutsideLock();
        }
        if (notifySession) {
            enqueueSessionRefresh(targetEpoch, proposed);
        }
    }

    /**
     * Serializes {@link TransportSession#refresh(long, HubIdentity)} invocations in strict revision order outside
     * locks.
     *
     * @param targetEpoch physical epoch
     * @param identity newly published immutable identity
     * @return stage settling when the session applies this identity update
     */
    private CompletionStage<Void> enqueueSessionRefresh(long targetEpoch, HubIdentity identity) {
        CompletableFuture<Void> result = new CompletableFuture<>();
        TransportSession targetSession;
        CompletableFuture<Void> predecessor;
        synchronized (stateLock) {
            targetSession = session;
            predecessor = refreshChain;
            refreshChain = result;
        }
        if (targetSession == null) {
            result.complete(null);
            return result;
        }
        predecessor.whenComplete((ignored, err) -> {
            CompletionStage<Void> stage;
            try {
                stage = targetSession.refresh(targetEpoch, identity);
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
                result.complete(null);
                return;
            }
            if (stage == null) {
                result.complete(null);
                return;
            }
            stage.whenComplete((rIgnored, rErr) -> result.complete(null));
        });
        return result;
    }

    /**
     * Checks whether a proposed finite expiration is strictly older than the current finite expiration.
     *
     * @param currentExp current optional expiration
     * @param proposedExp proposed optional expiration
     * @return {@code true} if both are finite and {@code proposedExp < currentExp}
     */
    private static boolean isStaleExpiration(Optional<Instant> currentExp, Optional<Instant> proposedExp) {
        return currentExp.isPresent()
                && proposedExp.isPresent()
                && proposedExp.get().isBefore(currentExp.get());
    }

    /**
     * Opens the logical {@link TransportSession} outside {@code stateLock}, ensuring any fatal construction failure
     * terminates the slot cleanly without leaking permits.
     *
     * @param identity initial verified identity
     * @param epoch initial physical epoch
     * @param kind bound transport kind
     * @param statefulNegotiated whether stateful reconnect was negotiated for this connection
     * @param writer initial outbound writer
     */
    private void openSessionOutsideLock(
            HubIdentity identity,
            long epoch,
            TransportKind kind,
            boolean statefulNegotiated,
            TransportOutput writer) {
        TransportSession opened;
        try {
            opened = engine.sessionFactory().open(
                    endpoint,
                    identity,
                    connectionId,
                    epoch,
                    kind,
                    statefulNegotiated,
                    writer,
                    sessionCallbacks);
            Objects.requireNonNull(opened, "sessionFactory.open returned null");
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
            synchronized (stateLock) {
                sessionClosedNotified = true;
            }
            terminateConnection(TransportEndCause.INTERNAL_ERROR, false, true);
            return;
        }
        boolean alreadyClosing;
        synchronized (stateLock) {
            session = opened;
            sessionOpened = true;
            alreadyClosing = (state == State.CLOSING || state == State.REMOVED || state == State.DRAINING_LP);
        }
        if (alreadyClosing) {
            invokeSessionEndOnce(TransportEndCause.INTERNAL_ERROR);
        }
    }

    // -------------------------------------------------------------------------
    // Lock-free timer scheduling helpers
    // -------------------------------------------------------------------------

    /**
     * Reserves a new monotonic inactivity or drain timer generation under {@code stateLock} without touching the
     * scheduler yet.
     *
     * @param durationNanos timeout duration in nanoseconds
     * @return reservation tuple {@code [gen, deadlineNanos]}
     */
    private long[] prepareInactiveTimerLocked(long durationNanos) {
        cancelInactiveTimerLocked();
        long gen = ++inactiveTimerGen;
        long deadline = engine.nanoNow() + durationNanos;
        inactiveDeadlineNanos = deadline;
        return new long[] {gen, deadline};
    }

    /**
     * Submits a monotonic inactivity or drain timer outside {@code stateLock} and binds it if {@code gen} is still
     * current; handles scheduler rejection cleanly outside all locks.
     *
     * @param gen reserved inactivity timer generation
     * @param deadline target monotonic deadline
     * @param delayNanos positive or zero delay in nanoseconds
     */
    private void scheduleInactiveTimerOutsideLock(long gen, long deadline, long delayNanos) {
        EngineTimer timer = engine.tryScheduleNanos(delayNanos, () -> onInactiveTimerFired(gen, deadline));
        if (timer == null) {
            onTimerSchedulingRejected();
            return;
        }
        boolean keep;
        synchronized (stateLock) {
            keep = (inactiveTimerGen == gen && state != State.CLOSING && state != State.REMOVED);
            if (keep) {
                inactiveTimer = timer;
            }
        }
        if (!keep) {
            timer.cancel();
        }
    }

    /**
     * Cancels any active inactivity or drain timer under {@code stateLock}.
     */
    private void cancelInactiveTimerLocked() {
        inactiveTimerGen++;
        inactiveDeadlineNanos = 0L;
        if (inactiveTimer != null) {
            inactiveTimer.cancel();
            inactiveTimer = null;
        }
    }

    /**
     * Handles monotonic inactivity or drain timer firing, verifying generation and monotonic elapsed time so early
     * fires reschedule outside locks and stale fires are discarded.
     *
     * @param expectedGen timer generation at scheduling time
     * @param expectedDeadlineNanos target monotonic deadline
     */
    private void onInactiveTimerFired(long expectedGen, long expectedDeadlineNanos) {
        State actionState = null;
        long rescheduleRemaining = -1L;
        synchronized (stateLock) {
            if (inactiveTimerGen != expectedGen) {
                return;
            }
            long now = engine.nanoNow();
            if (now < expectedDeadlineNanos) {
                inactiveTimer = null;
                rescheduleRemaining = expectedDeadlineNanos - now;
            } else {
                inactiveTimer = null;
                actionState = state;
            }
        }
        if (rescheduleRemaining >= 0L) {
            scheduleInactiveTimerOutsideLock(expectedGen, expectedDeadlineNanos, rescheduleRemaining);
            return;
        }
        if (actionState == State.DRAINING_LP) {
            expireDrainingLp();
        } else if (actionState == State.RESERVED
                || actionState == State.BETWEEN_POLLS
                || actionState == State.DETACHED) {
            handleInactiveExpiration();
        }
    }

    /**
     * Handles fallback termination if the borrowed scheduler rejects a timer submission (always called outside locks).
     */
    private void onTimerSchedulingRejected() {
        State current;
        synchronized (stateLock) {
            current = state;
        }
        if (current == State.RESERVED) {
            removeIfUnclaimedReservation();
        } else if (current == State.DRAINING_LP) {
            expireDrainingLp();
        } else if (current != State.REMOVED) {
            terminateConnection(TransportEndCause.INTERNAL_ERROR, false, true);
        }
    }

    /**
     * Expires an unused reservation, idle between-poll LP connection, or detached WebSocket connection.
     */
    private void handleInactiveExpiration() {
        State snapState;
        synchronized (stateLock) {
            snapState = state;
            if (snapState == State.RESERVED) {
                cancelInactiveTimerLocked();
                cancelAuthExpiryTimerLocked();
                engine.removeLookup(this);
                transitionStateLocked(State.REMOVED);
            }
        }
        if (snapState == State.RESERVED) {
            completeRetirement();
            return;
        }
        if (snapState == State.BETWEEN_POLLS || snapState == State.DETACHED) {
            terminateConnection(TransportEndCause.INACTIVE_TIMEOUT, false, false);
        }
    }

    /**
     * Cancels any previous UTC authentication expiration timer and schedules a fresh timer outside {@code stateLock}
     * when {@code closeOnAuthenticationExpiration} is enabled.
     */
    private void scheduleAuthExpiryTimerOutsideLock() {
        Instant expiresAt;
        long rev;
        synchronized (stateLock) {
            cancelAuthExpiryTimerLocked();
            if (!endpoint.closeOnAuthenticationExpiration()
                    || state == State.CLOSING
                    || state == State.REMOVED
                    || state == State.RESERVED
                    || currentIdentity == null
                    || currentIdentity.expiresAt().isEmpty()) {
                return;
            }
            expiresAt = currentIdentity.expiresAt().get();
            rev = identityRevision;
        }
        scheduleAuthExpiryForRevision(rev, expiresAt);
    }

    /**
     * Submits a UTC authentication expiration timer outside {@code stateLock} for {@code rev} and binds it if still
     * current.
     *
     * @param rev target identity revision
     * @param expiresAt target UTC expiration instant
     */
    private void scheduleAuthExpiryForRevision(long rev, Instant expiresAt) {
        Instant now = engine.utcNow();
        Duration remaining = Duration.between(now, expiresAt);
        long delayMillis = remaining.isNegative() ? 0L : Math.min(remaining.toMillis(), Long.MAX_VALUE / 4L);
        EngineTimer timer = engine.tryScheduleMillis(delayMillis, () -> onAuthExpiryTimerFired(rev, expiresAt));
        if (timer == null) {
            onTimerSchedulingRejected();
            return;
        }
        boolean keep;
        synchronized (stateLock) {
            keep = (identityRevision == rev
                    && state != State.CLOSING
                    && state != State.REMOVED
                    && state != State.RESERVED);
            if (keep) {
                authExpiryTimer = timer;
            }
        }
        if (!keep) {
            timer.cancel();
        }
    }

    /**
     * Cancels any active UTC authentication expiration timer under {@code stateLock}.
     */
    private void cancelAuthExpiryTimerLocked() {
        if (authExpiryTimer != null) {
            authExpiryTimer.cancel();
            authExpiryTimer = null;
        }
    }

    /**
     * Handles UTC authentication expiration timer delivery, ignoring superseded revisions and rescheduling outside
     * locks if UTC wall time has not yet reached {@code expiresAt}.
     *
     * @param expectedRevision identity revision captured when scheduled
     * @param expiresAt target UTC expiration instant
     */
    private void onAuthExpiryTimerFired(long expectedRevision, Instant expiresAt) {
        boolean reschedule = false;
        synchronized (stateLock) {
            if (identityRevision != expectedRevision
                    || state == State.CLOSING
                    || state == State.REMOVED) {
                return;
            }
            authExpiryTimer = null;
            if (engine.utcNow().isBefore(expiresAt)) {
                reschedule = true;
            }
        }
        if (reschedule) {
            scheduleAuthExpiryForRevision(expectedRevision, expiresAt);
            return;
        }
        terminateConnection(TransportEndCause.UNAUTHORIZED, false, false);
    }

    /**
     * Terminates a live or detached connection with {@code cause}, revoking lookup admission, cancelling uploads and
     * timers, ending the hub session once, and closing/aborting any active transport exchange. Never invokes I/O or
     * listeners while holding {@code stateLock}.
     *
     * @param cause terminal transport cause
     * @param permitDrain {@code true} only if an LP final drain is allowed for this cause
     * @param forceAbortTransport {@code true} to immediately abort active physical transports without waiting for close
     */
    private void terminateConnection(TransportEndCause cause, boolean permitDrain, boolean forceAbortTransport) {
        WsEpoch wsToClose = null;
        SseOutput sseToClose = null;
        PollAttempt pollTo204 = null;
        PollAttempt successorTo204 = null;
        List<UploadAttempt> uploadsToFail;
        UploadAttempt activeUploadToCancel;
        List<Runnable> lpWritableListeners = List.of();
        boolean hasActiveLpWrite = false;
        boolean hasSession;

        synchronized (stateLock) {
            if (state == State.REMOVED) {
                return;
            }
            if (!permitDrain) {
                allowFinalPollDrain = false;
            }
            engine.removeLookup(this);
            cancelInactiveTimerLocked();
            cancelAuthExpiryTimerLocked();
            wsReplacementInProgress = false;

            if (state != State.CLOSING) {
                transitionStateLocked(State.CLOSING);
            }

            activeUploadToCancel = activeUpload;
            activeUpload = null;
            uploadsToFail = new ArrayList<>(uploadQueue);
            uploadQueue.clear();

            if (transportKind == TransportKind.WEBSOCKETS) {
                wsToClose = activeWs;
                if (wsToClose != null) {
                    wsToClose.closeInbound();
                }
            } else if (transportKind == TransportKind.SERVER_SENT_EVENTS) {
                sseToClose = activeSse;
            } else if (transportKind == TransportKind.LONG_POLLING) {
                if (lpOutput != null) {
                    lpWritableListeners = lpOutput.discardQueuedFramesAndCloseLocked();
                }
                if (activePoll != null) {
                    if (!activePoll.claimedData && activePoll.claimOutcome()) {
                        cancelPollWaitTimerLocked(activePoll);
                        pollTo204 = activePoll;
                        activePoll = null;
                    } else if (activePoll.claimedData) {
                        hasActiveLpWrite = true;
                    }
                }
                if (queuedSuccessor != null) {
                    successorTo204 = queuedSuccessor;
                    queuedSuccessor = null;
                }
                if (drainReservedReader != null) {
                    if (successorTo204 == null) {
                        successorTo204 = drainReservedReader;
                    }
                    drainReservedReader = null;
                }
                if (sealedDrainBatch != null) {
                    sealedDrainBatch = null;
                    releaseSealedDrainBytesLocked();
                }
                if (!hasActiveLpWrite && pollTo204 == null) {
                    transportClosed = true;
                }
            } else {
                transportClosed = true;
            }

            hasSession = sessionOpened && session != null;
            if (!hasSession) {
                sessionClosedNotified = true;
            }
        }

        notifyWritableListeners(lpWritableListeners);

        if (activeUploadToCancel != null) {
            cancelActiveUploadForDisposal(activeUploadToCancel);
        }
        for (UploadAttempt queued : uploadsToFail) {
            failQueuedUploadForDisposal(queued);
        }

        if (pollTo204 != null) {
            finishTerminalPoll204(pollTo204, true);
        }
        if (successorTo204 != null) {
            finishTerminalPoll204(successorTo204, false);
        }

        if (hasSession) {
            invokeSessionEndOnce(cause);
        }

        if (forceAbortTransport) {
            if (wsToClose != null) {
                wsToClose.abortNow();
            }
            if (sseToClose != null) {
                sseToClose.abortNow();
            }
            if (transportKind == TransportKind.LONG_POLLING && hasActiveLpWrite) {
                PollAttempt currentPoll;
                synchronized (stateLock) {
                    currentPoll = activePoll;
                }
                if (currentPoll != null) {
                    TransportConstants.safeAbort(currentPoll.exchange);
                }
            }
        } else if (!hasSession) {
            if (wsToClose != null) {
                wsToClose.abortNow();
            }
            if (sseToClose != null) {
                sseToClose.abortNow();
            }
            synchronized (stateLock) {
                if (!hasActiveLpWrite && pollTo204 == null) {
                    transportClosed = true;
                }
            }
        } else if (wsToClose == null && sseToClose == null && !hasActiveLpWrite && pollTo204 == null) {
            synchronized (stateLock) {
                transportClosed = true;
            }
        }

        tryFinalizeSlot();
    }

    /**
     * Expires or discards a {@link State#DRAINING_LP} entry on 15-second timeout, shutdown, or fatal write failure.
     */
    private void expireDrainingLp() {
        PollAttempt reserved = null;
        synchronized (stateLock) {
            if (state != State.DRAINING_LP) {
                return;
            }
            cancelInactiveTimerLocked();
            cancelAuthExpiryTimerLocked();
            engine.removeLookup(this);
            sealedDrainBatch = null;
            releaseSealedDrainBytesLocked();
            reserved = drainReservedReader;
            drainReservedReader = null;
            currentIdentity = null;
            transitionStateLocked(State.CLOSING);
            if (activePoll == null) {
                transportClosed = true;
            }
        }
        if (reserved != null) {
            finishTerminalPoll204(reserved, false);
        }
        tryFinalizeSlot();
    }

    /**
     * Calls {@link TransportSession#end(TransportEndCause)} at most once, marking session completion when its stage
     * settles or when submission fails.
     *
     * @param cause terminal transport cause
     */
    private void invokeSessionEndOnce(TransportEndCause cause) {
        TransportSession target;
        synchronized (stateLock) {
            if (sessionEndRequested || session == null) {
                return;
            }
            sessionEndRequested = true;
            target = session;
        }
        CompletionStage<Void> endStage;
        try {
            endStage = target.end(cause);
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
            markSessionClosedAndFinalize();
            return;
        }
        if (endStage == null) {
            markSessionClosedAndFinalize();
            return;
        }
        endStage.whenComplete((ignored, err) -> markSessionClosedAndFinalize());
    }

    /**
     * Marks the logical session completely closed and retires the slot if transport cleanup has also completed.
     */
    private void markSessionClosedAndFinalize() {
        WsEpoch strayWs = null;
        SseOutput straySse = null;
        synchronized (stateLock) {
            sessionClosedNotified = true;
            if (state == State.CLOSING && !closingHandled) {
                strayWs = activeWs;
                straySse = activeSse;
                if (strayWs == null && straySse == null && activePoll == null) {
                    transportClosed = true;
                }
            }
        }
        if (strayWs != null) {
            strayWs.abortNow();
        }
        if (straySse != null) {
            straySse.abortNow();
        }
        tryFinalizeSlot();
    }

    /**
     * Transitions this slot to {@link State#REMOVED} and releases its capacity permit once both session teardown and
     * transport cleanup are complete.
     */
    private void tryFinalizeSlot() {
        boolean finalizeNow = false;
        synchronized (stateLock) {
            if (state == State.REMOVED) {
                return;
            }
            if (state == State.CLOSING
                    && sessionClosedNotified
                    && transportClosed
                    && activeUpload == null
                    && uploadQueue.isEmpty()) {
                cancelInactiveTimerLocked();
                cancelAuthExpiryTimerLocked();
                engine.removeLookup(this);
                session = null;
                activeWs = null;
                activeSse = null;
                lpOutput = null;
                currentIdentity = null;
                sealedDrainBatch = null;
                releaseSealedDrainBytesLocked();
                transitionStateLocked(State.REMOVED);
                finalizeNow = true;
            }
        }
        if (finalizeNow) {
            completeRetirement();
        }
    }

    /**
     * Releases the slot's single capacity permit and completes {@link #retiredFuture}.
     */
    private void completeRetirement() {
        if (permitReleased.compareAndSet(false, true)) {
            engine.onSlotRetired(this);
        }
        retiredFuture.complete(null);
    }

    /**
     * Releases any outbound byte count still charged to {@link #sealedDrainBytesCharged} under {@code stateLock}.
     */
    private void releaseSealedDrainBytesLocked() {
        if (sealedDrainBytesCharged > 0) {
            engine.addQueuedOutboundBytes(-sealedDrainBytesCharged);
            sealedDrainBytesCharged = 0;
        }
    }

    /**
     * Atomically transitions {@link #state} and updates engine-wide state counters under {@code stateLock}.
     *
     * @param next next lifecycle state
     */
    private void transitionStateLocked(State next) {
        if (state == next) {
            return;
        }
        engine.onStateTransition(state, next);
        state = next;
    }

    // -------------------------------------------------------------------------
    // Long Polling execution helpers
    // -------------------------------------------------------------------------

    /**
     * Executes the initial empty 200 {@code application/octet-stream} {@code Content-Length: 0} flush for Long
     * Polling under the 10-second send deadline.
     *
     * @param initialPoll initial activation poll attempt
     */
    private void runInitialEmptyLongPoll(PollAttempt initialPoll) {
        initialPoll.inFlightBytes = 0;
        initialPoll.isFinalDrainWrite = false;
        initialPoll.writeStartNanos = engine.nanoNow();
        watchActiveWriteDisconnect(initialPoll);
        EngineTimer sendTimer = engine.tryScheduleNanos(
                TransportConstants.SEND_TIMEOUT_NANOS,
                () -> onPollWriteTimeout(initialPoll, 0, false));
        if (sendTimer == null) {
            onPollWriteFailed(initialPoll, 0, false, TransportEndCause.INTERNAL_ERROR);
            return;
        }
        initialPoll.sendTimer = sendTimer;

        CompletionStage<Void> startStage;
        try {
            startStage = initialPoll.exchange.start(200, TransportConstants.LP_EMPTY_OCTET_HEADERS);
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
            onPollWriteFailed(initialPoll, 0, false, TransportEndCause.INTERNAL_ERROR);
            return;
        }
        startStage.whenComplete((ignored, startErr) -> {
            if (startErr != null) {
                onPollWriteFailed(initialPoll, 0, false, TransportEndCause.PEER_LOST);
                return;
            }
            CompletionStage<Void> flushStage;
            try {
                flushStage = initialPoll.exchange.write(TransportConstants.EMPTY_READ_ONLY_BUFFER, true);
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
                onPollWriteFailed(initialPoll, 0, false, TransportEndCause.INTERNAL_ERROR);
                return;
            }
            flushStage.whenComplete((fIgnored, fErr) -> {
                if (fErr != null) {
                    onPollWriteFailed(initialPoll, 0, false, TransportEndCause.PEER_LOST);
                    return;
                }
                onPollWriteCompleted(initialPoll, 0, false);
            });
        });
    }

    /**
     * Writes a claimed binary data batch to a Long Polling GET exchange with exact {@code Content-Length} and LP
     * no-cache headers under the 10-second send deadline.
     *
     * @param poll winning poll attempt
     * @param batch exact ordered payload bytes
     * @param isFinalDrain {@code true} if writing the HTTP-11 final sealed batch
     */
    private void writeLongPollDataBatch(PollAttempt poll, byte[] batch, boolean isFinalDrain) {
        int byteLen = batch.length;
        poll.inFlightBytes = byteLen;
        poll.isFinalDrainWrite = isFinalDrain;
        poll.writeStartNanos = engine.nanoNow();
        watchActiveWriteDisconnect(poll);
        EngineTimer sendTimer = engine.tryScheduleNanos(
                TransportConstants.SEND_TIMEOUT_NANOS,
                () -> onPollWriteTimeout(poll, byteLen, isFinalDrain));
        if (sendTimer == null) {
            onPollWriteFailed(poll, byteLen, isFinalDrain, TransportEndCause.INTERNAL_ERROR);
            return;
        }
        poll.sendTimer = sendTimer;

        CompletionStage<Void> startStage;
        try {
            startStage = poll.exchange.start(200, TransportConstants.lpDataHeaders(byteLen));
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
            onPollWriteFailed(poll, byteLen, isFinalDrain, TransportEndCause.INTERNAL_ERROR);
            return;
        }
        startStage.whenComplete((ignored, startErr) -> {
            if (startErr != null) {
                onPollWriteFailed(poll, byteLen, isFinalDrain, TransportEndCause.PEER_LOST);
                return;
            }
            CompletionStage<Void> writeStage;
            try {
                writeStage = poll.exchange.write(ByteBuffer.wrap(batch).asReadOnlyBuffer(), true);
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
                onPollWriteFailed(poll, byteLen, isFinalDrain, TransportEndCause.INTERNAL_ERROR);
                return;
            }
            writeStage.whenComplete((wIgnored, wErr) -> {
                if (wErr != null) {
                    onPollWriteFailed(poll, byteLen, isFinalDrain, TransportEndCause.PEER_LOST);
                    return;
                }
                onPollWriteCompleted(poll, byteLen, isFinalDrain);
            });
        });
    }

    /**
     * Handles successful completion of an LP data or initial empty poll write, releasing byte charges and promoting
     * any queued successor or reserved HTTP-11 drain reader.
     *
     * @param poll completed poll attempt
     * @param byteLen number of bytes written (0 for initial empty 200)
     * @param isFinalDrain {@code true} if this was the final HTTP-11 drain response
     */
    private void onPollWriteCompleted(PollAttempt poll, int byteLen, boolean isFinalDrain) {
        if (!poll.finishWriteOnce()) {
            return;
        }
        poll.cancelSendTimer();
        List<Runnable> writableListeners = List.of();
        if (byteLen > 0) {
            if (isFinalDrain) {
                synchronized (stateLock) {
                    releaseSealedDrainBytesLocked();
                }
            } else {
                LongPollOutput out;
                synchronized (stateLock) {
                    out = lpOutput;
                }
                if (out != null) {
                    writableListeners = out.releaseInFlightBytes(byteLen);
                }
            }
        }
        poll.exchangeDone.complete(null);
        notifyWritableListeners(writableListeners);
        advanceAfterPollRetired(poll, isFinalDrain);
    }

    /**
     * Handles the 10-second send timeout on an in-flight Long Polling write.
     *
     * @param poll timed-out poll attempt
     * @param byteLen in-flight byte count
     * @param isFinalDrain {@code true} if writing the HTTP-11 final sealed batch
     */
    private void onPollWriteTimeout(PollAttempt poll, int byteLen, boolean isFinalDrain) {
        if (poll.writeFinished.get()) {
            return;
        }
        long now = engine.nanoNow();
        long deadline = poll.writeStartNanos + TransportConstants.SEND_TIMEOUT_NANOS;
        if (now < deadline) {
            EngineTimer timer = engine.tryScheduleNanos(
                    deadline - now,
                    () -> onPollWriteTimeout(poll, byteLen, isFinalDrain));
            if (timer == null) {
                onPollWriteFailed(poll, byteLen, isFinalDrain, TransportEndCause.INTERNAL_ERROR);
                return;
            }
            poll.sendTimer = timer;
            if (poll.writeFinished.get()) {
                timer.cancel();
            }
            return;
        }
        onPollWriteFailed(poll, byteLen, isFinalDrain, TransportEndCause.SEND_TIMEOUT);
    }

    /**
     * Handles physical write failure, timeout, or peer abort during an in-flight Long Polling write, releasing byte
     * charges and immediately discarding any unread output without retry.
     *
     * @param poll failed poll attempt
     * @param byteLen in-flight byte count
     * @param isFinalDrain {@code true} if writing the HTTP-11 final sealed batch
     * @param cause terminal transport cause
     */
    private void onPollWriteFailed(PollAttempt poll, int byteLen, boolean isFinalDrain, TransportEndCause cause) {
        if (!poll.finishWriteOnce()) {
            return;
        }
        poll.cancelSendTimer();
        TransportConstants.safeAbort(poll.exchange);
        List<Runnable> writableListeners = List.of();
        if (byteLen > 0) {
            if (isFinalDrain) {
                synchronized (stateLock) {
                    releaseSealedDrainBytesLocked();
                }
            } else {
                LongPollOutput out;
                synchronized (stateLock) {
                    out = lpOutput;
                }
                if (out != null) {
                    writableListeners = out.releaseInFlightBytes(byteLen);
                }
            }
        }
        poll.exchangeDone.complete(null);
        notifyWritableListeners(writableListeners);

        boolean wasDraining;
        synchronized (stateLock) {
            if (activePoll == poll) {
                activePoll = null;
            }
            wasDraining = (state == State.DRAINING_LP);
            if (isFinalDrain) {
                transportClosed = true;
            }
        }
        if (isFinalDrain) {
            tryFinalizeSlot();
        } else if (wasDraining) {
            expireDrainingLp();
        } else {
            terminateConnection(cause, false, false);
        }
    }

    /**
     * Advances Long Polling slot state after {@code retiredPoll} finishes writing, replacing, timing out, or aborting.
     *
     * @param retiredPoll poll that has just completed
     * @param wasFinalDrain {@code true} if {@code retiredPoll} was the HTTP-11 final drain response
     */
    private void advanceAfterPollRetired(PollAttempt retiredPoll, boolean wasFinalDrain) {
        PollAttempt nextPoll = null;
        byte[] nextBatch = null;
        boolean nextIsFinalDrain = false;
        boolean needFinalize = false;
        boolean needsWaitTimer = false;
        long waitDeadline = 0L;
        long[] inactiveTimerSpec = null;

        synchronized (stateLock) {
            if (activePoll == retiredPoll) {
                activePoll = null;
            }
            if (wasFinalDrain) {
                transportClosed = true;
                needFinalize = true;
            } else if (state == State.DRAINING_LP) {
                if (drainReservedReader != null && sealedDrainBatch != null && !drainClaimed) {
                    drainClaimed = true;
                    nextBatch = sealedDrainBatch;
                    sealedDrainBatch = null;
                    nextPoll = drainReservedReader;
                    drainReservedReader = null;
                    nextPoll.claimedData = true;
                    activePoll = nextPoll;
                    nextIsFinalDrain = true;
                    cancelInactiveTimerLocked();
                    engine.removeLookup(this);
                    transitionStateLocked(State.CLOSING);
                }
            } else if (state == State.CLOSING) {
                if (activePoll == null) {
                    transportClosed = true;
                    needFinalize = true;
                }
            } else if (state == State.ATTACHED || state == State.BETWEEN_POLLS) {
                if (queuedSuccessor != null) {
                    nextPoll = queuedSuccessor;
                    queuedSuccessor = null;
                    activePoll = nextPoll;
                    transitionStateLocked(State.ATTACHED);
                    nextBatch = lpOutput.drainQueueForPollLocked();
                    if (nextBatch != null) {
                        nextPoll.claimedData = true;
                    } else {
                        waitDeadline = engine.nanoNow() + TransportConstants.POLL_WAIT_TIMEOUT_NANOS;
                        nextPoll.waitDeadlineNanos = waitDeadline;
                        needsWaitTimer = true;
                    }
                } else {
                    transitionStateLocked(State.BETWEEN_POLLS);
                    inactiveTimerSpec = prepareInactiveTimerLocked(TransportConstants.INACTIVE_TIMEOUT_NANOS);
                }
            }
        }

        if (inactiveTimerSpec != null) {
            scheduleInactiveTimerOutsideLock(
                    inactiveTimerSpec[0], inactiveTimerSpec[1], TransportConstants.INACTIVE_TIMEOUT_NANOS);
        }
        if (needsWaitTimer && nextPoll != null) {
            schedulePollWaitTimerOutsideLock(nextPoll, waitDeadline, TransportConstants.POLL_WAIT_TIMEOUT_NANOS);
        }
        if (nextPoll != null) {
            if (nextBatch != null) {
                writeLongPollDataBatch(nextPoll, nextBatch, nextIsFinalDrain);
            } else {
                watchPollDisconnect(nextPoll);
            }
        }
        if (needFinalize) {
            tryFinalizeSlot();
        }
    }

    /**
     * Submits the 90-second empty Long Polling wait timer outside {@code stateLock} and binds it if {@code poll} is
     * still waiting empty.
     *
     * @param poll active empty waiting poll
     * @param deadline target monotonic deadline
     * @param delayNanos positive or zero delay in nanoseconds
     */
    private void schedulePollWaitTimerOutsideLock(PollAttempt poll, long deadline, long delayNanos) {
        EngineTimer timer = engine.tryScheduleNanos(delayNanos, () -> onPollWaitTimeout(poll, deadline));
        if (timer == null) {
            onPollWaitTimerRejected(poll);
            return;
        }
        boolean keep;
        synchronized (stateLock) {
            keep = (activePoll == poll && !poll.claimedData && !poll.outcomeClaimed);
            if (keep) {
                poll.waitTimer = timer;
            }
        }
        if (!keep) {
            timer.cancel();
        }
    }

    /**
     * Cancels {@code poll}'s 90-second wait timer under {@code stateLock}.
     *
     * @param poll poll attempt
     */
    private void cancelPollWaitTimerLocked(PollAttempt poll) {
        if (poll.waitTimer != null) {
            poll.waitTimer.cancel();
            poll.waitTimer = null;
        }
    }

    /**
     * Handles the 90-second empty Long Polling timeout, returning 200 {@code text/plain} {@code Content-Length: 0}
     * while leaving the logical connection alive.
     *
     * @param poll waiting poll
     * @param expectedDeadlineNanos target monotonic deadline
     */
    private void onPollWaitTimeout(PollAttempt poll, long expectedDeadlineNanos) {
        long rescheduleRemaining = -1L;
        synchronized (stateLock) {
            if (activePoll != poll || poll.claimedData || poll.outcomeClaimed) {
                return;
            }
            long now = engine.nanoNow();
            if (now < expectedDeadlineNanos) {
                poll.waitTimer = null;
                rescheduleRemaining = expectedDeadlineNanos - now;
            } else {
                poll.waitTimer = null;
                if (!poll.claimOutcome()) {
                    return;
                }
            }
        }
        if (rescheduleRemaining >= 0L) {
            schedulePollWaitTimerOutsideLock(poll, expectedDeadlineNanos, rescheduleRemaining);
            return;
        }
        TransportConstants.writeFixedResponse(
                        poll.exchange, 200, TransportConstants.LP_TIMEOUT_200_HEADERS, TransportConstants.EMPTY_BYTES)
                .whenComplete((ignored, err) -> {
                    poll.exchangeDone.complete(null);
                    advanceAfterPollRetired(poll, false);
                });
    }

    /**
     * Fails an uncommitted empty poll with 500 and terminates the connection if scheduling its wait timer is rejected.
     *
     * @param poll waiting poll
     */
    private void onPollWaitTimerRejected(PollAttempt poll) {
        synchronized (stateLock) {
            if (activePoll != poll || poll.claimedData || !poll.claimOutcome()) {
                return;
            }
            activePoll = null;
        }
        TransportConstants.writePlainResponse(poll.exchange, 500, TransportConstants.EMPTY_BYTES, true)
                .whenComplete((ignored, err) -> poll.exchangeDone.complete(null));
        terminateConnection(TransportEndCause.INTERNAL_ERROR, false, false);
    }

    /**
     * Finishes a replaced empty waiting poll with HTTP 204 (no {@code Content-Length}) and advances the successor
     * once the 204 completes.
     *
     * @param poll replaced empty poll
     */
    private void finishReplacedPoll204(PollAttempt poll) {
        TransportConstants.writeFixedResponse(
                        poll.exchange, 204, TransportConstants.LP_204_HEADERS, TransportConstants.EMPTY_BYTES)
                .whenComplete((ignored, err) -> {
                    poll.exchangeDone.complete(null);
                    advanceAfterPollRetired(poll, false);
                });
    }

    /**
     * Finishes an empty poll with HTTP 204 (no {@code Content-Length}) during terminal connection closure.
     *
     * @param poll empty poll to finish
     * @param markTransportClosedWhenDone {@code true} if retiring this poll finishes all transport work
     */
    private void finishTerminalPoll204(PollAttempt poll, boolean markTransportClosedWhenDone) {
        TransportConstants.writeFixedResponse(
                        poll.exchange, 204, TransportConstants.LP_204_HEADERS, TransportConstants.EMPTY_BYTES)
                .whenComplete((ignored, err) -> {
                    poll.exchangeDone.complete(null);
                    if (markTransportClosedWhenDone) {
                        synchronized (stateLock) {
                            if (activePoll == null) {
                                transportClosed = true;
                            }
                        }
                        tryFinalizeSlot();
                    }
                });
    }

    /**
     * Unified disconnect watcher for an empty waiting poll, queued successor, or reserved HTTP-11 drain reader
     * (including successors promoted to {@link #drainReservedReader} during sealing).
     *
     * @param poll waiting or reserved poll attempt
     */
    private void watchPollDisconnect(PollAttempt poll) {
        if (!poll.disconnectWatched.compareAndSet(false, true)) {
            return;
        }
        poll.exchange.disconnected().whenComplete((ignored, err) -> {
            boolean wasActive = false;
            boolean wasQueued = false;
            boolean wasDrainReserved = false;
            boolean shouldDiscardAnonV0 = false;
            synchronized (stateLock) {
                if (activePoll == poll && !poll.claimedData && poll.claimOutcome()) {
                    cancelPollWaitTimerLocked(poll);
                    wasActive = true;
                } else if (queuedSuccessor == poll && poll.claimOutcome()) {
                    queuedSuccessor = null;
                    wasQueued = true;
                } else if (drainReservedReader == poll && !drainClaimed && poll.claimOutcome()) {
                    drainReservedReader = null;
                    wasDrainReserved = true;
                    if (currentIdentity != null && !currentIdentity.authenticated() && !hasPrivateToken) {
                        shouldDiscardAnonV0 = true;
                    }
                }
            }
            if (wasActive) {
                poll.exchangeDone.complete(null);
                advanceAfterPollRetired(poll, false);
            } else if (wasQueued) {
                poll.exchangeDone.complete(null);
            } else if (wasDrainReserved) {
                poll.exchangeDone.complete(null);
                if (shouldDiscardAnonV0) {
                    expireDrainingLp();
                }
            }
        });
    }

    /**
     * Watches peer disconnect for an in-flight LP write so an aborted committed write releases bytes and aborts.
     *
     * @param poll writing poll attempt
     */
    private void watchActiveWriteDisconnect(PollAttempt poll) {
        poll.exchange.disconnected().whenComplete((ignored, err) -> {
            if (!poll.writeFinished.get()) {
                onPollWriteFailed(poll, poll.inFlightBytes, poll.isFinalDrainWrite, TransportEndCause.PEER_LOST);
            }
        });
    }

    // -------------------------------------------------------------------------
    // FIFO POST Upload execution helpers
    // -------------------------------------------------------------------------

    /**
     * Begins reading the request body for the active FIFO upload permit owner with a 10-second read deadline and
     * 65,536-byte limit.
     *
     * @param attempt active upload attempt owning the FIFO permit
     */
    private void beginUploadRead(UploadAttempt attempt) {
        engine.incrementActiveBodyReaders();
        attempt.readerCounted = true;
        long deadline = engine.nanoNow() + TransportConstants.UPLOAD_READ_TIMEOUT_NANOS;
        attempt.readDeadlineNanos = deadline;
        EngineTimer readTimer = engine.tryScheduleNanos(
                TransportConstants.UPLOAD_READ_TIMEOUT_NANOS,
                () -> onUploadReadTimeout(attempt, deadline));
        if (readTimer == null) {
            onUploadReadError(attempt, new RejectedExecutionException("Scheduler rejected upload timer"));
            return;
        }
        attempt.readTimer = readTimer;

        attempt.exchange.disconnected().whenComplete((ignored, err) -> {
            attempt.disconnected.set(true);
            onUploadDisconnected(attempt);
        });

        CompletionStage<ByteBuffer> readStage;
        try {
            readStage = attempt.exchange.readBody(TransportConstants.MAX_UPLOAD_BODY_BYTES);
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
            onUploadReadError(attempt, t);
            return;
        }
        readStage.whenComplete((buffer, err) -> {
            if (err != null) {
                onUploadReadError(attempt, err);
            } else {
                onUploadReadSuccess(attempt, buffer);
            }
        });
    }

    /**
     * Watches peer disconnect for an unread POST waiting in {@link #uploadQueue}.
     *
     * @param attempt queued upload attempt
     */
    private void watchQueuedUploadDisconnect(UploadAttempt attempt) {
        attempt.exchange.disconnected().whenComplete((ignored, err) -> {
            boolean removed;
            synchronized (stateLock) {
                removed = uploadQueue.remove(attempt);
            }
            if (removed && attempt.settled.compareAndSet(false, true)) {
                attempt.exchangeDone.complete(null);
            }
        });
    }

    /**
     * Handles the 10-second active POST read timeout: claims the timeout outcome BEFORE calling
     * {@link Exchange#cancelRead()}, releases the FIFO upload permit to the next POST, and responds with empty 408
     * admitting zero bytes.
     *
     * @param attempt timed-out active upload
     * @param expectedDeadlineNanos target monotonic read deadline
     */
    private void onUploadReadTimeout(UploadAttempt attempt, long expectedDeadlineNanos) {
        if (attempt.settled.get()) {
            return;
        }
        long now = engine.nanoNow();
        if (now < expectedDeadlineNanos) {
            EngineTimer timer = engine.tryScheduleNanos(
                    expectedDeadlineNanos - now,
                    () -> onUploadReadTimeout(attempt, expectedDeadlineNanos));
            if (timer == null) {
                onUploadReadError(attempt, new RejectedExecutionException("Scheduler rejected timer"));
                return;
            }
            attempt.readTimer = timer;
            if (attempt.settled.get()) {
                timer.cancel();
            }
            return;
        }
        if (!attempt.settled.compareAndSet(false, true)) {
            return;
        }
        attempt.cleanupTimerAndReaderCount(engine);
        try {
            attempt.exchange.cancelRead();
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
        }
        releaseUploadPermitAndPromoteNext(attempt);

        if (attempt.disconnected.get()) {
            attempt.exchangeDone.complete(null);
            return;
        }
        TransportConstants.writePlainResponse(attempt.exchange, 408, TransportConstants.EMPTY_BYTES, false)
                .whenComplete((ignored, err) -> attempt.exchangeDone.complete(null));
    }

    /**
     * Handles peer disconnect during an active POST body read.
     *
     * @param attempt active upload attempt
     */
    private void onUploadDisconnected(UploadAttempt attempt) {
        if (!attempt.settled.compareAndSet(false, true)) {
            return;
        }
        attempt.cleanupTimerAndReaderCount(engine);
        try {
            attempt.exchange.cancelRead();
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
        }
        releaseUploadPermitAndPromoteNext(attempt);
        attempt.exchangeDone.complete(null);
    }

    /**
     * Handles body read failure for an active POST upload, mapping {@link BodyTooLargeException} to 413 and I/O
     * failures to 400 while admitting zero bytes.
     *
     * @param attempt active upload attempt
     * @param rawError failure reported by {@link Exchange#readBody(int)}
     */
    private void onUploadReadError(UploadAttempt attempt, Throwable rawError) {
        if (!attempt.settled.compareAndSet(false, true)) {
            return;
        }
        attempt.cleanupTimerAndReaderCount(engine);
        releaseUploadPermitAndPromoteNext(attempt);

        Throwable cause = unwrap(rawError);
        if (cause instanceof BodyTooLargeException) {
            TransportConstants.writePlainResponse(attempt.exchange, 413, TransportConstants.EMPTY_BYTES, false)
                    .whenComplete((ignored, err) -> attempt.exchangeDone.complete(null));
        } else if (cause instanceof CancellationException && attempt.disconnected.get()) {
            attempt.exchangeDone.complete(null);
        } else {
            TransportConstants.writePlainResponse(attempt.exchange, 400, TransportConstants.EMPTY_BYTES, false)
                    .whenComplete((ignored, err) -> attempt.exchangeDone.complete(null));
        }
    }

    /**
     * Handles complete POST body delivery, validating length cap, connection state, and owner before delivering exact
     * bytes in FIFO order to {@link TransportSession#receive(long, ByteBuffer)} and returning empty 200.
     *
     * @param attempt active upload attempt
     * @param buffer read-only body buffer
     */
    private void onUploadReadSuccess(UploadAttempt attempt, ByteBuffer buffer) {
        if (!attempt.settled.compareAndSet(false, true)) {
            return;
        }
        attempt.cleanupTimerAndReaderCount(engine);

        if (buffer == null) {
            releaseUploadPermitAndPromoteNext(attempt);
            TransportConstants.writePlainResponse(attempt.exchange, 400, TransportConstants.EMPTY_BYTES, false)
                    .whenComplete((ignored, err) -> attempt.exchangeDone.complete(null));
            return;
        }

        ByteBuffer dup = buffer.duplicate();
        int remaining = dup.remaining();
        if (remaining > TransportConstants.MAX_UPLOAD_BODY_BYTES) {
            releaseUploadPermitAndPromoteNext(attempt);
            TransportConstants.writePlainResponse(attempt.exchange, 413, TransportConstants.EMPTY_BYTES, false)
                    .whenComplete((ignored, err) -> attempt.exchangeDone.complete(null));
            return;
        }

        TransportSession targetSession;
        long targetEpoch;
        int rejectStatus = 0;
        byte[] rejectBody = TransportConstants.EMPTY_BYTES;
        synchronized (stateLock) {
            if (state == State.CLOSING || state == State.DRAINING_LP || state == State.REMOVED) {
                rejectStatus = 404;
                targetSession = null;
                targetEpoch = 0L;
            } else if (!TransportConstants.sameStableOwner(currentIdentity, attempt.identity)) {
                rejectStatus = 403;
                rejectBody = TransportConstants.BODY_USER_CHANGED;
                targetSession = null;
                targetEpoch = 0L;
            } else if (!sessionOpened || session == null) {
                rejectStatus = 404;
                targetSession = null;
                targetEpoch = 0L;
            } else {
                targetSession = session;
                targetEpoch = currentEpoch;
            }
        }

        if (rejectStatus != 0) {
            releaseUploadPermitAndPromoteNext(attempt);
            TransportConstants.writePlainResponse(attempt.exchange, rejectStatus, rejectBody, false)
                    .whenComplete((ignored, err) -> attempt.exchangeDone.complete(null));
            return;
        }

        if (remaining > 0) {
            byte[] owned = new byte[remaining];
            dup.get(owned);
            try {
                targetSession.receive(targetEpoch, ByteBuffer.wrap(owned).asReadOnlyBuffer());
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
                releaseUploadPermitAndPromoteNext(attempt);
                terminateConnection(TransportEndCause.INTERNAL_ERROR, false, false);
                TransportConstants.writePlainResponse(attempt.exchange, 500, TransportConstants.EMPTY_BYTES, false)
                        .whenComplete((ignored, err) -> attempt.exchangeDone.complete(null));
                return;
            }
        }

        releaseUploadPermitAndPromoteNext(attempt);
        TransportConstants.writePlainResponse(attempt.exchange, 200, TransportConstants.EMPTY_BYTES, false)
                .whenComplete((ignored, err) -> attempt.exchangeDone.complete(null));
    }

    /**
     * Releases the FIFO upload permit held by {@code finishedAttempt} and starts the next queued POST if live.
     *
     * @param finishedAttempt completed or cancelled active upload
     */
    private void releaseUploadPermitAndPromoteNext(UploadAttempt finishedAttempt) {
        UploadAttempt next = null;
        boolean checkFinalize = false;
        synchronized (stateLock) {
            if (activeUpload == finishedAttempt) {
                activeUpload = null;
                if (state == State.ATTACHED || state == State.BETWEEN_POLLS) {
                    next = uploadQueue.pollFirst();
                    if (next != null) {
                        activeUpload = next;
                    }
                } else {
                    checkFinalize = true;
                }
            }
        }
        if (next != null) {
            beginUploadRead(next);
        } else if (checkFinalize) {
            tryFinalizeSlot();
        }
    }

    /**
     * Cancels an active upload when the connection disposes, responding with empty 404.
     *
     * @param attempt active upload to cancel
     */
    private void cancelActiveUploadForDisposal(UploadAttempt attempt) {
        if (!attempt.settled.compareAndSet(false, true)) {
            return;
        }
        attempt.cleanupTimerAndReaderCount(engine);
        try {
            attempt.exchange.cancelRead();
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
        }
        TransportConstants.writePlainResponse(attempt.exchange, 404, TransportConstants.EMPTY_BYTES, false)
                .whenComplete((ignored, err) -> attempt.exchangeDone.complete(null));
    }

    /**
     * Fails a queued unread upload when the connection disposes, responding with empty 404.
     *
     * @param attempt queued upload to fail
     */
    private void failQueuedUploadForDisposal(UploadAttempt attempt) {
        if (!attempt.settled.compareAndSet(false, true)) {
            return;
        }
        TransportConstants.writePlainResponse(attempt.exchange, 404, TransportConstants.EMPTY_BYTES, false)
                .whenComplete((ignored, err) -> attempt.exchangeDone.complete(null));
    }

    /**
     * Unwraps nested {@link CompletionException} wrappers.
     *
     * @param error throwable to unwrap
     * @return unwrapped cause
     */
    private static Throwable unwrap(Throwable error) {
        Throwable curr = error;
        while (curr instanceof CompletionException ce && ce.getCause() != null) {
            curr = ce.getCause();
        }
        return curr;
    }

    /**
     * Invokes writability callbacks outside transport locks, isolating non-fatal listener exceptions.
     *
     * @param listeners callbacks to run
     */
    private void notifyWritableListeners(List<Runnable> listeners) {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
            }
        }
    }

    /**
     * Returns a redacted diagnostic representation omitting connection identifiers, tokens, and caller identity.
     *
     * @return redacted string summary
     */
    @Override
    public String toString() {
        return "ConnectionSlot[state=" + state + ", transport=" + transportKind + "]";
    }

    // -------------------------------------------------------------------------
    // SessionCallbacks implementation
    // -------------------------------------------------------------------------

    /**
     * Callback receiver handling handshake acceptance, intake throttling, terminal handoff, and session close events.
     */
    private final class SlotSessionCallbacks implements SessionCallbacks {

        /** Creates the per-slot callback adapter. */
        private SlotSessionCallbacks() {}

        /**
         * Records negotiated protocol format and stateful reconnect activation for the current physical epoch.
         *
         * @param epoch physical epoch on which handshake succeeded
         * @param protocolName negotiated hub protocol name
         * @param protocolVersion negotiated hub protocol version
         * @param transferFormat active wire transfer format
         * @param statefulActive {@code true} if the hub runtime enabled stateful reconnect
         */
        @Override
        public void onHandshakeAccepted(
                long epoch,
                String protocolName,
                int protocolVersion,
                Format transferFormat,
                boolean statefulActive) {
            Objects.requireNonNull(protocolName, "protocolName");
            Objects.requireNonNull(transferFormat, "transferFormat");
            synchronized (stateLock) {
                if (epoch != currentEpoch || state == State.CLOSING || state == State.REMOVED) {
                    return;
                }
                activeTransferFormat = transferFormat;
                statefulReconnectActive = statefulReconnectNegotiated
                        && hasPrivateToken
                        && transportKind == TransportKind.WEBSOCKETS
                        && protocolVersion >= 2
                        && statefulActive;
            }
        }

        /**
         * Suspends or resumes inbound fragment delivery for the active WebSocket epoch matching {@code epoch}.
         *
         * @param epoch physical epoch
         * @param paused {@code true} to pause intake, {@code false} to resume and drain buffered inbound bytes
         */
        @Override
        public void onIntakePaused(long epoch, boolean paused) {
            WsEpoch ws;
            synchronized (stateLock) {
                ws = activeWs;
                if (ws == null || ws.epoch != epoch || epoch != currentEpoch) {
                    return;
                }
            }
            ws.setIntakePaused(paused);
        }

        /**
         * Executes the transport-side terminal handoff (flushing any final frame, closing WS/SSE, or atomically
         * sealing an HTTP-11 final LP batch).
         *
         * @param handoff terminal handoff directive
         * @return observation-only completion stage settling once handoff completes
         */
        @Override
        public CompletionStage<Void> onSessionClosing(TerminalHandoff handoff) {
            Objects.requireNonNull(handoff, "handoff");
            TransportKind kind;
            synchronized (stateLock) {
                if (closingHandled || state == State.REMOVED) {
                    return CompletableFuture.completedStage(null);
                }
                closingHandled = true;
                kind = transportKind;
            }
            if (kind == TransportKind.WEBSOCKETS) {
                return handleWsSessionClosing(handoff);
            }
            if (kind == TransportKind.SERVER_SENT_EVENTS) {
                return handleSseSessionClosing(handoff);
            }
            if (kind == TransportKind.LONG_POLLING) {
                return handleLpSessionClosing(handoff);
            }
            synchronized (stateLock) {
                engine.removeLookup(ConnectionSlot.this);
                transitionStateLocked(State.CLOSING);
                transportClosed = true;
            }
            tryFinalizeSlot();
            return CompletableFuture.completedStage(null);
        }

        /**
         * Marks the hub session completely closed and releases the slot permit if transport cleanup is also finished.
         */
        @Override
        public void onSessionClosed() {
            markSessionClosedAndFinalize();
        }
    }

    /**
     * Executes terminal WebSocket handoff: immediately retires lookup token, optionally flushes the single final
     * handshake error or hub Close frame (skipped if the peer already sent a WebSocket Close frame), closes with
     * 1000/1011 under the 5-second close handshake deadline, and completes the WS exchange.
     *
     * @param handoff terminal handoff directive
     * @return observation-only completion stage
     */
    private CompletionStage<Void> handleWsSessionClosing(TerminalHandoff handoff) {
        WsEpoch ws;
        Format format;
        synchronized (stateLock) {
            engine.removeLookup(this);
            cancelInactiveTimerLocked();
            cancelAuthExpiryTimerLocked();
            wsReplacementInProgress = false;
            transitionStateLocked(State.CLOSING);
            ws = activeWs;
            format = activeTransferFormat;
            if (ws != null) {
                ws.closeInbound();
            } else {
                transportClosed = true;
            }
        }
        if (ws == null) {
            tryFinalizeSlot();
            return CompletableFuture.completedStage(null);
        }

        int closeCode;
        Format frameFormat = format;
        FramedPayload finalFrame = null;
        if (handoff instanceof TerminalHandoff.HandshakeError he) {
            finalFrame = he.errorFrame();
            frameFormat = Format.TEXT;
            closeCode = 1000;
        } else if (handoff instanceof TerminalHandoff.ServerClose sc) {
            finalFrame = sc.closeFrame().orElse(null);
            closeCode = sc.orderly() ? 1000 : 1011;
        } else {
            TerminalHandoff.SilentClose silent = (TerminalHandoff.SilentClose) handoff;
            closeCode = silent.orderly() ? 1000 : 1011;
        }

        // Physical peer close cannot be followed by a Hub write
        if (ws.peerClosed) {
            finalFrame = null;
        }

        CompletableFuture<Void> done = new CompletableFuture<>();
        if (finalFrame != null) {
            ws.output.sendFinalFrame(frameFormat, finalFrame).whenComplete((ignored, err) -> {
                ws.closeSocketWithDeadline(closeCode).whenComplete((cIgnored, cErr) -> done.complete(null));
            });
        } else {
            ws.closeSocketWithDeadline(closeCode).whenComplete((cIgnored, cErr) -> done.complete(null));
        }
        return done.minimalCompletionStage();
    }

    /**
     * Executes terminal SSE handoff: immediately retires lookup token, cancels uploads, flushes any final handshake
     * error or Close frame as a formatted SSE event under the 10-second send deadline, and closes the SSE response.
     *
     * @param handoff terminal handoff directive
     * @return observation-only completion stage
     */
    private CompletionStage<Void> handleSseSessionClosing(TerminalHandoff handoff) {
        SseOutput sse;
        UploadAttempt activeUp;
        List<UploadAttempt> queuedUps;
        synchronized (stateLock) {
            engine.removeLookup(this);
            cancelInactiveTimerLocked();
            cancelAuthExpiryTimerLocked();
            transitionStateLocked(State.CLOSING);
            sse = activeSse;
            activeUp = activeUpload;
            activeUpload = null;
            queuedUps = new ArrayList<>(uploadQueue);
            uploadQueue.clear();
            if (sse == null) {
                transportClosed = true;
            }
        }
        if (activeUp != null) {
            cancelActiveUploadForDisposal(activeUp);
        }
        for (UploadAttempt queued : queuedUps) {
            failQueuedUploadForDisposal(queued);
        }
        if (sse == null) {
            tryFinalizeSlot();
            return CompletableFuture.completedStage(null);
        }

        FramedPayload finalFrame = null;
        if (handoff instanceof TerminalHandoff.HandshakeError he) {
            finalFrame = he.errorFrame();
        } else if (handoff instanceof TerminalHandoff.ServerClose sc) {
            finalFrame = sc.closeFrame().orElse(null);
        }

        return sse.finishWithOptionalFinalFrame(finalFrame);
    }

    /**
     * Executes terminal Long Polling handoff implementing HTTP-11 atomic sealing, waiting-poll priority, anonymous
     * v0/v1 rules, and 15-second drain retention without any transient 404 lookup gap. Always completes its returned
     * stage immediately once sealed/launched so session lifecycle cleanup runs independently of the final LP GET.
     *
     * @param handoff terminal handoff directive
     * @return completed observation-only stage
     */
    private CompletionStage<Void> handleLpSessionClosing(TerminalHandoff handoff) {
        UploadAttempt activeUp;
        List<UploadAttempt> queuedUps;
        PollAttempt immediateWinner = null;
        byte[] immediateWinnerBatch = null;
        PollAttempt losingSuccessor204 = null;
        PollAttempt emptyPoll204 = null;
        PollAttempt promotedReserved = null;
        boolean markTransportClosed = false;
        long[] drainTimerSpec = null;

        synchronized (stateLock) {
            cancelInactiveTimerLocked();
            cancelAuthExpiryTimerLocked();

            activeUp = activeUpload;
            activeUpload = null;
            queuedUps = new ArrayList<>(uploadQueue);
            uploadQueue.clear();

            boolean drainEligible = allowFinalPollDrain
                    && ((handoff instanceof TerminalHandoff.HandshakeError)
                            || (handoff instanceof TerminalHandoff.ServerClose sc && sc.allowFinalPollDrain()));

            byte[] sealed = buildSealedLpBatchLocked(handoff, drainEligible);

            if (lpOutput != null) {
                lpOutput.closeOutputLocked();
            }

            if (sealed.length == 0) {
                engine.removeLookup(this);
                transitionStateLocked(State.CLOSING);
                if (activePoll != null && !activePoll.claimedData && activePoll.claimOutcome()) {
                    cancelPollWaitTimerLocked(activePoll);
                    emptyPoll204 = activePoll;
                    activePoll = null;
                }
                if (queuedSuccessor != null) {
                    losingSuccessor204 = queuedSuccessor;
                    queuedSuccessor = null;
                }
                if (activePoll == null && emptyPoll204 == null) {
                    transportClosed = true;
                    markTransportClosed = true;
                }
            } else if (activePoll != null && !activePoll.claimedData && activePoll.claimOutcome()) {
                // Priority 1: waiting empty poll takes the sealed batch immediately
                cancelPollWaitTimerLocked(activePoll);
                engine.removeLookup(this);
                transitionStateLocked(State.CLOSING);
                immediateWinner = activePoll;
                immediateWinner.claimedData = true;
                immediateWinnerBatch = sealed;
                if (queuedSuccessor != null) {
                    losingSuccessor204 = queuedSuccessor;
                    queuedSuccessor = null;
                }
            } else if (activePoll != null && activePoll.claimedData) {
                // Earlier claimed write still in flight
                if (queuedSuccessor != null) {
                    // Priority 2: already-authorized successor reserved for sealed batch
                    drainReservedReader = queuedSuccessor;
                    promotedReserved = queuedSuccessor;
                    queuedSuccessor = null;
                    sealedDrainBatch = sealed;
                    transitionStateLocked(State.DRAINING_LP);
                    drainTimerSpec = prepareInactiveTimerLocked(TransportConstants.INACTIVE_TIMEOUT_NANOS);
                } else if (!currentIdentity.authenticated() && !hasPrivateToken) {
                    releaseSealedDrainBytesLocked();
                    engine.removeLookup(this);
                    transitionStateLocked(State.CLOSING);
                } else {
                    sealedDrainBatch = sealed;
                    transitionStateLocked(State.DRAINING_LP);
                    drainTimerSpec = prepareInactiveTimerLocked(TransportConstants.INACTIVE_TIMEOUT_NANOS);
                }
            } else {
                // No active poll currently attached
                if (!currentIdentity.authenticated() && !hasPrivateToken) {
                    releaseSealedDrainBytesLocked();
                    engine.removeLookup(this);
                    transitionStateLocked(State.CLOSING);
                    transportClosed = true;
                    markTransportClosed = true;
                } else {
                    sealedDrainBatch = sealed;
                    transitionStateLocked(State.DRAINING_LP);
                    drainTimerSpec = prepareInactiveTimerLocked(TransportConstants.INACTIVE_TIMEOUT_NANOS);
                }
            }
        }

        if (drainTimerSpec != null) {
            scheduleInactiveTimerOutsideLock(
                    drainTimerSpec[0], drainTimerSpec[1], TransportConstants.INACTIVE_TIMEOUT_NANOS);
        }
        if (promotedReserved != null) {
            watchPollDisconnect(promotedReserved);
        }
        if (activeUp != null) {
            cancelActiveUploadForDisposal(activeUp);
        }
        for (UploadAttempt queued : queuedUps) {
            failQueuedUploadForDisposal(queued);
        }
        if (losingSuccessor204 != null) {
            finishTerminalPoll204(losingSuccessor204, false);
        }
        if (emptyPoll204 != null) {
            finishTerminalPoll204(emptyPoll204, true);
        }
        if (immediateWinner != null) {
            writeLongPollDataBatch(immediateWinner, immediateWinnerBatch, true);
        }
        if (markTransportClosed) {
            tryFinalizeSlot();
        }
        // Session lifecycle cleanup completes independently of the final LP GET write
        return CompletableFuture.completedStage(null);
    }

    /**
     * Builds the immutable HTTP-11 final sealed LP batch and transfers its byte charge to
     * {@link #sealedDrainBytesCharged} under {@code stateLock}.
     *
     * @param handoff terminal handoff directive
     * @param drainEligible {@code true} if terminal output retention is permitted
     * @return immutable sealed byte array (empty if nothing to drain)
     */
    private byte[] buildSealedLpBatchLocked(TerminalHandoff handoff, boolean drainEligible) {
        if (!drainEligible) {
            if (lpOutput != null) {
                lpOutput.discardQueuedFramesLocked();
            }
            return TransportConstants.EMPTY_BYTES;
        }
        if (handoff instanceof TerminalHandoff.HandshakeError he) {
            if (lpOutput != null) {
                lpOutput.discardQueuedFramesLocked();
            }
            byte[] errBytes = he.errorFrame().toByteArray();
            if (errBytes.length > 0) {
                sealedDrainBytesCharged += errBytes.length;
                engine.addQueuedOutboundBytes(errBytes.length);
            }
            return errBytes;
        }
        if (handoff instanceof TerminalHandoff.ServerClose sc) {
            byte[] queued = lpOutput != null ? lpOutput.drainQueueForSealLocked() : TransportConstants.EMPTY_BYTES;
            byte[] closeBytes = sc.closeFrame().map(FramedPayload::toByteArray).orElse(TransportConstants.EMPTY_BYTES);
            int total = queued.length + closeBytes.length;
            if (total == 0) {
                return TransportConstants.EMPTY_BYTES;
            }
            byte[] combined = new byte[total];
            System.arraycopy(queued, 0, combined, 0, queued.length);
            System.arraycopy(closeBytes, 0, combined, queued.length, closeBytes.length);
            sealedDrainBytesCharged += total;
            if (closeBytes.length > 0) {
                engine.addQueuedOutboundBytes(closeBytes.length);
            }
            return combined;
        }
        if (lpOutput != null) {
            lpOutput.discardQueuedFramesLocked();
        }
        return TransportConstants.EMPTY_BYTES;
    }

    // -------------------------------------------------------------------------
    // WebSocket physical epoch and outbound writer
    // -------------------------------------------------------------------------

    /**
     * Physical WebSocket epoch implementing {@link SocketListener} with generation fencing, ordered single-owner
     * inbound pause/open-gate buffering, serialized outbound writes with 10-second send timeout, and 5-second close
     * handshake timeout.
     */
    private final class WsEpoch implements SocketListener {

        private final Exchange exchange;
        private final boolean initialActivation;
        private final HubIdentity requestIdentity;
        private final PendingRefresh pendingRefresh;
        private final CompletableFuture<Void> exchangeDone = new CompletableFuture<>();
        private final AtomicBoolean opened = new AtomicBoolean(false);
        private final AtomicBoolean preOpenEnded = new AtomicBoolean(false);
        private final AtomicBoolean terminated = new AtomicBoolean(false);
        private final CompletableFuture<Void> closeStage = new CompletableFuture<>();

        private volatile long epoch;
        private volatile SocketWriter socketWriter;
        private volatile boolean peerClosed = false;
        private WsOutput output;

        private final Object inboundLock = new Object();
        private boolean openGate = true;
        private boolean intakePaused = false;
        private boolean drainingInbound = false;
        private boolean intakeClosed = false;
        private int pausedInboundBytes = 0;
        private final ArrayDeque<ByteBuffer> pausedInboundQueue = new ArrayDeque<>();

        /**
         * Creates a WebSocket epoch handler for an initial or replacement upgrade exchange.
         *
         * @param exchange host WebSocket exchange
         * @param initialEpoch pre-assigned epoch for initial activation (0 for replacement until open)
         * @param initialActivation {@code true} for first activation, {@code false} for stateful replacement
         * @param requestIdentity verified caller identity for this upgrade
         * @param pendingRefresh optional accepted implicit refresh for replacement
         */
        private WsEpoch(
                Exchange exchange,
                long initialEpoch,
                boolean initialActivation,
                HubIdentity requestIdentity,
                PendingRefresh pendingRefresh) {
            this.exchange = exchange;
            this.epoch = initialEpoch;
            this.initialActivation = initialActivation;
            this.requestIdentity = requestIdentity;
            this.pendingRefresh = pendingRefresh;
        }

        /**
         * Installs the opened {@link SocketWriter}, opens or resumes the hub session, fences any superseded live
         * socket on stateful replacement, and releases the inbound open gate immediately after session handoff.
         *
         * @param writer active socket writer
         */
        @Override
        public void onOpen(SocketWriter writer) {
            Objects.requireNonNull(writer, "writer");
            if (!opened.compareAndSet(false, true)) {
                return;
            }
            if (preOpenEnded.get()) {
                abortLateWriter(writer);
                return;
            }
            this.socketWriter = writer;

            if (initialActivation) {
                WsOutput out = new WsOutput(this, writer);
                boolean abortedBeforeInstall = false;
                synchronized (stateLock) {
                    if (state == State.CLOSING || state == State.REMOVED) {
                        abortedBeforeInstall = true;
                    } else {
                        this.output = out;
                        activeWs = this;
                    }
                }
                if (abortedBeforeInstall) {
                    abortLateWriter(writer);
                    exchangeDone.complete(null);
                    return;
                }
                scheduleAuthExpiryTimerOutsideLock();
                openSessionOutsideLock(
                        requestIdentity, epoch, TransportKind.WEBSOCKETS, statefulReconnectNegotiated, out);
                releaseOpenGateAndDrain();
                return;
            }

            // Stateful replacement activation
            WsEpoch oldWs;
            WsOutput newOut;
            long assignedEpoch;
            TransportSession targetSession;
            boolean commitRefresh = false;
            synchronized (stateLock) {
                if (state == State.CLOSING || state == State.REMOVED || !statefulReconnectActive) {
                    wsReplacementInProgress = false;
                    oldWs = null;
                    newOut = null;
                    assignedEpoch = 0L;
                    targetSession = null;
                } else {
                    oldWs = activeWs;
                    cancelInactiveTimerLocked();
                    wsReplacementInProgress = false;
                    assignedEpoch = ++epochCounter;
                    currentEpoch = assignedEpoch;
                    this.epoch = assignedEpoch;
                    newOut = new WsOutput(this, writer);
                    this.output = newOut;
                    activeWs = this;
                    transitionStateLocked(State.ATTACHED);
                    targetSession = session;
                    if (pendingRefresh != null
                            && identityRevision == pendingRefresh.snapshotRevision
                            && !isStaleExpiration(currentIdentity.expiresAt(), pendingRefresh.proposed.expiresAt())
                            && (pendingRefresh.proposed.expiresAt().isEmpty()
                                    || pendingRefresh.proposed.expiresAt().get().isAfter(engine.utcNow()))) {
                        identityRevision++;
                        currentIdentity = pendingRefresh.proposed;
                        commitRefresh = true;
                    }
                }
            }
            if (newOut == null) {
                abortLateWriter(writer);
                exchangeDone.complete(null);
                return;
            }

            if (commitRefresh) {
                scheduleAuthExpiryTimerOutsideLock();
            }

            // Fence and detach superseded live socket BEFORE calling resume on the new epoch
            if (oldWs != null) {
                long oldEpoch = oldWs.epoch;
                oldWs.retireSuperseded();
                if (targetSession != null) {
                    try {
                        targetSession.detach(oldEpoch);
                    } catch (Throwable t) {
                        TransportConstants.rethrowIfFatal(t);
                    }
                }
            }

            if (commitRefresh) {
                enqueueSessionRefresh(assignedEpoch, pendingRefresh.proposed);
            }

            CompletionStage<Void> resumeStage = null;
            if (targetSession != null) {
                try {
                    resumeStage = targetSession.resume(assignedEpoch, newOut);
                } catch (Throwable t) {
                    TransportConstants.rethrowIfFatal(t);
                    closeInbound();
                    terminateConnection(TransportEndCause.INTERNAL_ERROR, false, false);
                    return;
                }
            }

            // Lift openGate immediately after resume(...) installs assignedEpoch (do NOT wait for resumeStage
            // completion, so inbound peer Sequence/Ack runs concurrently with outbound replay!).
            releaseOpenGateAndDrain();

            if (resumeStage != null) {
                resumeStage.whenComplete((ignored, err) -> {
                    if (err != null) {
                        boolean stillCurrent;
                        synchronized (stateLock) {
                            stillCurrent = (activeWs == this && currentEpoch == assignedEpoch);
                        }
                        if (stillCurrent) {
                            terminateConnection(TransportEndCause.INTERNAL_ERROR, false, false);
                        }
                    }
                });
            }
        }

        /**
         * Delivers an inbound WebSocket fragment without mutating the borrowed buffer, enforcing epoch fencing,
         * strict FIFO ordering across pause/drain transitions, and bounded pause buffering (terminating with
         * {@link TransportEndCause#READ_OVERFLOW} if an unsuspendable fragment exceeds 65,536 bytes).
         *
         * @param format WebSocket message format
         * @param bytes borrowed read-only fragment slice
         * @param last {@code true} if end of WS message (ignored for Hub record boundaries)
         */
        @Override
        public void onFragment(Format format, ByteBuffer bytes, boolean last) {
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(bytes, "bytes");
            long myEpoch = this.epoch;
            synchronized (stateLock) {
                if (activeWs != this || currentEpoch != myEpoch || state != State.ATTACHED) {
                    return;
                }
            }

            ByteBuffer dup = bytes.duplicate();
            int remaining = dup.remaining();
            if (remaining == 0) {
                return;
            }

            boolean overflow = false;
            ByteBuffer toDeliverNow = null;
            synchronized (inboundLock) {
                if (intakeClosed) {
                    return;
                }
                if (openGate || intakePaused || drainingInbound || !pausedInboundQueue.isEmpty()) {
                    if (pausedInboundBytes + remaining > TransportConstants.PAUSE_WATERMARK_BYTES) {
                        overflow = true;
                        intakeClosed = true;
                        pausedInboundQueue.clear();
                        pausedInboundBytes = 0;
                    } else {
                        byte[] copy = new byte[remaining];
                        dup.get(copy);
                        pausedInboundQueue.addLast(ByteBuffer.wrap(copy).asReadOnlyBuffer());
                        pausedInboundBytes += remaining;
                    }
                } else {
                    drainingInbound = true;
                    byte[] copy = new byte[remaining];
                    dup.get(copy);
                    toDeliverNow = ByteBuffer.wrap(copy).asReadOnlyBuffer();
                }
            }

            if (overflow) {
                terminateConnection(TransportEndCause.READ_OVERFLOW, false, false);
                return;
            }
            if (toDeliverNow != null) {
                TransportSession targetSession;
                synchronized (stateLock) {
                    if (activeWs != this || currentEpoch != myEpoch || state != State.ATTACHED) {
                        synchronized (inboundLock) {
                            drainingInbound = false;
                        }
                        return;
                    }
                    targetSession = session;
                }
                if (targetSession != null) {
                    deliverInboundBuffer(targetSession, myEpoch, toDeliverNow);
                }
                drainPausedInboundLoop();
            }
        }

        /**
         * Handles a peer WebSocket Close frame, closing outbound writes immediately (no Hub frame may follow a
         * physical peer Close) and permanently invalidating the connection without logging peer reason verbatim.
         *
         * @param code WebSocket close status code
         * @param reason peer close reason text (never logged)
         */
        @Override
        public void onClose(int code, String reason) {
            if (!terminated.compareAndSet(false, true)) {
                return;
            }
            peerClosed = true;
            closeInbound();
            if (output != null) {
                output.invalidateAndFailPending("Peer closed WebSocket.");
            }
            long myEpoch = this.epoch;
            boolean current;
            synchronized (stateLock) {
                current = (activeWs == this && currentEpoch == myEpoch);
            }
            if (!current) {
                TransportConstants.safeAbort(exchange);
                exchangeDone.complete(null);
                closeStage.complete(null);
                return;
            }
            terminateConnection(TransportEndCause.ORDERLY_CLOSE, false, false);
        }

        /**
         * Handles a post-open WebSocket error: detaches for stateful reconnect if eligible, otherwise terminates the
         * logical connection.
         *
         * @param failure transport failure cause
         */
        @Override
        public void onError(Throwable failure) {
            handleAbruptPhysicalLoss();
        }

        /**
         * Handles exchange disconnect observation before or after {@code onOpen}.
         */
        private void onDisconnected() {
            if (!opened.get()) {
                onPreOpenFailure();
                return;
            }
            handleAbruptPhysicalLoss();
        }

        /**
         * Handles pre-open upgrade failure or cancellation without leaking permits or disturbing a detached slot's
         * original 15-second deadline.
         */
        private void onPreOpenFailure() {
            if (!preOpenEnded.compareAndSet(false, true)) {
                return;
            }
            if (opened.get()) {
                return;
            }
            closeInbound();
            if (initialActivation) {
                boolean retired = false;
                synchronized (stateLock) {
                    if (state != State.REMOVED && !sessionOpened) {
                        engine.removeLookup(ConnectionSlot.this);
                        cancelInactiveTimerLocked();
                        cancelAuthExpiryTimerLocked();
                        transitionStateLocked(State.REMOVED);
                        retired = true;
                    }
                }
                if (retired) {
                    completeRetirement();
                }
            } else {
                synchronized (stateLock) {
                    wsReplacementInProgress = false;
                }
            }
            exchangeDone.complete(null);
        }

        /**
         * Handles abrupt physical socket loss: transitions to {@link State#DETACHED} with a fresh 15-second window if
         * stateful reconnect is active, otherwise terminates the logical connection.
         */
        private void handleAbruptPhysicalLoss() {
            if (!terminated.compareAndSet(false, true)) {
                return;
            }
            long myEpoch = this.epoch;
            boolean detachEligible = false;
            boolean current = false;
            TransportSession targetSession = null;
            long[] detachTimerSpec = null;

            closeInbound();
            synchronized (stateLock) {
                if (activeWs == this && currentEpoch == myEpoch) {
                    current = true;
                    if (state == State.ATTACHED && statefulReconnectActive) {
                        detachEligible = true;
                        activeWs = null;
                        transitionStateLocked(State.DETACHED);
                        detachTimerSpec = prepareInactiveTimerLocked(TransportConstants.INACTIVE_TIMEOUT_NANOS);
                        targetSession = session;
                    }
                }
            }

            if (!current) {
                failOutputAndFinishExchange();
                return;
            }

            if (detachEligible) {
                failOutputAndFinishExchange();
                if (detachTimerSpec != null) {
                    scheduleInactiveTimerOutsideLock(
                            detachTimerSpec[0], detachTimerSpec[1], TransportConstants.INACTIVE_TIMEOUT_NANOS);
                }
                if (targetSession != null) {
                    try {
                        targetSession.detach(myEpoch);
                    } catch (Throwable t) {
                        TransportConstants.rethrowIfFatal(t);
                    }
                }
                return;
            }

            failOutputAndFinishExchange();
            terminateConnection(TransportEndCause.PEER_LOST, false, true);
        }

        /**
         * Fences and retires this epoch when superseded by an eligible stateful replacement upgrade.
         */
        private void retireSuperseded() {
            terminated.set(true);
            closeInbound();
            if (output != null) {
                output.invalidateAndFailPending("WebSocket epoch superseded.");
            }
            TransportConstants.safeAbort(exchange);
            exchangeDone.complete(null);
        }

        /**
         * Aborts this WebSocket immediately during forced shutdown or send timeout.
         */
        private void abortNow() {
            terminated.set(true);
            closeInbound();
            if (output != null) {
                output.invalidateAndFailPending("WebSocket transport aborted.");
            }
            TransportConstants.safeAbort(exchange);
            exchangeDone.complete(null);
            closeStage.complete(null);
            synchronized (stateLock) {
                if (activeWs == this) {
                    activeWs = null;
                }
                if (state == State.CLOSING) {
                    transportClosed = true;
                }
            }
            tryFinalizeSlot();
        }

        /**
         * Initiates the WebSocket closing handshake with legal close code {@code closeCode} and empty reason, bounded
         * by the 5-second close handshake deadline.
         *
         * @param closeCode legal WebSocket close code (1000 or 1011)
         * @return stage settling once close finishes or aborts on timeout
         */
        private CompletionStage<Void> closeSocketWithDeadline(int closeCode) {
            if (!closeStage.isDone()) {
                terminated.set(true);
                SocketWriter writer = this.socketWriter;
                if (writer == null) {
                    abortNow();
                    return closeStage;
                }
                if (output != null) {
                    output.invalidateAndFailPending("WebSocket closing.");
                }
                long deadline = engine.nanoNow() + TransportConstants.WS_CLOSE_TIMEOUT_NANOS;
                EngineTimer closeTimer = engine.tryScheduleNanos(
                        TransportConstants.WS_CLOSE_TIMEOUT_NANOS,
                        () -> onCloseTimeout(deadline));
                if (closeTimer == null) {
                    abortNow();
                    return closeStage;
                }
                CompletionStage<Void> wsClose;
                try {
                    wsClose = writer.close(closeCode, "");
                } catch (Throwable t) {
                    TransportConstants.rethrowIfFatal(t);
                    closeTimer.cancel();
                    abortNow();
                    return closeStage;
                }
                wsClose.whenComplete((ignored, err) -> {
                    closeTimer.cancel();
                    if (err != null) {
                        TransportConstants.safeAbort(exchange);
                    }
                    exchangeDone.complete(null);
                    closeStage.complete(null);
                    synchronized (stateLock) {
                        if (activeWs == this) {
                            activeWs = null;
                        }
                        if (state == State.CLOSING) {
                            transportClosed = true;
                        }
                    }
                    tryFinalizeSlot();
                });
            }
            return closeStage;
        }

        /**
         * Enforces the 5-second WebSocket close handshake deadline, aborting the socket if peer close did not finish.
         *
         * @param expectedDeadlineNanos target monotonic deadline
         */
        private void onCloseTimeout(long expectedDeadlineNanos) {
            if (closeStage.isDone()) {
                return;
            }
            long now = engine.nanoNow();
            if (now < expectedDeadlineNanos) {
                EngineTimer timer = engine.tryScheduleNanos(
                        expectedDeadlineNanos - now,
                        () -> onCloseTimeout(expectedDeadlineNanos));
                if (timer == null) {
                    abortNow();
                } else if (closeStage.isDone()) {
                    timer.cancel();
                }
                return;
            }
            abortNow();
        }

        /**
         * Releases {@link #openGate} after session open or {@code resume(...)} returns and drains any fragments that
         * arrived before installation in strict FIFO order.
         */
        private void releaseOpenGateAndDrain() {
            boolean startDrain = false;
            synchronized (inboundLock) {
                openGate = false;
                if (!intakeClosed && !intakePaused && !drainingInbound && !pausedInboundQueue.isEmpty()) {
                    drainingInbound = true;
                    startDrain = true;
                }
            }
            if (startDrain) {
                drainPausedInboundLoop();
            }
        }

        /**
         * Updates inbound pause state and starts single-owner FIFO draining when resumed.
         *
         * @param paused {@code true} to pause intake, {@code false} to resume
         */
        private void setIntakePaused(boolean paused) {
            boolean startDrain = false;
            synchronized (inboundLock) {
                if (intakeClosed) {
                    return;
                }
                intakePaused = paused;
                if (!paused && !openGate && !drainingInbound && !pausedInboundQueue.isEmpty()) {
                    drainingInbound = true;
                    startDrain = true;
                }
            }
            if (startDrain) {
                drainPausedInboundLoop();
            }
        }

        /**
         * Single-owner FIFO inbound drain loop polling one buffered slice at a time so reentrant pause requests
         * preserve remaining queued slices and concurrent fragments never overtake queued slices.
         */
        private void drainPausedInboundLoop() {
            long myEpoch = this.epoch;
            while (true) {
                ByteBuffer next;
                synchronized (inboundLock) {
                    if (intakeClosed || openGate || intakePaused || pausedInboundQueue.isEmpty()) {
                        drainingInbound = false;
                        return;
                    }
                    next = pausedInboundQueue.pollFirst();
                    pausedInboundBytes -= next.remaining();
                }
                TransportSession targetSession;
                synchronized (stateLock) {
                    if (activeWs != this || currentEpoch != myEpoch || state != State.ATTACHED) {
                        synchronized (inboundLock) {
                            drainingInbound = false;
                        }
                        return;
                    }
                    targetSession = session;
                }
                if (targetSession == null) {
                    synchronized (inboundLock) {
                        drainingInbound = false;
                    }
                    return;
                }
                deliverInboundBuffer(targetSession, myEpoch, next);
            }
        }

        /**
         * Delivers one owned read-only inbound buffer to the hub session, terminating cleanly on unexpected failure.
         *
         * @param targetSession target logical session
         * @param myEpoch physical epoch
         * @param buffer immutable inbound bytes
         */
        private void deliverInboundBuffer(TransportSession targetSession, long myEpoch, ByteBuffer buffer) {
            try {
                targetSession.receive(myEpoch, buffer);
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
                terminateConnection(TransportEndCause.INTERNAL_ERROR, false, false);
            }
        }

        /**
         * Closes inbound acceptance and discards any buffered paused slices under {@code inboundLock}.
         */
        private void closeInbound() {
            synchronized (inboundLock) {
                intakeClosed = true;
                pausedInboundQueue.clear();
                pausedInboundBytes = 0;
            }
        }

        /**
         * Invalidates this epoch's writer, releases its byte charges, and settles the physical exchange stage.
         */
        private void failOutputAndFinishExchange() {
            if (output != null) {
                output.invalidateAndFailPending("WebSocket epoch closed.");
            }
            TransportConstants.safeAbort(exchange);
            exchangeDone.complete(null);
            closeStage.complete(null);
        }

        /**
         * Aborts a writer delivered after pre-open cancellation or slot retirement.
         *
         * @param writer stale socket writer
         */
        private void abortLateWriter(SocketWriter writer) {
            try {
                writer.close(1000, "");
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
            }
            TransportConstants.safeAbort(exchange);
        }
    }

    /**
     * Serialized outbound writer for one WebSocket physical epoch enforcing 65,536/32,768 watermarks and 10-second send
     * deadlines without scheduling timers or invoking listeners while holding {@code writeLock}.
     */
    private final class WsOutput implements TransportOutput {

        private final WsEpoch owner;
        private final SocketWriter writer;
        private final Object writeLock = new Object();
        private final ArrayDeque<QueuedFrame> queue = new ArrayDeque<>();
        private final List<Runnable> writableListeners = new ArrayList<>();

        private boolean inFlight = false;
        private boolean closed = false;
        private int bufferedBytes = 0;
        private boolean paused = false;
        private QueuedFrame activeFrame;
        private EngineTimer activeSendTimer;

        /**
         * Creates a WebSocket outbound writer bound to {@code owner}.
         *
         * @param owner owning WebSocket epoch
         * @param writer underlying host socket writer
         */
        private WsOutput(WsEpoch owner, SocketWriter writer) {
            this.owner = owner;
            this.writer = writer;
        }

        /**
         * Enqueues one complete framed payload for ordered WebSocket delivery.
         *
         * @param format wire format (TEXT or BINARY)
         * @param payload immutable framed payload
         * @return observation-only completion stage settling when sent or failed
         */
        @Override
        public CompletionStage<Void> send(Format format, FramedPayload payload) {
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(payload, "payload");
            return enqueueFrame(format, payload, false);
        }

        /**
         * Enqueues a final terminal frame (handshake error or Close) even while closing, failing if already aborted or
         * peer-closed.
         *
         * @param format wire format
         * @param payload final framed payload
         * @return completion stage settling once flushed or timed out
         */
        private CompletionStage<Void> sendFinalFrame(Format format, FramedPayload payload) {
            return enqueueFrame(format, payload, true);
        }

        /**
         * Internal enqueue path supporting both ordinary sends and terminal close-frame flush.
         *
         * @param format wire format
         * @param payload immutable framed payload
         * @param allowDuringClosing {@code true} for the single terminal frame during close handoff
         * @return observation-only completion stage
         */
        private CompletionStage<Void> enqueueFrame(Format format, FramedPayload payload, boolean allowDuringClosing) {
            CompletableFuture<Void> done = new CompletableFuture<>();
            QueuedFrame toStart = null;
            synchronized (writeLock) {
                if (closed || owner.peerClosed || (!allowDuringClosing && owner.terminated.get())) {
                    return CompletableFuture.failedStage(
                            engine.failureFactory().create(HubFailure.Code.DISCONNECTED, "WebSocket writer closed."));
                }
                int len = payload.length();
                bufferedBytes += len;
                engine.addQueuedOutboundBytes(len);
                if (bufferedBytes >= TransportConstants.PAUSE_WATERMARK_BYTES) {
                    paused = true;
                }
                QueuedFrame frame = new QueuedFrame(format, payload, done);
                if (!inFlight) {
                    inFlight = true;
                    activeFrame = frame;
                    toStart = frame;
                } else {
                    queue.addLast(frame);
                }
            }
            if (toStart != null) {
                dispatchFrame(toStart);
            }
            return done.minimalCompletionStage();
        }

        /**
         * Returns the currently buffered and in-flight outbound byte count for this epoch.
         *
         * @return buffered bytes
         */
        @Override
        public int bufferedBytes() {
            synchronized (writeLock) {
                return bufferedBytes;
            }
        }

        /**
         * Returns whether outbound backpressure is active on this epoch.
         *
         * @return {@code true} if paused
         */
        @Override
        public boolean isPaused() {
            synchronized (writeLock) {
                return paused;
            }
        }

        /**
         * Registers a writability listener invoked outside locks once buffered bytes fall to or below 32,768.
         *
         * @param listener non-null callback
         */
        @Override
        public void onWritable(Runnable listener) {
            Objects.requireNonNull(listener, "listener");
            boolean runNow;
            synchronized (writeLock) {
                if (!paused || closed) {
                    runNow = true;
                } else {
                    writableListeners.add(listener);
                    runNow = false;
                }
            }
            if (runNow) {
                notifyWritableListeners(List.of(listener));
            }
        }

        /**
         * Starts sending {@code frame} on {@link #writer} bounded by the 10-second send deadline scheduled outside
         * {@code writeLock}.
         *
         * @param frame head frame to send
         */
        private void dispatchFrame(QueuedFrame frame) {
            long deadline = engine.nanoNow() + TransportConstants.SEND_TIMEOUT_NANOS;
            if (!scheduleSendTimerOutsideLock(frame, deadline, TransportConstants.SEND_TIMEOUT_NANOS)) {
                return;
            }

            CompletionStage<Void> sendStage;
            try {
                sendStage = writer.send(frame.format, frame.payload.asReadOnlyBuffer());
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
                onSendFailed(frame, TransportEndCause.PEER_LOST);
                return;
            }
            sendStage.whenComplete((ignored, err) -> {
                if (err != null) {
                    onSendFailed(frame, TransportEndCause.PEER_LOST);
                } else {
                    onSendCompleted(frame);
                }
            });
        }

        /**
         * Submits the send timeout timer outside {@code writeLock} and binds it if {@code frame} is still active.
         *
         * @param frame active frame
         * @param deadline target monotonic deadline
         * @param delayNanos positive or zero delay in nanoseconds
         * @return {@code true} if still active and armed, {@code false} if rejected or already retired
         */
        private boolean scheduleSendTimerOutsideLock(QueuedFrame frame, long deadline, long delayNanos) {
            EngineTimer timer = engine.tryScheduleNanos(delayNanos, () -> onSendTimeout(frame, deadline));
            if (timer == null) {
                onSendFailed(frame, TransportEndCause.INTERNAL_ERROR);
                return false;
            }
            boolean keep;
            synchronized (writeLock) {
                keep = (activeFrame == frame && !closed);
                if (keep) {
                    activeSendTimer = timer;
                }
            }
            if (!keep) {
                timer.cancel();
                return false;
            }
            return true;
        }

        /**
         * Completes an in-flight WebSocket frame write, releases its byte charge, wakes paused writers if at or below
         * 32,768 bytes, and pumps the next queued frame.
         *
         * @param frame completed frame
         */
        private void onSendCompleted(QueuedFrame frame) {
            QueuedFrame next = null;
            List<Runnable> listeners = List.of();
            synchronized (writeLock) {
                if (activeFrame != frame) {
                    return;
                }
                if (activeSendTimer != null) {
                    activeSendTimer.cancel();
                    activeSendTimer = null;
                }
                activeFrame = null;
                releaseFrameBytesLocked(frame.payload.length());
                if (paused && bufferedBytes <= TransportConstants.RESUME_WATERMARK_BYTES) {
                    paused = false;
                    listeners = drainListenersLocked();
                }
                if (!closed && !queue.isEmpty()) {
                    next = queue.pollFirst();
                    activeFrame = next;
                } else {
                    inFlight = false;
                }
            }
            frame.done.complete(null);
            notifyWritableListeners(listeners);
            if (next != null) {
                dispatchFrame(next);
            }
        }

        /**
         * Enforces the 10-second WebSocket physical send deadline, rescheduling outside {@code writeLock} if fired
         * early.
         *
         * @param frame in-flight frame
         * @param expectedDeadlineNanos target monotonic deadline
         */
        private void onSendTimeout(QueuedFrame frame, long expectedDeadlineNanos) {
            long rescheduleRemaining = -1L;
            synchronized (writeLock) {
                if (activeFrame != frame) {
                    return;
                }
                activeSendTimer = null;
                long now = engine.nanoNow();
                if (now < expectedDeadlineNanos) {
                    rescheduleRemaining = expectedDeadlineNanos - now;
                }
            }
            if (rescheduleRemaining >= 0L) {
                scheduleSendTimerOutsideLock(frame, expectedDeadlineNanos, rescheduleRemaining);
                return;
            }
            onSendFailed(frame, TransportEndCause.SEND_TIMEOUT);
        }

        /**
         * Handles physical WebSocket send failure or timeout, failing pending writes, releasing all byte charges, and
         * terminating the connection (or detaching on peer loss if stateful reconnect is active; send timeout is
         * always terminal).
         *
         * @param frame failed frame
         * @param cause failure cause
         */
        private void onSendFailed(QueuedFrame frame, TransportEndCause cause) {
            boolean wasActive;
            synchronized (writeLock) {
                wasActive = (activeFrame == frame);
            }
            if (!wasActive) {
                return;
            }
            invalidateAndFailPending(
                    cause == TransportEndCause.SEND_TIMEOUT ? "WebSocket send timed out." : "WebSocket send failed.");
            if (cause == TransportEndCause.SEND_TIMEOUT) {
                owner.abortNow();
                terminateConnection(TransportEndCause.SEND_TIMEOUT, false, true);
            } else {
                owner.handleAbruptPhysicalLoss();
            }
        }

        /**
         * Permanently invalidates this writer, fails all in-flight and queued send stages, releases every charged
         * byte once, and notifies waiting writability listeners outside {@code writeLock}.
         *
         * @param safeSummary sanitized failure summary
         */
        private void invalidateAndFailPending(String safeSummary) {
            List<QueuedFrame> failed = new ArrayList<>();
            List<Runnable> listeners;
            synchronized (writeLock) {
                if (closed && activeFrame == null && queue.isEmpty()) {
                    return;
                }
                closed = true;
                if (activeSendTimer != null) {
                    activeSendTimer.cancel();
                    activeSendTimer = null;
                }
                if (activeFrame != null) {
                    failed.add(activeFrame);
                    releaseFrameBytesLocked(activeFrame.payload.length());
                    activeFrame = null;
                }
                while (!queue.isEmpty()) {
                    QueuedFrame q = queue.pollFirst();
                    failed.add(q);
                    releaseFrameBytesLocked(q.payload.length());
                }
                inFlight = false;
                paused = false;
                listeners = drainListenersLocked();
            }
            HubFailure failure = engine.failureFactory().create(HubFailure.Code.DISCONNECTED, safeSummary);
            for (QueuedFrame f : failed) {
                f.done.completeExceptionally(failure);
            }
            notifyWritableListeners(listeners);
        }

        /**
         * Decrements buffered outbound byte charges under {@code writeLock}.
         *
         * @param len released byte length
         */
        private void releaseFrameBytesLocked(int len) {
            if (len > 0) {
                bufferedBytes -= len;
                engine.addQueuedOutboundBytes(-len);
            }
        }

        /**
         * Drains registered writability listeners under {@code writeLock}.
         *
         * @return snapshot list of listeners
         */
        private List<Runnable> drainListenersLocked() {
            if (writableListeners.isEmpty()) {
                return List.of();
            }
            List<Runnable> copy = new ArrayList<>(writableListeners);
            writableListeners.clear();
            return copy;
        }
    }

    // -------------------------------------------------------------------------
    // Server-Sent Events outbound writer
    // -------------------------------------------------------------------------

    /**
     * Serialized outbound writer for one Server-Sent Events stream flushing the opening {@code :\r\n} comment before
     * any formatted event and enforcing 65,536/32,768 watermarks and 10-second send deadlines without holding
     * {@code writeLock} across scheduler submissions or callbacks.
     */
    private final class SseOutput implements TransportOutput {

        private final Exchange exchange;
        private final long epoch;
        private final CompletableFuture<Void> exchangeDone = new CompletableFuture<>();
        private final Object writeLock = new Object();
        private final ArrayDeque<QueuedFrame> queue = new ArrayDeque<>();
        private final List<Runnable> writableListeners = new ArrayList<>();

        private boolean openingInFlight = true;
        private boolean inFlight = false;
        private boolean closed = false;
        private boolean finishAfterDrain = false;
        private CompletableFuture<Void> closeFinishFuture;
        private int bufferedBytes = 0;
        private boolean paused = false;
        private QueuedFrame activeFrame;
        private EngineTimer activeSendTimer;

        /**
         * Creates an SSE stream writer bound to {@code exchange}.
         *
         * @param exchange host SSE exchange
         * @param epoch assigned physical epoch
         */
        private SseOutput(Exchange exchange, long epoch) {
            this.exchange = exchange;
            this.epoch = epoch;
        }

        /**
         * Starts HTTP 200 SSE headers, flushes the mandatory {@code :\r\n} comment immediately, watches peer
         * disconnect, and opens the logical hub session.
         *
         * @param initialIdentity verified caller identity
         */
        private void startOpeningAndSession(HubIdentity initialIdentity) {
            exchange.disconnected().whenComplete((ignored, err) -> {
                abortNow();
                terminateConnection(TransportEndCause.PEER_LOST, false, true);
            });

            long deadline = engine.nanoNow() + TransportConstants.SEND_TIMEOUT_NANOS;
            if (!scheduleOpeningTimerOutsideLock(deadline, TransportConstants.SEND_TIMEOUT_NANOS)) {
                return;
            }

            CompletionStage<Void> startStage;
            try {
                startStage = exchange.start(200, TransportConstants.SSE_HEADERS);
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
                failStream(TransportEndCause.INTERNAL_ERROR);
                return;
            }
            startStage.whenComplete((ignored, startErr) -> {
                if (startErr != null) {
                    failStream(TransportEndCause.PEER_LOST);
                    return;
                }
                CompletionStage<Void> commentStage;
                try {
                    commentStage = exchange.write(
                            ByteBuffer.wrap(SseMessageFormatter.OPENING_COMMENT).asReadOnlyBuffer(), true);
                } catch (Throwable t) {
                    TransportConstants.rethrowIfFatal(t);
                    failStream(TransportEndCause.INTERNAL_ERROR);
                    return;
                }
                commentStage.whenComplete((cIgnored, cErr) -> {
                    if (cErr != null) {
                        failStream(TransportEndCause.PEER_LOST);
                        return;
                    }
                    onOpeningFlushed();
                });
            });

            openSessionOutsideLock(initialIdentity, epoch, TransportKind.SERVER_SENT_EVENTS, false, this);
        }

        /**
         * Enqueues one complete UTF-8 framed payload for formatted SSE delivery. Empty payloads complete immediately
         * without emitting an empty SSE event.
         *
         * @param format wire format (must be {@link Format#TEXT})
         * @param payload immutable framed payload
         * @return observation-only completion stage
         */
        @Override
        public CompletionStage<Void> send(Format format, FramedPayload payload) {
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(payload, "payload");
            if (format != Format.TEXT) {
                return CompletableFuture.failedStage(
                        engine.failureFactory().create(HubFailure.Code.PROTOCOL, "SSE supports text format only."));
            }
            if (payload.length() == 0) {
                return CompletableFuture.completedStage(null);
            }
            return enqueueSseFrame(payload, false);
        }

        /**
         * Internal enqueue helper for ordinary SSE sends and the optional terminal close frame.
         *
         * @param payload framed UTF-8 payload
         * @param terminal {@code true} if sent from terminal session closing handoff
         * @return observation-only completion stage
         */
        private CompletionStage<Void> enqueueSseFrame(FramedPayload payload, boolean terminal) {
            CompletableFuture<Void> done = new CompletableFuture<>();
            QueuedFrame toStart = null;
            synchronized (writeLock) {
                if (closed || (!terminal && finishAfterDrain)) {
                    return CompletableFuture.failedStage(
                            engine.failureFactory().create(HubFailure.Code.DISCONNECTED, "SSE stream closed."));
                }
                int len = payload.length();
                bufferedBytes += len;
                engine.addQueuedOutboundBytes(len);
                if (bufferedBytes >= TransportConstants.PAUSE_WATERMARK_BYTES) {
                    paused = true;
                }
                QueuedFrame frame = new QueuedFrame(Format.TEXT, payload, done);
                if (!openingInFlight && !inFlight) {
                    inFlight = true;
                    activeFrame = frame;
                    toStart = frame;
                } else {
                    queue.addLast(frame);
                }
            }
            if (toStart != null) {
                dispatchSseFrame(toStart);
            }
            return done.minimalCompletionStage();
        }

        /**
         * Flushes an optional terminal frame (handshake error or Close) and completes the SSE HTTP response cleanly.
         *
         * @param finalFrame optional final UTF-8 frame
         * @return observation-only completion stage settling when EOF is reached
         */
        private CompletionStage<Void> finishWithOptionalFinalFrame(FramedPayload finalFrame) {
            CompletableFuture<Void> done = new CompletableFuture<>();
            QueuedFrame toStart = null;
            boolean completeImmediately = false;
            synchronized (writeLock) {
                if (closed) {
                    completeImmediately = true;
                } else {
                    finishAfterDrain = true;
                    closeFinishFuture = done;
                    if (finalFrame != null && finalFrame.length() > 0) {
                        int len = finalFrame.length();
                        bufferedBytes += len;
                        engine.addQueuedOutboundBytes(len);
                        QueuedFrame frame = new QueuedFrame(Format.TEXT, finalFrame, new CompletableFuture<>());
                        if (!openingInFlight && !inFlight) {
                            inFlight = true;
                            activeFrame = frame;
                            toStart = frame;
                        } else {
                            queue.addLast(frame);
                        }
                    } else if (!openingInFlight && !inFlight && queue.isEmpty()) {
                        closed = true;
                        completeImmediately = true;
                    }
                }
            }
            if (toStart != null) {
                dispatchSseFrame(toStart);
            } else if (completeImmediately) {
                finishCleanly(done);
            }
            return done.minimalCompletionStage();
        }

        /**
         * Returns the currently buffered and in-flight SSE payload bytes.
         *
         * @return buffered bytes
         */
        @Override
        public int bufferedBytes() {
            synchronized (writeLock) {
                return bufferedBytes;
            }
        }

        /**
         * Returns whether SSE outbound backpressure is active.
         *
         * @return {@code true} if paused
         */
        @Override
        public boolean isPaused() {
            synchronized (writeLock) {
                return paused;
            }
        }

        /**
         * Registers a writability listener invoked outside locks once buffered bytes drop to or below 32,768.
         *
         * @param listener non-null callback
         */
        @Override
        public void onWritable(Runnable listener) {
            Objects.requireNonNull(listener, "listener");
            boolean runNow;
            synchronized (writeLock) {
                if (!paused || closed) {
                    runNow = true;
                } else {
                    writableListeners.add(listener);
                    runNow = false;
                }
            }
            if (runNow) {
                notifyWritableListeners(List.of(listener));
            }
        }

        /**
         * Schedules the 10-second opening comment deadline outside {@code writeLock}.
         *
         * @param deadline target monotonic deadline
         * @param delayNanos positive or zero delay in nanoseconds
         * @return {@code true} if armed while still opening
         */
        private boolean scheduleOpeningTimerOutsideLock(long deadline, long delayNanos) {
            EngineTimer timer = engine.tryScheduleNanos(delayNanos, () -> onOpeningTimeout(deadline));
            if (timer == null) {
                failStream(TransportEndCause.INTERNAL_ERROR);
                return false;
            }
            boolean keep;
            synchronized (writeLock) {
                keep = (openingInFlight && !closed);
                if (keep) {
                    activeSendTimer = timer;
                }
            }
            if (!keep) {
                timer.cancel();
                return false;
            }
            return true;
        }

        /**
         * Marks the opening {@code :\r\n} comment flush complete and pumps any queued SSE frames.
         */
        private void onOpeningFlushed() {
            QueuedFrame next = null;
            CompletableFuture<Void> finishNow = null;
            synchronized (writeLock) {
                if (!openingInFlight || closed) {
                    return;
                }
                openingInFlight = false;
                if (activeSendTimer != null) {
                    activeSendTimer.cancel();
                    activeSendTimer = null;
                }
                if (!queue.isEmpty()) {
                    inFlight = true;
                    next = queue.pollFirst();
                    activeFrame = next;
                } else if (finishAfterDrain) {
                    closed = true;
                    finishNow = closeFinishFuture;
                }
            }
            if (next != null) {
                dispatchSseFrame(next);
            } else if (finishNow != null) {
                finishCleanly(finishNow);
            }
        }

        /**
         * Enforces the 10-second send deadline on the opening SSE comment flush, rescheduling outside {@code writeLock}
         * if fired early.
         *
         * @param expectedDeadlineNanos target monotonic deadline
         */
        private void onOpeningTimeout(long expectedDeadlineNanos) {
            long rescheduleRemaining = -1L;
            synchronized (writeLock) {
                if (!openingInFlight || closed) {
                    return;
                }
                activeSendTimer = null;
                long now = engine.nanoNow();
                if (now < expectedDeadlineNanos) {
                    rescheduleRemaining = expectedDeadlineNanos - now;
                }
            }
            if (rescheduleRemaining >= 0L) {
                scheduleOpeningTimerOutsideLock(expectedDeadlineNanos, rescheduleRemaining);
                return;
            }
            failStream(TransportEndCause.SEND_TIMEOUT);
        }

        /**
         * Formats and writes one SSE event with {@code flush = true} bounded by the 10-second send deadline.
         *
         * @param frame head frame to write
         */
        private void dispatchSseFrame(QueuedFrame frame) {
            byte[] formatted = SseMessageFormatter.format(frame.payload.asReadOnlyBuffer());
            long deadline = engine.nanoNow() + TransportConstants.SEND_TIMEOUT_NANOS;
            if (!scheduleSseWriteTimerOutsideLock(frame, deadline, TransportConstants.SEND_TIMEOUT_NANOS)) {
                return;
            }

            CompletionStage<Void> writeStage;
            try {
                writeStage = exchange.write(ByteBuffer.wrap(formatted).asReadOnlyBuffer(), true);
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
                failStream(TransportEndCause.PEER_LOST);
                return;
            }
            writeStage.whenComplete((ignored, err) -> {
                if (err != null) {
                    failStream(TransportEndCause.PEER_LOST);
                } else {
                    onSseWriteCompleted(frame);
                }
            });
        }

        /**
         * Schedules the 10-second SSE event write timer outside {@code writeLock}.
         *
         * @param frame active frame
         * @param deadline target monotonic deadline
         * @param delayNanos positive or zero delay in nanoseconds
         * @return {@code true} if armed while still active
         */
        private boolean scheduleSseWriteTimerOutsideLock(QueuedFrame frame, long deadline, long delayNanos) {
            EngineTimer timer = engine.tryScheduleNanos(delayNanos, () -> onSseWriteTimeout(frame, deadline));
            if (timer == null) {
                failStream(TransportEndCause.INTERNAL_ERROR);
                return false;
            }
            boolean keep;
            synchronized (writeLock) {
                keep = (activeFrame == frame && !closed);
                if (keep) {
                    activeSendTimer = timer;
                }
            }
            if (!keep) {
                timer.cancel();
                return false;
            }
            return true;
        }

        /**
         * Handles completion of one flushed SSE event, releasing its byte charge and pumping the next queued event.
         *
         * @param frame flushed frame
         */
        private void onSseWriteCompleted(QueuedFrame frame) {
            QueuedFrame next = null;
            List<Runnable> listeners = List.of();
            CompletableFuture<Void> finishNow = null;
            synchronized (writeLock) {
                if (activeFrame != frame) {
                    return;
                }
                if (activeSendTimer != null) {
                    activeSendTimer.cancel();
                    activeSendTimer = null;
                }
                activeFrame = null;
                releaseFrameBytesLocked(frame.payload.length());
                if (paused && bufferedBytes <= TransportConstants.RESUME_WATERMARK_BYTES) {
                    paused = false;
                    listeners = drainListenersLocked();
                }
                if (!closed && !queue.isEmpty()) {
                    next = queue.pollFirst();
                    activeFrame = next;
                } else {
                    inFlight = false;
                    if (finishAfterDrain && !closed) {
                        closed = true;
                        finishNow = closeFinishFuture;
                    }
                }
            }
            frame.done.complete(null);
            notifyWritableListeners(listeners);
            if (next != null) {
                dispatchSseFrame(next);
            } else if (finishNow != null) {
                finishCleanly(finishNow);
            }
        }

        /**
         * Enforces the 10-second send deadline on an in-flight SSE event write, rescheduling outside {@code writeLock}
         * if fired early.
         *
         * @param frame in-flight frame
         * @param expectedDeadlineNanos target monotonic deadline
         */
        private void onSseWriteTimeout(QueuedFrame frame, long expectedDeadlineNanos) {
            long rescheduleRemaining = -1L;
            synchronized (writeLock) {
                if (activeFrame != frame) {
                    return;
                }
                activeSendTimer = null;
                long now = engine.nanoNow();
                if (now < expectedDeadlineNanos) {
                    rescheduleRemaining = expectedDeadlineNanos - now;
                }
            }
            if (rescheduleRemaining >= 0L) {
                scheduleSseWriteTimerOutsideLock(frame, expectedDeadlineNanos, rescheduleRemaining);
                return;
            }
            failStream(TransportEndCause.SEND_TIMEOUT);
        }

        /**
         * Aborts the SSE stream and terminates the logical connection on write failure or timeout.
         *
         * @param cause terminal transport cause
         */
        private void failStream(TransportEndCause cause) {
            abortNow();
            terminateConnection(cause, false, true);
        }

        /**
         * Cleanly completes the SSE exchange stage at EOF after draining any final frame.
         *
         * @param done close handoff stage to complete
         */
        private void finishCleanly(CompletableFuture<Void> done) {
            exchangeDone.complete(null);
            done.complete(null);
            synchronized (stateLock) {
                if (activeSse == this) {
                    activeSse = null;
                }
                transportClosed = true;
            }
            tryFinalizeSlot();
        }

        /**
         * Immediately aborts the SSE exchange, fails all pending writes, releases every byte charge once, and marks
         * transport closed.
         */
        private void abortNow() {
            List<QueuedFrame> failed = new ArrayList<>();
            List<Runnable> listeners;
            CompletableFuture<Void> finishNow;
            synchronized (writeLock) {
                if (closed && activeFrame == null && queue.isEmpty()) {
                    return;
                }
                closed = true;
                openingInFlight = false;
                if (activeSendTimer != null) {
                    activeSendTimer.cancel();
                    activeSendTimer = null;
                }
                if (activeFrame != null) {
                    failed.add(activeFrame);
                    releaseFrameBytesLocked(activeFrame.payload.length());
                    activeFrame = null;
                }
                while (!queue.isEmpty()) {
                    QueuedFrame q = queue.pollFirst();
                    failed.add(q);
                    releaseFrameBytesLocked(q.payload.length());
                }
                inFlight = false;
                paused = false;
                listeners = drainListenersLocked();
                finishNow = closeFinishFuture;
                closeFinishFuture = null;
            }
            HubFailure failure = engine.failureFactory().create(HubFailure.Code.DISCONNECTED, "SSE stream aborted.");
            for (QueuedFrame f : failed) {
                f.done.completeExceptionally(failure);
            }
            notifyWritableListeners(listeners);
            TransportConstants.safeAbort(exchange);
            exchangeDone.complete(null);
            if (finishNow != null) {
                finishNow.complete(null);
            }
            synchronized (stateLock) {
                if (activeSse == this) {
                    activeSse = null;
                }
                if (state == State.CLOSING) {
                    transportClosed = true;
                }
            }
            tryFinalizeSlot();
        }

        /**
         * Releases charged bytes under {@code writeLock}.
         *
         * @param len released byte length
         */
        private void releaseFrameBytesLocked(int len) {
            if (len > 0) {
                bufferedBytes -= len;
                engine.addQueuedOutboundBytes(-len);
            }
        }

        /**
         * Drains registered writability listeners under {@code writeLock}.
         *
         * @return snapshot list of listeners
         */
        private List<Runnable> drainListenersLocked() {
            if (writableListeners.isEmpty()) {
                return List.of();
            }
            List<Runnable> copy = new ArrayList<>(writableListeners);
            writableListeners.clear();
            return copy;
        }
    }

    // -------------------------------------------------------------------------
    // Long Polling bounded outbound queue
    // -------------------------------------------------------------------------

    /**
     * Bounded FIFO outbound queue for Long Polling that accepts complete frames without blocking on poll arrival,
     * wakes any waiting empty poll immediately, and accounts for both queued and in-flight bytes against the
     * 65,536/32,768 watermarks.
     */
    private final class LongPollOutput implements TransportOutput {

        private final long epoch;
        private final ArrayDeque<FramedPayload> queue = new ArrayDeque<>();
        private final List<Runnable> writableListeners = new ArrayList<>();

        private int queuedBytes = 0;
        private int inFlightBytes = 0;
        private boolean paused = false;
        private boolean closed = false;

        /**
         * Creates a Long Polling outbound queue for the given epoch.
         *
         * @param epoch physical epoch
         */
        private LongPollOutput(long epoch) {
            this.epoch = epoch;
        }

        /**
         * Enqueues a framed payload in order into the LP outbound queue, immediately waking an empty waiting poll if
         * attached.
         *
         * @param format wire transfer format
         * @param payload immutable framed payload
         * @return observation-only completion stage settling on enqueueing
         */
        @Override
        public CompletionStage<Void> send(Format format, FramedPayload payload) {
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(payload, "payload");
            PollAttempt pollToWake = null;
            byte[] batchToWrite = null;
            synchronized (stateLock) {
                if (closed || currentEpoch != epoch || state == State.CLOSING
                        || state == State.DRAINING_LP || state == State.REMOVED) {
                    return CompletableFuture.failedStage(
                            engine.failureFactory().create(HubFailure.Code.DISCONNECTED, "Long Polling output closed."));
                }
                int len = payload.length();
                if (len > 0) {
                    queue.addLast(payload);
                    queuedBytes += len;
                    engine.addQueuedOutboundBytes(len);
                    if (queuedBytes + inFlightBytes >= TransportConstants.PAUSE_WATERMARK_BYTES) {
                        paused = true;
                    }
                }
                if (!queue.isEmpty() && activePoll != null && !activePoll.claimedData && activePoll.claimOutcome()) {
                    cancelPollWaitTimerLocked(activePoll);
                    activePoll.claimedData = true;
                    pollToWake = activePoll;
                    batchToWrite = drainQueueForPollLocked();
                }
            }
            if (pollToWake != null && batchToWrite != null) {
                writeLongPollDataBatch(pollToWake, batchToWrite, false);
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Returns the sum of queued and currently in-flight LP outbound bytes.
         *
         * @return buffered bytes
         */
        @Override
        public int bufferedBytes() {
            synchronized (stateLock) {
                return queuedBytes + inFlightBytes;
            }
        }

        /**
         * Returns whether LP outbound backpressure is active.
         *
         * @return {@code true} if paused
         */
        @Override
        public boolean isPaused() {
            synchronized (stateLock) {
                return paused;
            }
        }

        /**
         * Registers a writability listener invoked outside locks once buffered bytes drop to or below 32,768.
         *
         * @param listener non-null callback
         */
        @Override
        public void onWritable(Runnable listener) {
            Objects.requireNonNull(listener, "listener");
            boolean runNow;
            synchronized (stateLock) {
                if (!paused || closed) {
                    runNow = true;
                } else {
                    writableListeners.add(listener);
                    runNow = false;
                }
            }
            if (runNow) {
                notifyWritableListeners(List.of(listener));
            }
        }

        /**
         * Drains all currently queued frames into one contiguous byte array for an active poll while transferring
         * their byte accounting from {@code queuedBytes} to {@code inFlightBytes} under {@code stateLock}.
         *
         * @return concatenated bytes, or {@code null} if the queue is empty
         */
        private byte[] drainQueueForPollLocked() {
            if (queue.isEmpty()) {
                return null;
            }
            byte[] batch = new byte[queuedBytes];
            int pos = 0;
            while (!queue.isEmpty()) {
                byte[] frameBytes = queue.pollFirst().toByteArray();
                System.arraycopy(frameBytes, 0, batch, pos, frameBytes.length);
                pos += frameBytes.length;
            }
            inFlightBytes += queuedBytes;
            queuedBytes = 0;
            return batch;
        }

        /**
         * Drains all queued unclaimed frames into one byte array for HTTP-11 final sealing without decrementing
         * {@code engine.queuedOutboundBytes} (ownership transfers to {@link #sealedDrainBytesCharged}).
         *
         * @return concatenated queued bytes (empty if queue is empty)
         */
        private byte[] drainQueueForSealLocked() {
            if (queue.isEmpty()) {
                return TransportConstants.EMPTY_BYTES;
            }
            byte[] batch = new byte[queuedBytes];
            int pos = 0;
            while (!queue.isEmpty()) {
                byte[] frameBytes = queue.pollFirst().toByteArray();
                System.arraycopy(frameBytes, 0, batch, pos, frameBytes.length);
                pos += frameBytes.length;
            }
            queuedBytes = 0;
            return batch;
        }

        /**
         * Releases {@code byteLen} in-flight bytes after an LP HTTP write completes or aborts and returns any
         * writability listeners to notify outside {@code stateLock}.
         *
         * @param byteLen number of completed in-flight bytes
         * @return list of listeners to notify outside locks
         */
        private List<Runnable> releaseInFlightBytes(int byteLen) {
            synchronized (stateLock) {
                int toRelease = Math.min(byteLen, inFlightBytes);
                if (toRelease > 0) {
                    inFlightBytes -= toRelease;
                    engine.addQueuedOutboundBytes(-toRelease);
                }
                if (paused && (queuedBytes + inFlightBytes) <= TransportConstants.RESUME_WATERMARK_BYTES) {
                    paused = false;
                    return drainListenersLocked();
                }
                return List.of();
            }
        }

        /**
         * Discards all queued unclaimed frames and releases their byte charge under {@code stateLock}.
         */
        private void discardQueuedFramesLocked() {
            if (queuedBytes > 0) {
                engine.addQueuedOutboundBytes(-queuedBytes);
                queuedBytes = 0;
            }
            queue.clear();
        }

        /**
         * Discards queued frames, closes the LP output, and returns drained writability listeners for invocation
         * outside {@code stateLock}.
         *
         * @return writability listeners to invoke outside locks
         */
        private List<Runnable> discardQueuedFramesAndCloseLocked() {
            discardQueuedFramesLocked();
            closed = true;
            paused = false;
            return drainListenersLocked();
        }

        /**
         * Closes the LP output under {@code stateLock} after sealing frames for HTTP-11 drain.
         */
        private void closeOutputLocked() {
            closed = true;
            paused = false;
            writableListeners.clear();
        }

        /**
         * Drains registered writability listeners under {@code stateLock}.
         *
         * @return snapshot list of listeners
         */
        private List<Runnable> drainListenersLocked() {
            if (writableListeners.isEmpty()) {
                return List.of();
            }
            List<Runnable> copy = new ArrayList<>(writableListeners);
            writableListeners.clear();
            return copy;
        }
    }

    // -------------------------------------------------------------------------
    // Small internal value holders
    // -------------------------------------------------------------------------

    /**
     * Tracks one queued outbound frame and its observation-only completion future.
     */
    private static final class QueuedFrame {
        private final Format format;
        private final FramedPayload payload;
        private final CompletableFuture<Void> done;

        /**
         * Creates a queued frame record.
         *
         * @param format wire format
         * @param payload immutable framed payload
         * @param done completion future
         */
        private QueuedFrame(Format format, FramedPayload payload, CompletableFuture<Void> done) {
            this.format = format;
            this.payload = payload;
            this.done = done;
        }
    }

    /**
     * Tracks one Long Polling GET exchange across wait, replacement, data write, and HTTP-11 drain phases.
     */
    private final class PollAttempt {
        private final Exchange exchange;
        private final long generation;
        private final boolean initialActivation;
        private final CompletableFuture<Void> exchangeDone = new CompletableFuture<>();
        private final AtomicBoolean writeFinished = new AtomicBoolean(false);
        private final AtomicBoolean disconnectWatched = new AtomicBoolean(false);
        private volatile long writeStartNanos;

        private boolean claimedData = false;
        private boolean outcomeClaimed = false;
        private EngineTimer waitTimer;
        private long waitDeadlineNanos = 0L;
        private EngineTimer sendTimer;
        private int inFlightBytes = 0;
        private boolean isFinalDrainWrite = false;

        /**
         * Creates a Long Polling attempt controller.
         *
         * @param exchange host LP GET exchange
         * @param generation monotonically increasing poll generation
         * @param initialActivation {@code true} for the initial empty 200 activation poll
         */
        private PollAttempt(Exchange exchange, long generation, boolean initialActivation) {
            this.exchange = exchange;
            this.generation = generation;
            this.initialActivation = initialActivation;
            this.writeStartNanos = engine.nanoNow();
        }

        /**
         * Atomically claims the terminal wait outcome (data claim, 90s timeout, 204 replacement, or peer abort) under
         * {@code stateLock}.
         *
         * @return {@code true} if this caller won outcome ownership
         */
        private boolean claimOutcome() {
            if (outcomeClaimed) {
                return false;
            }
            outcomeClaimed = true;
            return true;
        }

        /**
         * Marks this poll's in-flight write finished exactly once.
         *
         * @return {@code true} on first completion
         */
        private boolean finishWriteOnce() {
            return writeFinished.compareAndSet(false, true);
        }

        /**
         * Cancels this poll's 10-second write timer if armed.
         */
        private void cancelSendTimer() {
            EngineTimer t = sendTimer;
            if (t != null) {
                sendTimer = null;
                t.cancel();
            }
        }
    }

    /**
     * Tracks one HTTP POST body upload request queued or active under a connection's FIFO upload permit.
     */
    private static final class UploadAttempt {
        private final Exchange exchange;
        private final HubIdentity identity;
        private final CompletableFuture<Void> exchangeDone = new CompletableFuture<>();
        private final AtomicBoolean settled = new AtomicBoolean(false);
        private final AtomicBoolean disconnected = new AtomicBoolean(false);

        private boolean readerCounted = false;
        private long readDeadlineNanos = 0L;
        private EngineTimer readTimer;

        /**
         * Creates an upload attempt for {@code exchange}.
         *
         * @param exchange host POST exchange
         * @param identity verified caller identity
         */
        private UploadAttempt(Exchange exchange, HubIdentity identity) {
            this.exchange = exchange;
            this.identity = identity;
        }

        /**
         * Cancels the 10-second read timer and decrements the engine's active body reader count once.
         *
         * @param engine owning transport engine
         */
        private void cleanupTimerAndReaderCount(TransportEngine engine) {
            EngineTimer timer = readTimer;
            if (timer != null) {
                readTimer = null;
                timer.cancel();
            }
            if (readerCounted) {
                readerCounted = false;
                engine.decrementActiveBodyReaders();
            }
        }
    }

    /**
     * Stores a validated replacement identity awaiting WebSocket replacement {@code onOpen}.
     */
    private record PendingRefresh(long snapshotRevision, HubIdentity proposed) {}

    /** Categorized result of evaluating an implicit authentication refresh. */
    private enum ImplicitRefreshKind {
        APPLY,
        SKIP,
        PERMISSION_DENIED,
        EXPIRED,
        REMOVED
    }

    /** Wrapper carrying an {@link ImplicitRefreshKind} evaluation outcome. */
    private record ImplicitRefreshOutcome(ImplicitRefreshKind kind) {}
}
