package io.github.izuloom.korda.signalr.internal.runtime.session;

import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubClients;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubGroups;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.binding.BoundInvocation;
import io.github.izuloom.korda.signalr.internal.binding.BoundedUploadPublisher;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import io.github.izuloom.korda.signalr.internal.binding.MethodKind;
import io.github.izuloom.korda.signalr.internal.binding.TargetRegistration;
import io.github.izuloom.korda.signalr.internal.binding.UploadStreamFactory;
import io.github.izuloom.korda.signalr.internal.runtime.replay.ReplayPump;
import io.github.izuloom.korda.signalr.internal.runtime.replay.ReplayWindow;
import io.github.izuloom.korda.signalr.internal.runtime.routing.HubDirectory;
import io.github.izuloom.korda.signalr.internal.runtime.routing.ReverseCallParkToken;
import io.github.izuloom.korda.signalr.internal.runtime.routing.RoutedSession;
import io.github.izuloom.korda.signalr.internal.transport.SessionCallbacks;
import io.github.izuloom.korda.signalr.internal.transport.TerminalHandoff;
import io.github.izuloom.korda.signalr.internal.transport.TransportEndCause;
import io.github.izuloom.korda.signalr.internal.transport.TransportKind;
import io.github.izuloom.korda.signalr.internal.transport.TransportOutput;
import io.github.izuloom.korda.signalr.internal.transport.TransportSession;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.internal.wire.frame.HandshakeCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.spi.Format;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Per-connection SignalR Hub session implementing the five-state SR-RUN lifecycle, single-drainer serialized
 * event queue, bounded dispatch and streaming budgets, reverse RPC coordination, keep-alive and client
 * timeout policies, optional SR-ACK stateful reconnect integration, and deterministic terminal cleanup.
 */
public final class HubSession implements TransportSession, RoutedSession {

    /** Maximum events drained per actor turn before yielding to the scheduler. */
    static final int MAX_EVENTS_PER_DRAIN_TURN = 64;

    /** Maximum ordinary invocations queued in start-order FIFO beyond active parallelism. */
    public static final int MAX_QUEUED_ORDINARY_CALLS = 64;

    /** Maximum ordinary invocations parked awaiting reverse client results. */
    public static final int MAX_PARKED_ORDINARY_CALLS = 64;

    /** Maximum concurrent calls using server streaming output or client uploads. */
    public static final int MAX_ACTIVE_STREAMING_CALLS = 32;

    /** Maximum distinct active client upload stream IDs across all calls on one session. */
    public static final int MAX_ACTIVE_UPLOAD_STREAMS = 32;

    /** Maximum total inbound framed bytes retained for waiting calls and buffered uploads (8 MiB). */
    public static final int MAX_INBOUND_RETAINED_BYTES = 8 * 1024 * 1024;

    /** Maximum pending reverse requests at a target session including decodes in progress. */
    public static final int MAX_PENDING_REVERSE_CALLS = 64;

    /** Maximum combined pending, in-flight, and stream-reserved outbound ordinary frames. */
    public static final int MAX_OUTBOUND_ORDINARY_FRAMES = 64;

    /** Maximum combined pending, in-flight, and stream-reserved outbound ordinary bytes (1 MiB). */
    public static final int MAX_OUTBOUND_ORDINARY_BYTES = 1024 * 1024;

    /** Maximum bytes per single complete outbound frame including framing (64 KiB). */
    public static final int MAX_OUTBOUND_FRAME_BYTES = WireEncoder.MAX_OUTBOUND_FRAMED_BYTES;

    /** Monotonic timeout for each lifecycle callback and terminal cancellation phase (15 seconds). */
    static final long LIFECYCLE_TIMEOUT_NANOS = 15_000_000_000L;

    /** Monotonic no-progress deadline for a paused undecided upload frame (5 seconds). */
    static final long UPLOAD_PAUSE_TIMEOUT_NANOS = 5_000_000_000L;

    /** Periodic Ack evaluation interval for enabled stateful reconnect sessions (1 second). */
    static final long ACK_TICK_INTERVAL_NANOS = ReplayWindow.ACK_TICK_NANOS;

    private static final ByteBuffer EMPTY_READ_ONLY_BUFFER = ByteBuffer.allocate(0).asReadOnlyBuffer();
    private static final FramedPayload HANDSHAKE_SUCCESS_PAYLOAD =
            ((WireEncodeResult.Encoded) WireEncoder.handshake(Optional.empty())).payload();

    /** Lifecycle entry arbitration phase for {@code HubLifecycle.connected}. */
    private enum CallbackPhase {
        /** Scheduled or pending, not yet entered. */
        NOT_ENTERED,
        /** Application callback entered; must be paired with exactly one {@code disconnected}. */
        ENTERED,
        /** Retired before entry; {@code connected} and {@code disconnected} must not run. */
        RETIRED
    }

    /** Caller-side ordinary-slot park state for an active ordinary invocation. */
    private enum ParkState {
        /** Holding its ordinary active permit with no pending reverse call park. */
        NOT_PARKED,
        /** Holding a provisional park reservation while one or more cross-connection reverse calls admit. */
        RESERVED,
        /** Parked in the 64-slot parked pool after releasing its ordinary active permit once. */
        PARKED
    }

    /** Internal lifecycle state of one inbound client invocation. */
    private enum InvocationPhase {
        /** Waiting in the start-order ordinary FIFO queue. */
        QUEUED,
        /** Authorizing and binding arguments on an application worker. */
        BINDING,
        /** Executing handler or streaming items. */
        RUNNING,
        /** Terminal outcome claimed; resources released. */
        DONE
    }

    /** Buffered raw ingress chunk tagged with its physical transport epoch. */
    private record IngressChunk(long epoch, byte[] bytes, int offset) {}

    /** Single undecided inbound frame held while initialization or upload backpressure pauses intake. */
    private record UndecidedFrame(WireMessage message, int frameBytes, String waitingUploadId) {}

    /** Outbound ordinary queue entry carrying an immutable framed payload and settlement stage. */
    private static final class OutboundEntry {
        private final FramedPayload payload;
        private final boolean trackable;
        private final CompletableFuture<Void> completion;
        private final Runnable onWriteFailed;
        private boolean numberedInReplay;

        /**
         * Creates an outbound ordinary queue entry.
         *
         * @param payload immutable framed wire bytes
         * @param trackable whether this frame is counted in SR-ACK (types 1..5)
         * @param completion optional completion future settled upon transport/replay acceptance
         * @param onWriteFailed optional hook invoked on non-recoverable write failure
         */
        private OutboundEntry(
                FramedPayload payload,
                boolean trackable,
                CompletableFuture<Void> completion,
                Runnable onWriteFailed) {
            this.payload = payload;
            this.trackable = trackable;
            this.completion = completion;
            this.onWriteFailed = onWriteFailed;
        }
    }

    /** Per-invocation ownership record coordinating dispatch, uploads, streaming, parking, and terminal race. */
    private final class InvocationOwner {
        private final long ownerId;
        private final Optional<String> wireInvocationId;
        private final TargetRegistration registration;
        private final boolean streamRequest;
        private final boolean streamingLane;
        private final Map<String, String> headers;
        private final List<WireValue> rawArguments;
        private final List<String> streamIds;
        private final int retainedFrameBytes;
        private final CancellationSource cancellationSource = new CancellationSource();
        private final List<UploadChannel> uploadChannels = new ArrayList<>();

        private InvocationPhase phase;
        private ParkState parkState = ParkState.NOT_PARKED;
        private int pendingParkRefs;
        private boolean cancelled;
        private boolean terminalClaimed;
        private boolean holdsStreamCredit;
        private boolean awaitingStreamCredit;
        private ServerStreamSubscriber<?> streamSubscriber;

        /**
         * Creates a new invocation owner record.
         *
         * @param ownerId unique positive monotonic owner number
         * @param wireInvocationId optional wire invocation ID
         * @param registration resolved target registration
         * @param streamRequest {@code true} for type 4 {@code StreamInvocation}
         * @param streamingLane {@code true} if charged to the 32-call streaming lane
         * @param headers immutable wire headers
         * @param rawArguments immutable raw wire arguments
         * @param streamIds immutable upload stream IDs
         * @param retainedFrameBytes framed byte length charged while queued
         * @param initialPhase initial phase ({@code QUEUED} or {@code BINDING})
         */
        private InvocationOwner(
                long ownerId,
                Optional<String> wireInvocationId,
                TargetRegistration registration,
                boolean streamRequest,
                boolean streamingLane,
                Map<String, String> headers,
                List<WireValue> rawArguments,
                List<String> streamIds,
                int retainedFrameBytes,
                InvocationPhase initialPhase) {
            this.ownerId = ownerId;
            this.wireInvocationId = wireInvocationId;
            this.registration = registration;
            this.streamRequest = streamRequest;
            this.streamingLane = streamingLane;
            this.headers = headers;
            this.rawArguments = rawArguments;
            this.streamIds = streamIds;
            this.retainedFrameBytes = retainedFrameBytes;
            this.phase = initialPhase;
        }
    }

    /** Per-pending-reverse-call waiter record owned by the target session. */
    private static final class PendingReverseCall<R> {
        private final String serverInvocationId;
        private final HubCodec<R> resultCodec;
        private final CompletableFuture<R> resultFuture = new CompletableFuture<>();
        private final long deadlineNanos;
        private TrackedTimer timeoutTimer;
        private CancellationToken.Registration cancelRegistration;
        private boolean wireMapped = true;
        private boolean settled;

        /**
         * Creates a pending reverse-call waiter.
         *
         * @param serverInvocationId server-generated ID ({@code "s1"}, ...)
         * @param resultCodec typed result decoder
         * @param deadlineNanos monotonic deadline timestamp in nanoseconds
         */
        private PendingReverseCall(String serverInvocationId, HubCodec<R> resultCodec, long deadlineNanos) {
            this.serverInvocationId = serverInvocationId;
            this.resultCodec = resultCodec;
            this.deadlineNanos = deadlineNanos;
        }
    }

    /** Terminal closure decision locked in atomically by the first terminal contender. */
    private record TerminalDecision(
            boolean orderly,
            Optional<HubFailure> disconnectReason,
            TerminalHandoff handoff,
            boolean teardownFailure,
            boolean deferredAllowReconnect,
            boolean deferredAllowFinalPollDrain) {

        /**
         * Creates a terminal decision with an already-materialized {@link TerminalHandoff}.
         *
         * @param orderly whether closure is orderly
         * @param disconnectReason optional sanitized disconnect failure
         * @param handoff concrete transport terminal handoff directive
         * @param teardownFailure whether closure was triggered by a teardown/scheduling failure
         */
        private TerminalDecision(
                boolean orderly,
                Optional<HubFailure> disconnectReason,
                TerminalHandoff handoff,
                boolean teardownFailure) {
            this(orderly, disconnectReason, handoff, teardownFailure, false, false);
        }
    }

    /** Wrapper tracking one scheduled timer handle so active timer counts always reconcile cleanly. */
    private final class TrackedTimer {
        private final AtomicBoolean released = new AtomicBoolean(false);
        private volatile ScheduledFuture<?> future;

        /** Creates a timer tracker and increments the active timer counter. */
        private TrackedTimer() {
            activeTimers.incrementAndGet();
        }

        /**
         * Stores the scheduled future returned by the scheduler, cancelling immediately if already released.
         *
         * @param scheduledFuture scheduled handle
         */
        private void attach(ScheduledFuture<?> scheduledFuture) {
            this.future = scheduledFuture;
            if (released.get() && scheduledFuture != null) {
                scheduledFuture.cancel(false);
            }
        }

        /**
         * Marks the timer as fired once, decrementing the active timer counter.
         *
         * @return {@code true} if this call claimed firing, {@code false} if already cancelled or fired
         */
        private boolean markFired() {
            if (released.compareAndSet(false, true)) {
                activeTimers.decrementAndGet();
                return true;
            }
            return false;
        }

        /**
         * Cancels the timer idempotently and decrements the active timer counter at most once.
         */
        private void cancel() {
            if (released.compareAndSet(false, true)) {
                activeTimers.decrementAndGet();
                ScheduledFuture<?> f = future;
                if (f != null) {
                    f.cancel(false);
                }
            }
        }
    }

    private final EndpointDescriptor endpoint;
    private final HubDirectory directory;
    private final ServerOptions options;
    private final String connectionId;
    private final Optional<String> routingUserId;
    private final TransportKind transportKind;
    private final boolean statefulReconnectNegotiated;
    private final SessionCallbacks callbacks;
    private final BodyCodec jsonCodec;
    private final BodyCodec messagePackCodec;
    private final Executor applicationExecutor;
    private final ScheduledExecutorService scheduler;
    private final FailureFactory failureFactory;
    private final LongSupplier nanoClock;
    private final Runnable onFinalClosed;

    private final CancellationSource abortedSource = new CancellationSource();
    private final CompletableFuture<Void> teardownFuture = new CompletableFuture<>();
    private final AtomicInteger activeTimers = new AtomicInteger(0);
    private final AtomicReference<CallbackPhase> connectedPhase = new AtomicReference<>(CallbackPhase.NOT_ENTERED);
    private final AtomicBoolean teardownFailureRecorded = new AtomicBoolean(false);

    // Volatile snapshots readable safely from any thread outside the actor lock.
    private volatile SessionLifecycleState visibleState = SessionLifecycleState.HANDSHAKING;
    private volatile HubIdentity currentIdentity;
    private volatile HubProtocol negotiatedProtocol;
    private volatile boolean viewRetired;
    private volatile SessionReplayAdapter visibleReplayAdapter;
    private volatile int snapActiveOrdinary;
    private volatile int snapQueuedOrdinary;
    private volatile int snapParkedOrdinary;
    private volatile int snapActiveStreaming;
    private volatile int snapActiveUploads;
    private volatile int snapPendingReverse;
    private volatile int snapOutboundFrames;
    private volatile int snapOutboundBytes;
    private volatile int snapRetainedInboundBytes;

    // Actor queue, epoch gate, and coalesced wakeups protected strictly by actorLock.
    private final Object actorLock = new Object();
    private boolean draining;
    private long acceptedEpoch;
    private boolean epochDetachedGate;
    private final ArrayDeque<Runnable> actorQueue = new ArrayDeque<>();
    private final ArrayDeque<IngressChunk> ingressChunks = new ArrayDeque<>();
    private int ingressQueuedBytes;
    private boolean ingressWakeup;
    private boolean outboundWakeup;
    private boolean keepAliveWakeup;
    private boolean ackTickWakeup;
    private boolean terminalPending;
    private TerminalDecision pendingTerminalDecision;

    // Actor-confined state (accessed ONLY by the single active drainer!).
    private SessionLifecycleState state = SessionLifecycleState.HANDSHAKING;
    private long currentEpoch;
    private TransportOutput currentWriter;
    private boolean detached;
    private long currentIdentityRevision = 1L;
    private long nextOwnerId;

    private WireDecoder wireDecoder;
    private volatile BodyCodec activeBodyCodec;
    private Format activeTransferFormat;
    private volatile boolean handshakeCompleted;
    private long handshakeStartNanos;
    private int currentFrameBytes;
    private boolean ingressPaused;
    private UndecidedFrame undecidedFrame;

    private SessionReplayAdapter replayAdapter;
    private boolean statefulActiveOnHandshake;
    private TrackedTimer handshakeTimer;
    private TrackedTimer connectedTimer;
    private TrackedTimer keepAliveTimer;
    private TrackedTimer clientTimeoutTimer;
    private TrackedTimer uploadPauseTimer;
    private TrackedTimer ackTickTimer;

    private long lastOutputNanos;
    private boolean clientTimeoutArmed;
    private long clientTimeoutDeadlineNanos;
    private long clientTimeoutGen;
    private long uploadPauseGen;

    private boolean connectedFinished;
    private boolean connectedEnteredFlag;
    private final CompletableFuture<Void> connectedSettled = new CompletableFuture<>();
    private long connectedDeadlineNanos;

    // Dispatch and streaming state (actor-confined).
    private int activeOrdinaryCalls;
    private int parkedOrdinaryCalls;
    private int reservedParkSlots;
    private int activeStreamingCalls;
    private int retainedInboundBytes;
    private final ArrayDeque<InvocationOwner> ordinaryQueue = new ArrayDeque<>();
    private final Map<Long, InvocationOwner> liveOwners = new HashMap<>();
    private final Map<String, InvocationOwner> activeByWireId = new HashMap<>();
    private final Map<String, UploadChannel> activeUploads = new HashMap<>();
    private final Map<String, PendingReverseCall<?>> pendingReverseCalls = new HashMap<>();
    private int pendingReverseSlotCount;

    // Outbound state (actor-confined).
    private final ArrayDeque<OutboundEntry> outboundOrdinaryQueue = new ArrayDeque<>();
    private final ArrayDeque<InvocationOwner> streamCreditWaiters = new ArrayDeque<>();
    private int queuedOrdinaryFrames;
    private int queuedOrdinaryBytes;
    private int reservedOutboundFrames;
    private int reservedOutboundBytes;
    private boolean outboundWriteInFlight;
    private boolean writableListenerRegistered;
    private boolean pingPending;

    private final HubConnection connectingConnectionView;
    private final HubConnection activeConnectionView;
    private final HubConnection retiredConnectionView;
    private final UploadChannel.Listener uploadListener;
    private final ServerStreamSubscriber.Sink streamSink;

    /**
     * Constructs and activates a new logical {@link HubSession} starting in {@link SessionLifecycleState#HANDSHAKING}
     * with its monotonic handshake timeout armed.
     *
     * @param endpoint immutable registered endpoint descriptor
     * @param directory endpoint-local routing directory
     * @param options validated server options
     * @param initialIdentity host-verified initial caller identity
     * @param connectionId server-generated public connection identifier
     * @param initialEpoch initial physical transport epoch
     * @param transportKind permanently bound transport kind
     * @param statefulReconnectNegotiated whether negotiation permitted stateful reconnect
     * @param initialWriter initial outbound transport writer
     * @param callbacks transport callbacks owned by the transport engine
     * @param jsonCodec JSON Hub body codec
     * @param messagePackCodec MessagePack Hub body codec
     * @param applicationExecutor borrowed application executor
     * @param scheduler borrowed scheduler distinct from {@code applicationExecutor}
     * @param failureFactory root-owned hub failure factory
     * @param nanoClock monotonic nanosecond clock
     * @param onFinalClosed optional server-level cleanup hook invoked once when the session reaches {@code CLOSED}
     */
    public HubSession(
            EndpointDescriptor endpoint,
            HubDirectory directory,
            ServerOptions options,
            HubIdentity initialIdentity,
            String connectionId,
            long initialEpoch,
            TransportKind transportKind,
            boolean statefulReconnectNegotiated,
            TransportOutput initialWriter,
            SessionCallbacks callbacks,
            BodyCodec jsonCodec,
            BodyCodec messagePackCodec,
            Executor applicationExecutor,
            ScheduledExecutorService scheduler,
            FailureFactory failureFactory,
            LongSupplier nanoClock,
            Runnable onFinalClosed) {
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.directory = Objects.requireNonNull(directory, "directory");
        this.options = Objects.requireNonNull(options, "options");
        this.currentIdentity = Objects.requireNonNull(initialIdentity, "initialIdentity");
        this.connectionId = Objects.requireNonNull(connectionId, "connectionId");
        this.routingUserId = initialIdentity.authenticated() ? initialIdentity.userId() : Optional.empty();
        this.currentEpoch = initialEpoch;
        this.acceptedEpoch = initialEpoch;
        this.transportKind = Objects.requireNonNull(transportKind, "transportKind");
        this.statefulReconnectNegotiated = statefulReconnectNegotiated;
        this.currentWriter = Objects.requireNonNull(initialWriter, "initialWriter");
        this.callbacks = Objects.requireNonNull(callbacks, "callbacks");
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec");
        this.messagePackCodec = Objects.requireNonNull(messagePackCodec, "messagePackCodec");
        this.applicationExecutor = Objects.requireNonNull(applicationExecutor, "applicationExecutor");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.failureFactory = Objects.requireNonNull(failureFactory, "failureFactory");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.onFinalClosed = onFinalClosed;

        this.handshakeStartNanos = nanoClock.getAsLong();
        this.lastOutputNanos = this.handshakeStartNanos;
        long handshakeTimeoutNanos = options.handshakeTimeout().toNanos();
        this.wireDecoder = new WireDecoder(
                EnumSet.allOf(HubProtocol.class),
                transportKind.supportedFormats(),
                options.maximumReceiveMessageBytes(),
                handshakeTimeoutNanos,
                nanoClock);

        HubGroups scopedGroups = directory.scopedGroups(() -> viewRetired);
        HubClients connectingClients = directory.scopedClients(() -> viewRetired, () -> false, null);
        HubClients activeClients = directory.scopedClients(() -> viewRetired, () -> true, null);
        HubClients retiredClients = directory.scopedClients(() -> true, () -> false, null);
        HubGroups retiredGroups = directory.scopedGroups(() -> true);

        this.connectingConnectionView = new SessionConnectionView(connectingClients, scopedGroups);
        this.activeConnectionView = new SessionConnectionView(activeClients, scopedGroups);
        this.retiredConnectionView = new SessionConnectionView(retiredClients, retiredGroups);

        this.uploadListener = new UploadChannel.Listener() {
            /** Posts upload credit restoration onto the session actor. */
            @Override
            public void onUploadCreditFreed(UploadChannel channel, int freedBytes) {
                enqueueEvent(() -> handleUploadCreditFreed(channel, freedBytes));
            }

            /** Posts upload subscriber failure onto the session actor. */
            @Override
            public void onUploadSubscriberFailure(UploadChannel channel) {
                enqueueEvent(() -> handleUploadSubscriberFailure(channel));
            }

            /** Posts upload disposal onto the session actor. */
            @Override
            public void onUploadDisposed(UploadChannel channel, int releasedBytes) {
                enqueueEvent(() -> handleUploadDisposed(channel, releasedBytes));
            }

            /** Posts upload executor rejection onto the session actor. */
            @Override
            public void onUploadExecutorRejected(UploadChannel channel) {
                enqueueEvent(() -> handleUploadExecutorRejected(channel));
            }
        };

        this.streamSink = new ServerStreamSubscriber.Sink() {
            /** Requests outbound credit for the next server stream element. */
            @Override
            public void requestStreamCredit(long ownerId) {
                enqueueEvent(() -> handleRequestStreamCredit(ownerId));
            }

            /** Submits one encoded outbound stream item in strict emission order. */
            @Override
            public void submitStreamItem(long ownerId, FramedPayload payload, Runnable onAdmitted) {
                enqueueEvent(() -> handleSubmitStreamItem(ownerId, payload, onAdmitted));
            }

            /** Signals normal server stream completion behind submitted items. */
            @Override
            public void completeStream(long ownerId) {
                enqueueEvent(() -> handleStreamComplete(ownerId));
            }

            /** Signals server stream error behind submitted items. */
            @Override
            public void failStream(long ownerId, String wireError) {
                enqueueEvent(() -> handleStreamError(ownerId, wireError));
            }
        };

        armHandshakeTimer(handshakeTimeoutNanos);
    }

    /**
     * Returns the immutable logical connection identifier for this session.
     *
     * @return logical connection identifier
     */
    @Override
    public String connectionId() {
        return connectionId;
    }

    /**
     * Returns the immutable routing user identifier captured at connection creation.
     *
     * @return fixed optional routing user ID
     */
    @Override
    public Optional<String> routingUserId() {
        return routingUserId;
    }

    /**
     * Returns the negotiated Hub protocol once handshake completes.
     *
     * @return negotiated {@link HubProtocol}
     */
    @Override
    public HubProtocol protocol() {
        HubProtocol proto = negotiatedProtocol;
        if (proto == null) {
            throw new IllegalStateException("Protocol not yet negotiated");
        }
        return proto;
    }

    /**
     * Returns the shared teardown stage settling once this session reaches {@link SessionLifecycleState#CLOSED}.
     *
     * @return observation-only teardown completion stage
     */
    public CompletionStage<Void> teardownStage() {
        return teardownFuture.minimalCompletionStage();
    }

    /**
     * Returns a point-in-time test-observable snapshot of this session's resource balances.
     *
     * @return immutable resource snapshot
     */
    public SessionSnapshot snapshot() {
        SessionReplayAdapter ra = visibleReplayAdapter;
        return new SessionSnapshot(
                visibleState,
                snapActiveOrdinary,
                snapQueuedOrdinary,
                snapParkedOrdinary,
                snapActiveStreaming,
                snapActiveUploads,
                snapPendingReverse,
                snapOutboundFrames,
                snapOutboundBytes,
                snapRetainedInboundBytes,
                activeTimers.get(),
                ra != null,
                ra == null ? 0 : ra.pendingEntries(),
                ra == null ? 0L : ra.bufferedBytes());
    }

    /**
     * Publishes current actor-confined counters to volatile snapshot fields at the end of each actor event
     * so concurrent {@link #snapshot()} calls are lock-free and race-free.
     */
    private void publishSnapshotCounters() {
        snapActiveOrdinary = activeOrdinaryCalls;
        snapQueuedOrdinary = ordinaryQueue.size();
        snapParkedOrdinary = parkedOrdinaryCalls;
        snapActiveStreaming = activeStreamingCalls;
        snapActiveUploads = activeUploads.size();
        snapPendingReverse = pendingReverseSlotCount;
        snapOutboundFrames = queuedOrdinaryFrames + reservedOutboundFrames;
        snapOutboundBytes = queuedOrdinaryBytes + reservedOutboundBytes;
        snapRetainedInboundBytes = retainedInboundBytes;
        visibleReplayAdapter = replayAdapter;
    }

    // -------------------------------------------------------------------------
    // TransportSession implementation
    // -------------------------------------------------------------------------

    /**
     * Accepts ordered inbound wire bytes on {@code epoch} without mutating {@code bytes}, copying
     * remaining octets into a bounded owned buffer before returning.
     *
     * @param epoch physical transport epoch owning these bytes
     * @param bytes caller-owned read-only buffer containing inbound wire bytes
     */
    @Override
    public void receive(long epoch, ByteBuffer bytes) {
        Objects.requireNonNull(bytes, "bytes");
        ByteBuffer dup = bytes.asReadOnlyBuffer();
        int remaining = dup.remaining();
        if (remaining == 0) {
            return;
        }
        byte[] copy = new byte[remaining];
        dup.get(copy);

        boolean overflow = false;
        boolean needSchedule = false;
        synchronized (actorLock) {
            if (visibleState == SessionLifecycleState.CLOSING || visibleState == SessionLifecycleState.CLOSED) {
                return;
            }
            if (epoch != acceptedEpoch || epochDetachedGate) {
                return;
            }
            int ingressCap = Math.max(options.maximumReceiveMessageBytes(), MAX_INBOUND_RETAINED_BYTES);
            if ((long) ingressQueuedBytes + copy.length > ingressCap) {
                overflow = true;
            } else {
                ingressChunks.addLast(new IngressChunk(epoch, copy, 0));
                ingressQueuedBytes += copy.length;
                ingressWakeup = true;
                if (!draining) {
                    draining = true;
                    needSchedule = true;
                }
            }
        }
        if (overflow) {
            triggerDeferredErrorClose(
                    failureFactory.create(HubFailure.Code.OVERLOADED, "Inbound byte queue overflow."),
                    false,
                    true);
            return;
        }
        if (needSchedule) {
            scheduleDrain();
        }
    }

    /**
     * Serializes a validated replacement identity update on {@code epoch}, ignoring stale proposals.
     *
     * @param epoch current physical transport epoch
     * @param identity validated immutable replacement identity
     * @return observation-only stage completing once the identity update is serialized
     */
    @Override
    public CompletionStage<Void> refresh(long epoch, HubIdentity identity) {
        Objects.requireNonNull(identity, "identity");
        CompletableFuture<Void> done = new CompletableFuture<>();
        boolean accepted = enqueueEvent(() -> {
            if (state != SessionLifecycleState.CLOSING
                    && state != SessionLifecycleState.CLOSED
                    && epoch == currentEpoch) {
                currentIdentity = identity;
                currentIdentityRevision++;
            }
            done.complete(null);
        });
        if (!accepted) {
            done.complete(null);
        }
        return done.minimalCompletionStage();
    }

    /**
     * Detaches the active physical WebSocket epoch for stateful reconnect while retaining the logical
     * session, invocations, uploads, groups, and reverse waiters.
     *
     * @param epoch detached physical transport epoch
     */
    @Override
    public void detach(long epoch) {
        synchronized (actorLock) {
            if (visibleState == SessionLifecycleState.CLOSING || visibleState == SessionLifecycleState.CLOSED) {
                return;
            }
            if (epoch == acceptedEpoch) {
                epochDetachedGate = true;
            }
        }
        enqueueEvent(() -> handleDetach(epoch));
    }

    /**
     * Reattaches this logical session to a replacement WebSocket epoch and starts concurrent outbound
     * replay and inbound {@code Sequence} handling.
     *
     * @param newEpoch newly installed monotonic physical epoch
     * @param writer replacement outbound writer
     * @return observation-only stage completing once outbound replay finishes or failing terminally
     */
    @Override
    public CompletionStage<Void> resume(long newEpoch, TransportOutput writer) {
        Objects.requireNonNull(writer, "writer");
        CompletableFuture<Void> stage = new CompletableFuture<>();
        boolean needSchedule = false;
        synchronized (actorLock) {
            if (visibleState == SessionLifecycleState.CLOSING || visibleState == SessionLifecycleState.CLOSED) {
                stage.completeExceptionally(
                        failureFactory.create(HubFailure.Code.DISCONNECTED, "Session is closed."));
                return stage.minimalCompletionStage();
            }
            if (newEpoch > acceptedEpoch) {
                acceptedEpoch = newEpoch;
                epochDetachedGate = false;
            }
            actorQueue.addLast(() -> handleResume(newEpoch, writer, stage));
            if (!draining) {
                draining = true;
                needSchedule = true;
            }
        }
        if (needSchedule) {
            scheduleDrain();
        }
        return stage.minimalCompletionStage();
    }

    /**
     * Atomically claims terminal session closure for {@code cause} and returns the shared teardown stage.
     *
     * @param cause non-null terminal transport cause
     * @return observation-only stage settling once terminal cleanup completes
     */
    @Override
    public CompletionStage<Void> end(TransportEndCause cause) {
        Objects.requireNonNull(cause, "cause");
        boolean accepted = enqueueEvent(() -> handleTransportEnd(cause));
        if (!accepted) {
            return teardownFuture.minimalCompletionStage();
        }
        return teardownFuture.minimalCompletionStage();
    }

    // -------------------------------------------------------------------------
    // RoutedSession implementation
    // -------------------------------------------------------------------------

    /**
     * Enqueues a pre-encoded immutable broadcast invocation onto this session's independent outbound queue.
     *
     * @param payload immutable framed invocation payload
     * @return observation-only stage settling once accepted by transport or bounded detached replay
     */
    @Override
    public CompletionStage<Void> enqueueBroadcast(FramedPayload payload) {
        Objects.requireNonNull(payload, "payload");
        CompletableFuture<Void> future = new CompletableFuture<>();
        boolean accepted = enqueueEvent(() -> handleEnqueueBroadcast(payload, future));
        if (!accepted) {
            future.completeExceptionally(
                    failureFactory.create(HubFailure.Code.DISCONNECTED, "Session is disconnected."));
        }
        return future.minimalCompletionStage();
    }

    /**
     * Admits a single-client reverse invocation on this target session, allocating an endpoint-unique
     * server ID, registering waiter, deadline, and cancellation listener before outbound write handoff,
     * and invoking {@code parkToken} outside locks.
     *
     * @param <R> expected decoded result type
     * @param target client method name
     * @param arguments immutable argument snapshot
     * @param resultCodec typed result decoder
     * @param timeoutMillis integral millisecond deadline
     * @param cancellation cooperative cancellation token
     * @param parkToken caller-side park reservation callback token
     * @return observation-only completion stage settling with the decoded client result
     */
    @Override
    public <R> CompletionStage<R> invokeClientResult(
            String target,
            List<HubValue> arguments,
            HubCodec<R> resultCodec,
            long timeoutMillis,
            CancellationToken cancellation,
            ReverseCallParkToken parkToken) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(arguments, "arguments");
        Objects.requireNonNull(resultCodec, "resultCodec");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(parkToken, "parkToken");

        long deadlineNanos = nanoClock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        CompletableFuture<R> resultFuture = new CompletableFuture<>();
        boolean accepted = enqueueEvent(() -> handleAdmitReverseCall(
                target, arguments, resultCodec, deadlineNanos, cancellation, parkToken, resultFuture));
        if (!accepted) {
            parkToken.onRejected();
            resultFuture.completeExceptionally(
                    failureFactory.create(HubFailure.Code.DISCONNECTED, "Session is disconnected."));
        }
        return resultFuture.minimalCompletionStage();
    }

    // -------------------------------------------------------------------------
    // Actor scheduling and drain loop
    // -------------------------------------------------------------------------

    /**
     * Enqueues a state transition runnable onto the per-session actor queue, discarding events after
     * terminal closure.
     *
     * @param event state transition to run on the single actor drainer
     * @return {@code true} if enqueued, {@code false} if already closed
     */
    private boolean enqueueEvent(Runnable event) {
        boolean needSchedule = false;
        synchronized (actorLock) {
            if (visibleState == SessionLifecycleState.CLOSED) {
                return false;
            }
            actorQueue.addLast(event);
            if (!draining) {
                draining = true;
                needSchedule = true;
            }
        }
        if (needSchedule) {
            scheduleDrain();
        }
        return true;
    }

    /**
     * Sets the coalesced outbound wakeup flag and elects a drainer if idle.
     */
    private void enqueueOutboundWakeup() {
        boolean needSchedule = false;
        synchronized (actorLock) {
            if (visibleState == SessionLifecycleState.CLOSED) {
                return;
            }
            outboundWakeup = true;
            if (!draining) {
                draining = true;
                needSchedule = true;
            }
        }
        if (needSchedule) {
            scheduleDrain();
        }
    }

    /**
     * Sets the coalesced keep-alive wakeup flag and elects a drainer if idle.
     */
    private void enqueueKeepAliveWakeup() {
        boolean needSchedule = false;
        synchronized (actorLock) {
            if (visibleState == SessionLifecycleState.CLOSING || visibleState == SessionLifecycleState.CLOSED) {
                return;
            }
            keepAliveWakeup = true;
            if (!draining) {
                draining = true;
                needSchedule = true;
            }
        }
        if (needSchedule) {
            scheduleDrain();
        }
    }

    /**
     * Sets the coalesced 1-second Ack tick wakeup flag and elects a drainer if idle.
     */
    private void enqueueAckTickWakeup() {
        boolean needSchedule = false;
        synchronized (actorLock) {
            if (visibleState == SessionLifecycleState.CLOSING || visibleState == SessionLifecycleState.CLOSED) {
                return;
            }
            ackTickWakeup = true;
            if (!draining) {
                draining = true;
                needSchedule = true;
            }
        }
        if (needSchedule) {
            scheduleDrain();
        }
    }

    /**
     * Claims the independent terminal latch with a deferred error-close handoff constructed on the actor
     * thread so cross-thread callers never inspect actor-confined codec or handshake state.
     *
     * @param disconnectReason sanitized failure passed to {@code disconnected}
     * @param allowReconnect advisory reconnect hint if a Hub Close frame is emitted
     * @param allowFinalPollDrain whether Long Polling may retain the final sealed batch
     */
    private void triggerDeferredErrorClose(
            HubFailure disconnectReason, boolean allowReconnect, boolean allowFinalPollDrain) {
        boolean needSchedule = false;
        synchronized (actorLock) {
            if (visibleState == SessionLifecycleState.CLOSED || pendingTerminalDecision != null) {
                return;
            }
            pendingTerminalDecision = new TerminalDecision(
                    false, Optional.of(disconnectReason), null, false, allowReconnect, allowFinalPollDrain);
            terminalPending = true;
            if (!draining) {
                draining = true;
                needSchedule = true;
            }
        }
        if (needSchedule) {
            scheduleDrain();
        }
    }

    /**
     * Claims the independent terminal latch so terminal cleanup always runs even under queue saturation.
     *
     * @param orderly whether closure is orderly
     * @param disconnectReason optional sanitized failure passed to {@code disconnected}
     * @param handoff transport terminal handoff directive
     */
    private void triggerTerminal(
            boolean orderly, Optional<HubFailure> disconnectReason, TerminalHandoff handoff) {
        triggerTerminal(orderly, disconnectReason, handoff, false);
    }

    /**
     * Claims the independent terminal latch with an optional teardown-failure marker.
     *
     * @param orderly whether closure is orderly
     * @param disconnectReason optional sanitized failure passed to {@code disconnected}
     * @param handoff transport terminal handoff directive
     * @param teardownFailure whether closure was forced by scheduling rejection or cleanup failure
     */
    private void triggerTerminal(
            boolean orderly,
            Optional<HubFailure> disconnectReason,
            TerminalHandoff handoff,
            boolean teardownFailure) {
        boolean needSchedule = false;
        synchronized (actorLock) {
            if (visibleState == SessionLifecycleState.CLOSED || pendingTerminalDecision != null) {
                return;
            }
            pendingTerminalDecision = new TerminalDecision(
                    orderly, disconnectReason, handoff, teardownFailure, false, false);
            terminalPending = true;
            if (!draining) {
                draining = true;
                needSchedule = true;
            }
        }
        if (needSchedule) {
            scheduleDrain();
        }
    }

    /**
     * Submits a drain turn to the borrowed scheduler, falling back to immediate lock-free terminal
     * fencing if the scheduler rejects work.
     */
    private void scheduleDrain() {
        try {
            scheduler.execute(this::drainActor);
        } catch (RejectedExecutionException rejected) {
            synchronized (actorLock) {
                draining = false;
            }
            abortOnSchedulerRejection();
        }
    }

    /**
     * Single-owner actor drain loop executing up to {@link #MAX_EVENTS_PER_DRAIN_TURN} events per turn
     * before yielding to the scheduler, keeping all user callbacks and I/O outside {@link #actorLock}.
     */
    private void drainActor() {
        int processed = 0;
        while (processed < MAX_EVENTS_PER_DRAIN_TURN) {
            TerminalDecision terminal = null;
            boolean runIngress = false;
            boolean runOutbound = false;
            boolean runKeepAlive = false;
            boolean runAckTick = false;
            Runnable event = null;

            synchronized (actorLock) {
                if (terminalPending) {
                    terminalPending = false;
                    terminal = pendingTerminalDecision;
                } else if (!actorQueue.isEmpty()) {
                    event = actorQueue.pollFirst();
                } else if (ingressWakeup) {
                    ingressWakeup = false;
                    runIngress = true;
                } else if (outboundWakeup) {
                    outboundWakeup = false;
                    runOutbound = true;
                } else if (keepAliveWakeup) {
                    keepAliveWakeup = false;
                    runKeepAlive = true;
                } else if (ackTickWakeup) {
                    ackTickWakeup = false;
                    runAckTick = true;
                } else {
                    draining = false;
                    return;
                }
            }

            processed++;
            try {
                if (terminal != null) {
                    executeBeginClose(terminal);
                } else if (event != null) {
                    event.run();
                } else if (runIngress) {
                    processIngress();
                } else if (runOutbound) {
                    pumpOutbound();
                } else if (runKeepAlive) {
                    handleKeepAliveTick();
                } else if (runAckTick) {
                    handleAckTick();
                }
            } catch (VirtualMachineError vme) {
                synchronized (actorLock) {
                    draining = false;
                }
                throw vme;
            } catch (Throwable unexpected) {
                executeBeginClose(new TerminalDecision(
                        false,
                        Optional.of(failureFactory.create(HubFailure.Code.INTERNAL, "Internal session failure.")),
                        buildErrorCloseHandoff(false, true),
                        false));
            } finally {
                publishSnapshotCounters();
            }
        }

        // Yield after 64 events if more work remains.
        boolean moreWork;
        synchronized (actorLock) {
            moreWork = terminalPending
                    || ingressWakeup
                    || outboundWakeup
                    || keepAliveWakeup
                    || ackTickWakeup
                    || !actorQueue.isEmpty();
            if (!moreWork) {
                draining = false;
            }
        }
        if (moreWork) {
            scheduleDrain();
        }
    }

    /**
     * Fails closed when the borrowed scheduler rejects a drain task so routes, timers, and pending
     * operations are still released without running user code on the rejecting thread.
     */
    private void abortOnSchedulerRejection() {
        teardownFailureRecorded.set(true);
        viewRetired = true;
        directory.unregister(this);
        synchronized (actorLock) {
            visibleState = SessionLifecycleState.CLOSED;
            state = SessionLifecycleState.CLOSED;
            actorQueue.clear();
            ingressChunks.clear();
            ingressQueuedBytes = 0;
        }
        cancelAllTimers();
        failPendingOperationsOnImmediateAbort();
        publishSnapshotCounters();
        try {
            callbacks.onSessionClosing(new TerminalHandoff.SilentClose(false));
        } catch (Throwable ignored) {
            // Best-effort transport notification.
        }
        try {
            callbacks.onSessionClosed();
        } catch (Throwable ignored) {
            // Best-effort transport notification.
        }
        if (onFinalClosed != null) {
            onFinalClosed.run();
        }
        teardownFuture.completeExceptionally(
                failureFactory.create(HubFailure.Code.OVERLOADED, "Scheduler rejected session work."));
    }

    /**
     * Best-effort cleanup of local state tables during emergency scheduler rejection.
     */
    private void failPendingOperationsOnImmediateAbort() {
        HubFailure disconnected = failureFactory.create(HubFailure.Code.DISCONNECTED, "Session aborted.");
        for (InvocationOwner owner : new ArrayList<>(liveOwners.values())) {
            for (UploadChannel channel : owner.uploadChannels) {
                channel.disposeProvisional();
            }
            if (owner.streamSubscriber != null) {
                owner.streamSubscriber.cancel();
            }
        }
        liveOwners.clear();
        activeByWireId.clear();
        ordinaryQueue.clear();
        activeUploads.clear();
        for (PendingReverseCall<?> reverse : new ArrayList<>(pendingReverseCalls.values())) {
            directory.unregisterPendingReverseCall(reverse.serverInvocationId, this);
            if (reverse.timeoutTimer != null) {
                reverse.timeoutTimer.cancel();
            }
            if (reverse.cancelRegistration != null) {
                reverse.cancelRegistration.close();
            }
            reverse.resultFuture.completeExceptionally(disconnected);
        }
        pendingReverseCalls.clear();
        pendingReverseSlotCount = 0;
        while (!outboundOrdinaryQueue.isEmpty()) {
            OutboundEntry entry = outboundOrdinaryQueue.pollFirst();
            if (entry.completion != null) {
                entry.completion.completeExceptionally(disconnected);
            }
        }
        queuedOrdinaryFrames = 0;
        queuedOrdinaryBytes = 0;
        reservedOutboundFrames = 0;
        reservedOutboundBytes = 0;
        retainedInboundBytes = 0;
        if (replayAdapter != null) {
            replayAdapter.close();
        }
    }

    // -------------------------------------------------------------------------
    // Ingress processing & handshake
    // -------------------------------------------------------------------------

    /**
     * Drains queued inbound byte chunks through {@link WireDecoder} until paused, incomplete, detached,
     * closed, or exhausted.
     */
    private void processIngress() {
        while (state != SessionLifecycleState.CLOSING
                && state != SessionLifecycleState.CLOSED
                && !detached
                && !ingressPaused) {
            if (undecidedFrame != null) {
                if (!tryAdmitUndecidedFrame()) {
                    return;
                }
                continue;
            }

            IngressChunk chunk;
            synchronized (actorLock) {
                chunk = ingressChunks.pollFirst();
                if (chunk == null) {
                    return;
                }
                ingressQueuedBytes -= (chunk.bytes.length - chunk.offset);
            }

            if (chunk.epoch < currentEpoch) {
                continue;
            }
            if (chunk.epoch > currentEpoch) {
                // Replacement epoch bytes arrived before handleResume ran; preserve in order and yield.
                synchronized (actorLock) {
                    ingressChunks.addFirst(chunk);
                    ingressQueuedBytes += (chunk.bytes.length - chunk.offset);
                    ingressWakeup = true;
                }
                return;
            }

            ByteBuffer buf = ByteBuffer.wrap(chunk.bytes, chunk.offset, chunk.bytes.length - chunk.offset)
                    .asReadOnlyBuffer();

            while (buf.hasRemaining()
                    && state != SessionLifecycleState.CLOSING
                    && state != SessionLifecycleState.CLOSED
                    && !detached
                    && !ingressPaused) {
                if (undecidedFrame != null) {
                    if (!tryAdmitUndecidedFrame()) {
                        requeueIngressPrefix(chunk.epoch, buf);
                        return;
                    }
                    continue;
                }

                int posBefore = buf.position();
                WireDecodeResult result = wireDecoder.feed(buf, false);
                int consumed = buf.position() - posBefore;
                currentFrameBytes += consumed;

                switch (result) {
                    case WireDecodeResult.NeedMore _ -> {
                        // Chunk fully consumed; fetch next chunk.
                    }
                    case WireDecodeResult.Handshake hs -> {
                        currentFrameBytes = 0;
                        if (buf.hasRemaining()) {
                            requeueIngressPrefix(chunk.epoch, buf);
                        }
                        handleHandshakeParsed(hs);
                        return;
                    }
                    case WireDecodeResult.Message msg -> {
                        int frameBytes = currentFrameBytes;
                        currentFrameBytes = 0;
                        boolean paused = handleDecodedMessage(msg.message(), frameBytes);
                        if (paused) {
                            if (buf.hasRemaining()) {
                                requeueIngressPrefix(chunk.epoch, buf);
                            }
                            return;
                        }
                    }
                    case WireDecodeResult.Skipped _ -> {
                        currentFrameBytes = 0;
                        if (replayAdapter != null && replayAdapter.isExpectingSequence()) {
                            executeBeginClose(new TerminalDecision(
                                    false,
                                    Optional.of(failureFactory.create(
                                            HubFailure.Code.PROTOCOL, "Expected Sequence frame after reconnect.")),
                                    buildErrorCloseHandoff(false, true),
                                    false));
                            return;
                        }
                        // Unknown skipped types consume no sequence number and do not reset clientTimeout.
                    }
                    case WireDecodeResult.End _ -> {
                        currentFrameBytes = 0;
                        return;
                    }
                    case WireDecodeResult.Failure failure -> {
                        currentFrameBytes = 0;
                        handleDecoderFailure(failure);
                        return;
                    }
                }
            }
        }
    }

    /**
     * Pushes unconsumed trailing bytes from the current buffer back to the head of the ingress queue so
     * coalesced frames are preserved in exact arrival order.
     *
     * @param epoch transport epoch owning the remaining bytes
     * @param remaining buffer with {@code remaining() > 0}
     */
    private void requeueIngressPrefix(long epoch, ByteBuffer remaining) {
        int len = remaining.remaining();
        if (len <= 0) {
            return;
        }
        byte[] copy = new byte[len];
        remaining.get(copy);
        synchronized (actorLock) {
            ingressChunks.addFirst(new IngressChunk(epoch, copy, 0));
            ingressQueuedBytes += len;
        }
    }

    /**
     * Processes a syntactically accepted Hub handshake: selects the body codec, notifies transport
     * callbacks BEFORE writing {@code {}\x1e}, and waits for handshake response handoff before entering
     * {@link SessionLifecycleState#CONNECTING}.
     *
     * @param hs negotiated protocol and version
     */
    private void handleHandshakeParsed(WireDecodeResult.Handshake hs) {
        cancelTimer(handshakeTimer);
        handshakeTimer = null;

        HubProtocol protocol = hs.protocol();
        int version = hs.version();
        BodyCodec codec = (protocol == HubProtocol.JSON) ? jsonCodec : messagePackCodec;
        wireDecoder.switchTo(codec);

        this.negotiatedProtocol = protocol;
        this.activeBodyCodec = codec;
        this.activeTransferFormat = protocol.transferFormat();

        boolean statefulActive = ReplayWindow.shouldEnable(
                endpoint.statefulReconnect(),
                statefulReconnectNegotiated,
                transportKind == TransportKind.WEBSOCKETS,
                protocol,
                version);
        this.statefulActiveOnHandshake = statefulActive;

        // Pause ingress until handshake response handoff succeeds so suffix bytes remain preserved.
        ingressPaused = true;
        long epoch = currentEpoch;

        // SR-RUN & SR-HTTP require publishing protocol metadata BEFORE writing {}\x1e.
        callbacks.onHandshakeAccepted(epoch, protocol.wireName(), version, activeTransferFormat, statefulActive);

        TransportOutput writer = currentWriter;
        if (writer == null) {
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.DISCONNECTED, "Transport closed during handshake.")),
                    new TerminalHandoff.SilentClose(false),
                    false));
            return;
        }

        outboundWriteInFlight = true;
        CompletionStage<Void> writeStage;
        try {
            writeStage = Objects.requireNonNull(
                    writer.send(activeTransferFormat, HANDSHAKE_SUCCESS_PAYLOAD),
                    "TransportOutput.send returned null");
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable writeErr) {
            outboundWriteInFlight = false;
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.DISCONNECTED, "Handshake response write failed.")),
                    new TerminalHandoff.SilentClose(false),
                    false));
            return;
        }

        writeStage.whenComplete((_, err) -> enqueueEvent(() -> onHandshakeResponseSettled(epoch, err)));
    }

    /**
     * Handles completion of the handshake success response handoff, transitioning into
     * {@link SessionLifecycleState#CONNECTING} on success or closing silently on write failure.
     *
     * @param epoch physical epoch on which the handshake response was written
     * @param err write failure, or {@code null} on acceptance
     */
    private void onHandshakeResponseSettled(long epoch, Throwable err) {
        if (state != SessionLifecycleState.HANDSHAKING || epoch != currentEpoch) {
            return;
        }
        outboundWriteInFlight = false;
        if (err != null) {
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.DISCONNECTED, "Handshake response write failed.")),
                    new TerminalHandoff.SilentClose(false),
                    false));
            return;
        }

        handshakeCompleted = true;
        lastOutputNanos = nanoClock.getAsLong();
        transitionState(SessionLifecycleState.CONNECTING);

        if (!directory.register(this)) {
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.DISCONNECTED, "Endpoint directory is shut down.")),
                    buildErrorCloseHandoff(false, false),
                    false));
            return;
        }

        // Keep-alive is armed after handshake except for Long Polling's inherent keep-alive.
        if (!transportKind.hasInherentKeepAlive()) {
            armKeepAliveTimer(options.keepAliveInterval().toNanos());
        }
        if (statefulActiveOnHandshake) {
            replayAdapter = new SessionReplayAdapter(
                    options.statefulReconnectBufferBytes(),
                    activeBodyCodec,
                    this::scheduleReplayTimer,
                    nanoClock,
                    this::enqueueEvent,
                    this::onReplayTerminalFailure);
            replayAdapter.attachInitial(currentEpoch, currentWriter);
            armAckTickTimer();
        }

        // Allow control frames (Ping/Close/Ack/Sequence) during CONNECTING while holding at most one undecided app frame.
        ingressPaused = false;
        scheduleIngressWakeup();
        startConnectedLifecycle();
    }

    /**
     * Handles a terminal {@link WireDecoder} failure in either {@code HANDSHAKING} or post-handshake state.
     *
     * @param failure decoder failure result
     */
    private void handleDecoderFailure(WireDecodeResult.Failure failure) {
        if (state == SessionLifecycleState.HANDSHAKING) {
            cancelTimer(handshakeTimer);
            handshakeTimer = null;
            TerminalHandoff handoff = new TerminalHandoff.SilentClose(false);
            if (failure.handshakeError().isPresent()) {
                WireEncodeResult encoded = WireEncoder.handshake(failure.handshakeError());
                if (encoded instanceof WireEncodeResult.Encoded ok) {
                    handoff = new TerminalHandoff.HandshakeError(ok.payload());
                }
            }
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.PROTOCOL, "Hub handshake failed.")),
                    handoff,
                    false));
            return;
        }

        executeBeginClose(new TerminalDecision(
                false,
                Optional.of(failureFactory.create(HubFailure.Code.PROTOCOL, "Malformed hub wire frame.")),
                buildErrorCloseHandoff(false, true),
                false));
    }

    // -------------------------------------------------------------------------
    // Connecting lifecycle
    // -------------------------------------------------------------------------

    /**
     * Schedules {@code HubLifecycle.connected} on {@code applicationExecutor} with a 15-second deadline
     * and atomic entry arbitration against concurrent shutdown or abort.
     */
    private void startConnectedLifecycle() {
        connectedDeadlineNanos = nanoClock.getAsLong() + LIFECYCLE_TIMEOUT_NANOS;
        connectedTimer = scheduleTimer(LIFECYCLE_TIMEOUT_NANOS, () -> enqueueEvent(this::onConnectedTimedOut));

        try {
            applicationExecutor.execute(() -> {
                if (!connectedPhase.compareAndSet(CallbackPhase.NOT_ENTERED, CallbackPhase.ENTERED)) {
                    connectedSettled.complete(null);
                    return;
                }
                enqueueEvent(() -> connectedEnteredFlag = true);
                CompletionStage<Void> stage;
                try {
                    stage = endpoint.lifecycle().connected(connectingConnectionView);
                } catch (VirtualMachineError vme) {
                    throw vme;
                } catch (Throwable thrown) {
                    connectedSettled.complete(null);
                    enqueueEvent(() -> onConnectedFailed(
                            failureFactory.create(HubFailure.Code.INTERNAL, "Hub connected callback failed.")));
                    return;
                }
                if (stage == null) {
                    connectedSettled.complete(null);
                    enqueueEvent(() -> onConnectedFailed(
                            failureFactory.create(HubFailure.Code.INTERNAL, "Hub connected callback returned null.")));
                    return;
                }
                stage.whenComplete((_, err) -> {
                    connectedSettled.complete(null);
                    if (err != null) {
                        enqueueEvent(() -> onConnectedFailed(
                                failureFactory.create(HubFailure.Code.INTERNAL, "Hub connected stage failed.")));
                    } else {
                        enqueueEvent(this::onConnectedSucceeded);
                    }
                });
            });
        } catch (RejectedExecutionException rejected) {
            cancelTimer(connectedTimer);
            connectedTimer = null;
            connectedPhase.compareAndSet(CallbackPhase.NOT_ENTERED, CallbackPhase.RETIRED);
            connectedSettled.complete(null);
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.OVERLOADED, "Application executor rejected connected callback.")),
                    buildErrorCloseHandoff(false, true),
                    false));
        }
    }

    /**
     * Completes {@link SessionLifecycleState#CONNECTING} and enters {@link SessionLifecycleState#ACTIVE},
     * unpausing ingress and dispatching any held undecided application frame or buffered suffix bytes.
     */
    private void onConnectedSucceeded() {
        connectedFinished = true;
        cancelTimer(connectedTimer);
        connectedTimer = null;
        if (state != SessionLifecycleState.CONNECTING) {
            return;
        }
        transitionState(SessionLifecycleState.ACTIVE);
        if (ingressPaused && undecidedFrame != null && undecidedFrame.waitingUploadId() == null) {
            ingressPaused = false;
            callbacks.onIntakePaused(currentEpoch, false);
        }
        scheduleIngressWakeup();
        pumpOutbound();
    }

    /**
     * Terminates the session on a failed {@code connected} callback while ensuring {@code disconnected}
     * still runs once because {@code connected} was entered.
     *
     * @param reason sanitized initialization failure
     */
    private void onConnectedFailed(HubFailure reason) {
        connectedFinished = true;
        cancelTimer(connectedTimer);
        connectedTimer = null;
        if (state != SessionLifecycleState.CONNECTING) {
            return;
        }
        executeBeginClose(new TerminalDecision(
                false,
                Optional.of(reason),
                buildErrorCloseHandoff(false, true),
                false));
    }

    /**
     * Handles expiry of the 15-second {@code connected} callback deadline.
     */
    private void onConnectedTimedOut() {
        if (state != SessionLifecycleState.CONNECTING || connectedFinished) {
            return;
        }
        if (nanoClock.getAsLong() - connectedDeadlineNanos < 0L) {
            return;
        }
        connectedTimer = null;
        executeBeginClose(new TerminalDecision(
                false,
                Optional.of(failureFactory.create(HubFailure.Code.TIMEOUT, "Hub connected callback timed out.")),
                buildErrorCloseHandoff(false, true),
                true));
    }

    // -------------------------------------------------------------------------
    // Post-handshake inbound message handling
    // -------------------------------------------------------------------------

    /**
     * Processes one completely decoded Hub message, enforcing client timeout, replay Sequence/Ack gates,
     * undecided frame pauses, and dispatch routing.
     *
     * @param message decoded immutable Hub wire message
     * @param frameBytes exact framed byte length of this message
     * @return {@code true} if ingress must pause immediately
     */
    private boolean handleDecodedMessage(WireMessage message, int frameBytes) {
        // Check armed clientTimeout before allowing a late message to refresh an expired deadline.
        if (clientTimeoutArmed && (nanoClock.getAsLong() - clientTimeoutDeadlineNanos) >= 0L) {
            fireClientTimeout();
            return true;
        }

        // While awaiting peer Sequence on a resumed epoch, only Sequence or Close is legal.
        if (replayAdapter != null && replayAdapter.isExpectingSequence()) {
            if (!(message instanceof WireMessage.Sequence) && !(message instanceof WireMessage.Close)) {
                executeBeginClose(new TerminalDecision(
                        false,
                        Optional.of(failureFactory.create(
                                HubFailure.Code.PROTOCOL, "Expected Sequence frame before other messages.")),
                        buildErrorCloseHandoff(false, true),
                        false));
                return true;
            }
        }

        switch (message) {
            case WireMessage.Ping _ -> {
                armOrResetClientTimeout(true);
                return false;
            }
            case WireMessage.Close close -> {
                handlePeerClose(close);
                return true;
            }
            case WireMessage.Ack ack -> {
                armOrResetClientTimeout(false);
                if (replayAdapter != null) {
                    ReplayWindow.AckResult ackRes = replayAdapter.onPeerAck(currentEpoch, ack.sequenceId());
                    if (ackRes instanceof ReplayWindow.AckResult.Rejected rejected) {
                        executeBeginClose(new TerminalDecision(
                                false,
                                Optional.of(failureFactory.create(
                                        rejected.code(), "Ack was rejected.")),
                                buildErrorCloseHandoff(false, true),
                                false));
                        return true;
                    }
                    pumpOutbound();
                }
                return false;
            }
            case WireMessage.Sequence seq -> {
                armOrResetClientTimeout(false);
                if (replayAdapter != null) {
                    ReplayWindow.ControlResult seqRes = replayAdapter.onPeerSequence(currentEpoch, seq.sequenceId());
                    if (seqRes instanceof ReplayWindow.ControlResult.Rejected rejected) {
                        executeBeginClose(new TerminalDecision(
                                false,
                                Optional.of(failureFactory.create(
                                        rejected.code(), "Sequence was rejected.")),
                                buildErrorCloseHandoff(false, true),
                                false));
                        return true;
                    }
                }
                return false;
            }
            default -> {
                // Trackable application message (types 1..5).
                return handleTrackableMessage(message, frameBytes);
            }
        }
    }

    /**
     * Checks whether {@code message} is an upload {@code StreamItem} targeting a currently saturated upload
     * channel or exceeding the session's inbound retention ceiling.
     *
     * @param message trackable wire message
     * @param frameBytes exact framed byte length
     * @return non-null saturated upload stream ID if upload intake must pause, or {@code null} otherwise
     */
    private String saturatedUploadIdFor(WireMessage message, int frameBytes) {
        if (message instanceof WireMessage.StreamItem streamItem) {
            UploadChannel upload = activeUploads.get(streamItem.invocationId());
            if (upload != null && (!upload.hasCapacity()
                    || (long) retainedInboundBytes + frameBytes > MAX_INBOUND_RETAINED_BYTES)) {
                return streamItem.invocationId();
            }
        }
        return null;
    }

    /**
     * Handles an inbound trackable message (types 1..5), coordinating {@code CONNECTING} gating,
     * SR-ACK duplicate suppression, upload backpressure pausing, and dispatch admission.
     *
     * @param message trackable wire message
     * @param frameBytes exact framed byte length
     * @return {@code true} if ingress must pause on an undecided frame
     */
    private boolean handleTrackableMessage(WireMessage message, int frameBytes) {
        String saturatedUploadId = (state == SessionLifecycleState.CONNECTING)
                ? null
                : saturatedUploadIdFor(message, frameBytes);
        boolean canAdmit = (state != SessionLifecycleState.CONNECTING) && (saturatedUploadId == null);

        if (replayAdapter != null) {
            ReplayWindow.InboundDecision decision = replayAdapter.classifyInbound(true, canAdmit);
            switch (decision) {
                case ReplayWindow.InboundDecision.Reject reject -> {
                    executeBeginClose(new TerminalDecision(
                            false,
                            Optional.of(failureFactory.create(
                                    reject.code(), "Inbound replay sequence violation.")),
                            buildErrorCloseHandoff(false, true),
                            false));
                    return true;
                }
                case ReplayWindow.InboundDecision.DropDuplicate _ -> {
                    armOrResetClientTimeout(false);
                    return false;
                }
                case ReplayWindow.InboundDecision.HoldUndecided _ -> {
                    undecidedFrame = new UndecidedFrame(message, frameBytes, saturatedUploadId);
                    ingressPaused = true;
                    callbacks.onIntakePaused(currentEpoch, true);
                    if (saturatedUploadId != null) {
                        armUploadPauseTimer();
                    }
                    return true;
                }
                case ReplayWindow.InboundDecision.Accept _, ReplayWindow.InboundDecision.PassThrough _ -> {
                    armOrResetClientTimeout(false);
                    dispatchTrackableMessage(message, frameBytes);
                    return false;
                }
            }
        }

        if (!canAdmit) {
            undecidedFrame = new UndecidedFrame(message, frameBytes, saturatedUploadId);
            ingressPaused = true;
            callbacks.onIntakePaused(currentEpoch, true);
            if (saturatedUploadId != null) {
                armUploadPauseTimer();
            }
            return true;
        }

        armOrResetClientTimeout(false);
        dispatchTrackableMessage(message, frameBytes);
        return false;
    }

    /**
     * Retries admitting a previously held {@link #undecidedFrame} once initialization finishes or upload
     * credit returns.
     *
     * @return {@code true} if the undecided frame was resolved and ingress may continue
     */
    private boolean tryAdmitUndecidedFrame() {
        UndecidedFrame held = undecidedFrame;
        if (held == null) {
            return true;
        }
        if (state == SessionLifecycleState.CONNECTING) {
            return false;
        }
        if (held.waitingUploadId() != null) {
            UploadChannel upload = activeUploads.get(held.waitingUploadId());
            if (upload != null && (!upload.hasCapacity()
                    || (long) retainedInboundBytes + held.frameBytes() > MAX_INBOUND_RETAINED_BYTES)) {
                return false;
            }
            cancelTimer(uploadPauseTimer);
            uploadPauseTimer = null;
        }

        undecidedFrame = null;
        if (ingressPaused) {
            ingressPaused = false;
            callbacks.onIntakePaused(currentEpoch, false);
        }

        if (replayAdapter != null) {
            ReplayWindow.InboundDecision decision = replayAdapter.classifyInbound(true, true);
            switch (decision) {
                case ReplayWindow.InboundDecision.Reject reject -> {
                    executeBeginClose(new TerminalDecision(
                            false,
                            Optional.of(failureFactory.create(
                                    reject.code(), "Inbound replay sequence violation.")),
                            buildErrorCloseHandoff(false, true),
                            false));
                    return false;
                }
                case ReplayWindow.InboundDecision.DropDuplicate _ -> {
                    armOrResetClientTimeout(false);
                    return true;
                }
                case ReplayWindow.InboundDecision.HoldUndecided _ -> {
                    return false;
                }
                case ReplayWindow.InboundDecision.Accept _, ReplayWindow.InboundDecision.PassThrough _ -> {
                    // Fall through to dispatch.
                }
            }
        }
        armOrResetClientTimeout(false);
        dispatchTrackableMessage(held.message(), held.frameBytes());
        return true;
    }

    /**
     * Dispatches an admitted trackable Hub message (types 1..5).
     *
     * @param message admitted wire message
     * @param frameBytes exact framed byte length
     */
    private void dispatchTrackableMessage(WireMessage message, int frameBytes) {
        switch (message) {
            case WireMessage.Invocation inv -> handleInboundInvocation(
                    inv.invocationId(), inv.target(), inv.headers(), inv.arguments(), inv.streamIds(), false, frameBytes);
            case WireMessage.StreamInvocation sinv -> handleInboundInvocation(
                    Optional.of(sinv.invocationId()),
                    sinv.target(),
                    sinv.headers(),
                    sinv.arguments(),
                    sinv.streamIds(),
                    true,
                    frameBytes);
            case WireMessage.StreamItem item -> handleInboundStreamItem(item, frameBytes);
            case WireMessage.Completion comp -> handleInboundCompletion(comp);
            case WireMessage.CancelInvocation cancel -> handleInboundCancel(cancel);
            default -> {
                // Control messages are handled in handleDecodedMessage.
            }
        }
    }

    /**
     * Handles an inbound peer {@code Close} control frame.
     *
     * @param close decoded peer close message
     */
    private void handlePeerClose(WireMessage.Close close) {
        boolean orderly = close.error().isEmpty();
        Optional<HubFailure> reason = orderly
                ? Optional.empty()
                : Optional.of(failureFactory.create(
                        HubFailure.Code.CLIENT_ERROR, "Client closed connection with an error."));
        Optional<FramedPayload> reply = encodeCloseFrame(Optional.empty(), false);
        executeBeginClose(new TerminalDecision(
                orderly,
                reason,
                new TerminalHandoff.ServerClose(reply, orderly, false),
                false));
    }

    // -------------------------------------------------------------------------
    // Invocation dispatch, authorization, binding, and execution
    // -------------------------------------------------------------------------

    /**
     * Executes phases 1 (Identify) and 2 (Reserve) of the SR-RUN dispatch algorithm for type 1 and type 4
     * inbound invocations.
     *
     * @param wireInvocationId optional wire invocation ID
     * @param rawTarget exact wire target spelling
     * @param headers immutable wire headers
     * @param rawArgs immutable raw wire arguments
     * @param streamIds immutable declared upload stream IDs
     * @param isStreamRequest {@code true} for type 4 {@code StreamInvocation}
     * @param frameBytes exact framed byte length
     */
    private void handleInboundInvocation(
            Optional<String> wireInvocationId,
            String rawTarget,
            Map<String, String> headers,
            List<WireValue> rawArgs,
            List<String> streamIds,
            boolean isStreamRequest,
            int frameBytes) {
        if (nextOwnerId == Long.MAX_VALUE) {
            sendWireErrorIfRequested(wireInvocationId, HubErrorMessages.HUB_BUSY);
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.OVERLOADED, "Invocation owner domain exhausted.")),
                    buildErrorCloseHandoff(false, true),
                    false));
            return;
        }
        long ownerId = ++nextOwnerId;

        Optional<TargetRegistration> regOpt = endpoint.findTarget(rawTarget);
        if (regOpt.isEmpty()) {
            sendWireErrorIfRequested(wireInvocationId, HubErrorMessages.UNKNOWN_TARGET);
            return;
        }
        TargetRegistration reg = regOpt.get();

        // Live duplicate invocation ID fails the newcomer only; original owner stays intact.
        if (wireInvocationId.isPresent() && activeByWireId.containsKey(wireInvocationId.get())) {
            sendWireErrorIfRequested(wireInvocationId, HubErrorMessages.IDENTIFIER_IN_USE);
            return;
        }

        // Validate declared upload stream IDs atomically (duplicates within request, active uploads, or reverse calls).
        if (!streamIds.isEmpty()) {
            Set<String> seen = new HashSet<>(streamIds.size());
            for (String sid : streamIds) {
                if (!seen.add(sid) || activeUploads.containsKey(sid) || pendingReverseCalls.containsKey(sid)) {
                    sendWireErrorIfRequested(wireInvocationId, HubErrorMessages.IDENTIFIER_IN_USE);
                    return;
                }
            }
        }

        boolean usesStreamingLane = isStreamRequest || !streamIds.isEmpty();
        InvocationPhase initialPhase;
        int chargedBytes = 0;

        if (usesStreamingLane) {
            if (activeStreamingCalls >= MAX_ACTIVE_STREAMING_CALLS
                    || activeUploads.size() + streamIds.size() > MAX_ACTIVE_UPLOAD_STREAMS
                    || (long) retainedInboundBytes + frameBytes > MAX_INBOUND_RETAINED_BYTES) {
                sendWireErrorIfRequested(wireInvocationId, HubErrorMessages.HUB_BUSY);
                return;
            }
            initialPhase = InvocationPhase.BINDING;
            activeStreamingCalls++;
        } else {
            if (activeOrdinaryCalls < options.maximumParallelInvocationsPerClient() && ordinaryQueue.isEmpty()) {
                initialPhase = InvocationPhase.BINDING;
                activeOrdinaryCalls++;
            } else {
                if (ordinaryQueue.size() >= MAX_QUEUED_ORDINARY_CALLS
                        || (long) retainedInboundBytes + frameBytes > MAX_INBOUND_RETAINED_BYTES) {
                    sendWireErrorIfRequested(wireInvocationId, HubErrorMessages.HUB_BUSY);
                    return;
                }
                initialPhase = InvocationPhase.QUEUED;
                chargedBytes = frameBytes;
                retainedInboundBytes += frameBytes;
            }
        }

        InvocationOwner owner = new InvocationOwner(
                ownerId,
                wireInvocationId,
                reg,
                isStreamRequest,
                usesStreamingLane,
                headers,
                rawArgs,
                streamIds,
                chargedBytes,
                initialPhase);

        liveOwners.put(ownerId, owner);
        wireInvocationId.ifPresent(id -> activeByWireId.put(id, owner));

        // Reserve all declared upload IDs atomically.
        for (String sid : streamIds) {
            UploadChannel channel = new UploadChannel(
                    ownerId,
                    sid,
                    options.streamBufferCapacity(),
                    failureFactory,
                    applicationExecutor,
                    uploadListener);
            owner.uploadChannels.add(channel);
            activeUploads.put(sid, channel);
        }

        if (initialPhase == InvocationPhase.QUEUED) {
            ordinaryQueue.addLast(owner);
        } else {
            startAuthorizeAndBind(owner);
        }
    }

    /**
     * Snapshots the current identity revision and submits authorization and argument binding for
     * {@code owner} to {@code applicationExecutor}.
     *
     * @param owner invocation owner at the head of its execution lane
     */
    private void startAuthorizeAndBind(InvocationOwner owner) {
        HubIdentity snapIdentity = currentIdentity;
        long snapRevision = currentIdentityRevision;
        HubCall call = createHubCall(owner, snapIdentity);

        try {
            applicationExecutor.execute(() -> runAuthorizeAndBindOnWorker(owner, call, snapRevision));
        } catch (RejectedExecutionException rejected) {
            finishInvocationWithError(owner, HubErrorMessages.HUB_BUSY);
        }
    }

    /**
     * Executes authorization, invocation mode verification, and single-pass argument binding on an
     * application worker outside all session locks.
     *
     * @param owner invocation owner
     * @param call immutable call context with snapshotted identity
     * @param snapRevision identity revision captured when authorization started
     */
    private void runAuthorizeAndBindOnWorker(InvocationOwner owner, HubCall call, long snapRevision) {
        if (owner.cancellationSource.token().isCancelled()
                || visibleState == SessionLifecycleState.CLOSING
                || visibleState == SessionLifecycleState.CLOSED) {
            enqueueEvent(() -> onBindingAborted(owner.ownerId));
            return;
        }

        boolean allowed;
        try {
            allowed = endpoint.access().allowInvocation(call, owner.registration.canonicalTarget());
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            allowed = false;
        }
        if (!allowed) {
            enqueueEvent(() -> onBindingFailed(owner.ownerId, HubErrorMessages.INVOCATION_DENIED));
            return;
        }

        // Enforce response mode match before calling Arguments.decode.
        MethodKind kind = owner.registration.kind();
        boolean modeOk = owner.streamRequest
                ? (kind == MethodKind.STREAM)
                : (kind == MethodKind.METHOD || kind == MethodKind.ACTION);
        if (!modeOk) {
            enqueueEvent(() -> onBindingFailed(owner.ownerId, HubErrorMessages.MODE_MISMATCH));
            return;
        }

        // Convert raw wire arguments, rejecting any WireValue.Unbindable as a scoped binding error.
        List<HubValue> hubArgs = new ArrayList<>(owner.rawArguments.size());
        for (WireValue raw : owner.rawArguments) {
            if (!(raw instanceof WireValue.Bound boundVal)) {
                enqueueEvent(() -> onBindingFailed(owner.ownerId, HubErrorMessages.INVALID_ARGUMENTS));
                return;
            }
            hubArgs.add(boundVal.value());
        }

        Map<String, UploadChannel> channelsById = new HashMap<>(owner.uploadChannels.size());
        for (UploadChannel ch : owner.uploadChannels) {
            channelsById.put(ch.streamId(), ch);
        }
        UploadStreamFactory uploadFactory = new UploadStreamFactory() {
            /** Creates a provisionally gated upload publisher wired to this invocation's UploadChannel. */
            @Override
            public <T> BoundedUploadPublisher<T> create(String streamId, HubCodec<T> codec) {
                UploadChannel channel = channelsById.get(streamId);
                if (channel == null) {
                    throw new IllegalArgumentException("Unreserved upload stream ID");
                }
                return channel.createProvisionalPublisher(codec);
            }
        };

        BoundInvocation bound;
        try {
            bound = owner.registration.bind(hubArgs, owner.streamIds, uploadFactory);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            enqueueEvent(() -> onBindingFailed(owner.ownerId, HubErrorMessages.INVALID_ARGUMENTS));
            return;
        }

        enqueueEvent(() -> onBindingSucceeded(owner.ownerId, snapRevision, bound, call));
    }

    /**
     * Handles binding aborted by early cancellation or session shutdown.
     *
     * @param ownerId invocation owner identifier
     */
    private void onBindingAborted(long ownerId) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner == null || owner.terminalClaimed) {
            return;
        }
        if (owner.cancelled) {
            finishInvocationOnCancellation(owner);
        } else {
            retireInvocationLocally(owner);
        }
    }

    /**
     * Handles authorization denial, mode mismatch, or argument binding failure before handler entry.
     *
     * @param ownerId invocation owner identifier
     * @param wireError exact SR-RUN wire error message
     */
    private void onBindingFailed(long ownerId, String wireError) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner == null || owner.terminalClaimed) {
            return;
        }
        if (owner.cancelled) {
            finishInvocationOnCancellation(owner);
            return;
        }
        finishInvocationWithError(owner, wireError);
    }

    /**
     * Linearizes post-binding handler admission under the current identity revision: discards provisional
     * bindings if cancelled, closed, or if the identity revision changed during binding (RUN-14).
     *
     * @param ownerId invocation owner identifier
     * @param snapRevision identity revision captured at authorization
     * @param bound bound invocation ready for execution
     * @param call immutable call context
     */
    private void onBindingSucceeded(long ownerId, long snapRevision, BoundInvocation bound, HubCall call) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner == null || owner.terminalClaimed || state != SessionLifecycleState.ACTIVE) {
            bound.disposeUploads();
            if (owner != null && !owner.terminalClaimed) {
                retireInvocationLocally(owner);
            }
            return;
        }
        if (owner.cancelled) {
            bound.disposeUploads();
            finishInvocationOnCancellation(owner);
            return;
        }
        // RUN-14: identity revision changed between authorization and post-binding admission -> deny without invoking!
        if (currentIdentityRevision != snapRevision) {
            bound.disposeUploads();
            finishInvocationWithError(owner, HubErrorMessages.INVOCATION_DENIED);
            return;
        }

        owner.phase = InvocationPhase.RUNNING;
        // Attach activated upload publishers to their channels and begin draining any provisional upload items.
        List<BoundedUploadPublisher<?>> boundUploads = bound.uploads();
        for (int i = 0; i < boundUploads.size(); i++) {
            BoundedUploadPublisher<?> pub = boundUploads.get(i);
            for (UploadChannel ch : owner.uploadChannels) {
                if (ch.streamId().equals(pub.streamId())) {
                    ch.attachPublisher(pub);
                    break;
                }
            }
        }

        if (bound instanceof BoundInvocation.BoundStream<?> boundStream) {
            owner.streamSubscriber = createStreamSubscriber(owner, boundStream);
        }

        try {
            applicationExecutor.execute(() -> executeBoundHandlerOnWorker(owner, bound, call));
        } catch (RejectedExecutionException rejected) {
            finishInvocationWithError(owner, HubErrorMessages.HUB_BUSY);
        }
    }

    /**
     * Instantiates a typed {@link ServerStreamSubscriber} for {@code boundStream}.
     *
     * @param <T> stream element type
     * @param owner invocation owner
     * @param boundStream bound stream descriptor
     * @return newly created stream subscriber
     */
    private <T> ServerStreamSubscriber<T> createStreamSubscriber(
            InvocationOwner owner, BoundInvocation.BoundStream<T> boundStream) {
        return new ServerStreamSubscriber<>(
                owner.ownerId,
                owner.wireInvocationId.orElseThrow(),
                boundStream,
                activeBodyCodec,
                applicationExecutor,
                streamSink);
    }

    /**
     * Invokes the bound action, method, or stream handler once on an application worker outside all locks.
     *
     * @param owner invocation owner
     * @param bound bound invocation
     * @param call immutable call context
     */
    private void executeBoundHandlerOnWorker(InvocationOwner owner, BoundInvocation bound, HubCall call) {
        switch (bound) {
            case BoundInvocation.BoundAction action -> {
                CompletionStage<Void> stage;
                try {
                    stage = action.invoke(call);
                } catch (VirtualMachineError vme) {
                    throw vme;
                } catch (Throwable thrown) {
                    String err = HubErrorMessages.wireErrorForThrowable(thrown);
                    enqueueEvent(() -> finishInvocationWithErrorById(owner.ownerId, err));
                    return;
                }
                if (stage == null) {
                    enqueueEvent(() -> finishInvocationWithErrorById(
                            owner.ownerId, HubErrorMessages.INVOCATION_FAILED));
                    return;
                }
                stage.whenComplete((_, err) -> {
                    if (err != null) {
                        String wireErr = HubErrorMessages.wireErrorForThrowable(err);
                        enqueueEvent(() -> finishInvocationWithErrorById(owner.ownerId, wireErr));
                    } else {
                        enqueueEvent(() -> finishInvocationVoidById(owner.ownerId));
                    }
                });
            }
            case BoundInvocation.BoundMethod<?> method -> executeBoundMethod(owner, method, call);
            case BoundInvocation.BoundStream<?> stream -> executeBoundStream(owner, stream, call);
        }
    }

    /**
     * Executes a typed unary method handler and encodes its non-null result outside session locks.
     *
     * @param <R> method result type
     * @param owner invocation owner
     * @param method bound method descriptor
     * @param call immutable call context
     */
    private <R> void executeBoundMethod(
            InvocationOwner owner, BoundInvocation.BoundMethod<R> method, HubCall call) {
        CompletionStage<R> stage;
        try {
            stage = method.invoke(call);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable thrown) {
            String err = HubErrorMessages.wireErrorForThrowable(thrown);
            enqueueEvent(() -> finishInvocationWithErrorById(owner.ownerId, err));
            return;
        }
        if (stage == null) {
            enqueueEvent(() -> finishInvocationWithErrorById(owner.ownerId, HubErrorMessages.INVOCATION_FAILED));
            return;
        }
        stage.whenComplete((result, err) -> {
            if (err != null) {
                String wireErr = HubErrorMessages.wireErrorForThrowable(err);
                enqueueEvent(() -> finishInvocationWithErrorById(owner.ownerId, wireErr));
                return;
            }
            if (result == null) {
                enqueueEvent(() -> finishInvocationWithErrorById(owner.ownerId, HubErrorMessages.INVOCATION_FAILED));
                return;
            }
            if (owner.wireInvocationId.isEmpty()) {
                // ID-less notification: validate encoding or observe completion without wire output.
                enqueueEvent(() -> finishInvocationNotificationById(owner.ownerId));
                return;
            }
            FramedPayload encodedPayload;
            try {
                HubValue hubValue = method.encodeResult(result);
                WireMessage.Completion completion = new WireMessage.Completion(
                        Map.of(),
                        owner.wireInvocationId.get(),
                        new WireMessage.Completion.Outcome.Result(WireValue.of(hubValue)));
                WireEncodeResult encoded = WireEncoder.encode(activeBodyCodec, completion);
                if (encoded instanceof WireEncodeResult.Encoded ok) {
                    encodedPayload = ok.payload();
                } else {
                    encodedPayload = null;
                }
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable ignored) {
                encodedPayload = null;
            }
            if (encodedPayload == null) {
                enqueueEvent(() -> finishInvocationWithErrorById(owner.ownerId, HubErrorMessages.INVOCATION_FAILED));
            } else {
                FramedPayload payload = encodedPayload;
                enqueueEvent(() -> finishInvocationWithEncodedCompletionById(owner.ownerId, payload));
            }
        });
    }

    /**
     * Executes a server-to-client stream handler and subscribes the pre-registered subscriber.
     *
     * @param <T> stream element type
     * @param owner invocation owner
     * @param stream bound stream descriptor
     * @param call immutable call context
     */
    @SuppressWarnings("unchecked")
    private <T> void executeBoundStream(
            InvocationOwner owner, BoundInvocation.BoundStream<T> stream, HubCall call) {
        Flow.Publisher<T> publisher;
        try {
            publisher = stream.invoke(call);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable thrown) {
            String err = HubErrorMessages.wireErrorForThrowable(thrown);
            enqueueEvent(() -> finishInvocationWithErrorById(owner.ownerId, err));
            return;
        }
        if (publisher == null) {
            enqueueEvent(() -> finishInvocationWithErrorById(owner.ownerId, HubErrorMessages.INVOCATION_FAILED));
            return;
        }
        ServerStreamSubscriber<T> subscriber = (ServerStreamSubscriber<T>) owner.streamSubscriber;
        if (subscriber == null) {
            return;
        }
        try {
            publisher.subscribe(subscriber);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable thrown) {
            String err = HubErrorMessages.wireErrorForThrowable(thrown);
            enqueueEvent(() -> finishInvocationWithErrorById(owner.ownerId, err));
        }
    }

    // -------------------------------------------------------------------------
    // Server streaming credit & emission handling
    // -------------------------------------------------------------------------

    /**
     * Reserves outbound frame and byte credit for a streaming invocation before granting {@code request(1)}.
     *
     * @param ownerId owning streaming invocation identifier
     */
    private void handleRequestStreamCredit(long ownerId) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner == null || owner.terminalClaimed || owner.streamSubscriber == null) {
            return;
        }
        if (owner.holdsStreamCredit || owner.awaitingStreamCredit) {
            return;
        }
        if (tryReserveStreamCredit(owner)) {
            owner.streamSubscriber.onCreditGranted();
        } else {
            owner.awaitingStreamCredit = true;
            streamCreditWaiters.addLast(owner);
        }
    }

    /**
     * Attempts to reserve one outbound ordinary frame slot and {@link #MAX_OUTBOUND_FRAME_BYTES} bytes.
     *
     * @param owner streaming invocation owner
     * @return {@code true} if credit was reserved
     */
    private boolean tryReserveStreamCredit(InvocationOwner owner) {
        int totalFrames = queuedOrdinaryFrames + reservedOutboundFrames;
        int totalBytes = queuedOrdinaryBytes + reservedOutboundBytes;
        if (totalFrames + 1 <= MAX_OUTBOUND_ORDINARY_FRAMES
                && (long) totalBytes + MAX_OUTBOUND_FRAME_BYTES <= MAX_OUTBOUND_ORDINARY_BYTES) {
            reservedOutboundFrames++;
            reservedOutboundBytes += MAX_OUTBOUND_FRAME_BYTES;
            owner.holdsStreamCredit = true;
            return true;
        }
        return false;
    }

    /**
     * Releases any unused outbound stream credit reservation held by {@code owner}.
     *
     * @param owner streaming invocation owner
     */
    private void releaseStreamCreditIfHeld(InvocationOwner owner) {
        if (owner.holdsStreamCredit) {
            owner.holdsStreamCredit = false;
            reservedOutboundFrames--;
            reservedOutboundBytes -= MAX_OUTBOUND_FRAME_BYTES;
        }
        if (owner.awaitingStreamCredit) {
            owner.awaitingStreamCredit = false;
            streamCreditWaiters.remove(owner);
        }
    }

    /**
     * Grants outbound credit to waiting server stream subscribers in FIFO order as capacity frees.
     */
    private void pumpStreamCreditWaiters() {
        while (!streamCreditWaiters.isEmpty()) {
            InvocationOwner waiter = streamCreditWaiters.peekFirst();
            if (waiter.terminalClaimed || waiter.streamSubscriber == null || !waiter.awaitingStreamCredit) {
                streamCreditWaiters.pollFirst();
                continue;
            }
            if (!tryReserveStreamCredit(waiter)) {
                return;
            }
            streamCreditWaiters.pollFirst();
            waiter.awaitingStreamCredit = false;
            waiter.streamSubscriber.onCreditGranted();
        }
    }

    /**
     * Admits one encoded outbound {@code StreamItem}, shrinking the reserved 64 KiB budget to its actual
     * framed byte length and notifying the subscriber once ordered.
     *
     * @param ownerId owning streaming invocation identifier
     * @param payload immutable framed {@code StreamItem} payload
     * @param onAdmitted subscriber callback invoked once the item is ordered
     */
    private void handleSubmitStreamItem(long ownerId, FramedPayload payload, Runnable onAdmitted) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner == null || owner.terminalClaimed || state != SessionLifecycleState.ACTIVE) {
            if (owner != null) {
                releaseStreamCreditIfHeld(owner);
                pumpStreamCreditWaiters();
            }
            return;
        }
        // Shrink reserved maximum budget to exact framed byte length.
        releaseStreamCreditIfHeld(owner);
        boolean enqueued = tryEnqueueOrdinaryOutbound(payload, true, null, null);
        if (!enqueued) {
            finishInvocationWithError(owner, HubErrorMessages.HUB_BUSY);
            return;
        }
        pumpStreamCreditWaiters();
        pumpOutbound();
        onAdmitted.run();
    }

    /**
     * Handles normal server stream completion, emitting a {@code VoidResult} completion behind all
     * admitted items.
     *
     * @param ownerId owning streaming invocation identifier
     */
    private void handleStreamComplete(long ownerId) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner == null || owner.terminalClaimed) {
            return;
        }
        finishInvocationVoid(owner);
    }

    /**
     * Handles server stream failure, emitting an {@code Error} completion behind all admitted items.
     *
     * @param ownerId owning streaming invocation identifier
     * @param wireError sanitized wire error string
     */
    private void handleStreamError(long ownerId, String wireError) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner == null || owner.terminalClaimed) {
            return;
        }
        finishInvocationWithError(owner, wireError);
    }

    // -------------------------------------------------------------------------
    // Invocation terminal commit & slot release
    // -------------------------------------------------------------------------

    /**
     * Finishes an invocation identified by {@code ownerId} with a {@code VoidResult} completion.
     *
     * @param ownerId invocation owner ID
     */
    private void finishInvocationVoidById(long ownerId) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner != null && !owner.terminalClaimed) {
            finishInvocationVoid(owner);
        }
    }

    /**
     * Finishes an ID-less notification identified by {@code ownerId} with zero wire output.
     *
     * @param ownerId invocation owner ID
     */
    private void finishInvocationNotificationById(long ownerId) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner != null && !owner.terminalClaimed) {
            claimAndReleaseOwner(owner, null);
        }
    }

    /**
     * Finishes an invocation identified by {@code ownerId} with an already-encoded completion frame.
     *
     * @param ownerId invocation owner ID
     * @param payload encoded {@code Completion} frame
     */
    private void finishInvocationWithEncodedCompletionById(long ownerId, FramedPayload payload) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner != null && !owner.terminalClaimed) {
            claimAndReleaseOwner(owner, payload);
        }
    }

    /**
     * Finishes an invocation identified by {@code ownerId} with a sanitized error completion.
     *
     * @param ownerId invocation owner ID
     * @param wireError sanitized wire error string
     */
    private void finishInvocationWithErrorById(long ownerId, String wireError) {
        InvocationOwner owner = liveOwners.get(ownerId);
        if (owner != null && !owner.terminalClaimed) {
            finishInvocationWithError(owner, wireError);
        }
    }

    /**
     * Finishes {@code owner} with a {@code VoidResult} completion if it carries a wire invocation ID.
     *
     * @param owner invocation owner
     */
    private void finishInvocationVoid(InvocationOwner owner) {
        FramedPayload payload = null;
        if (owner.wireInvocationId.isPresent() && activeBodyCodec != null) {
            WireMessage.Completion comp = new WireMessage.Completion(
                    Map.of(), owner.wireInvocationId.get(), WireMessage.Completion.Outcome.VoidResult.INSTANCE);
            WireEncodeResult encoded = WireEncoder.encode(activeBodyCodec, comp);
            if (encoded instanceof WireEncodeResult.Encoded ok) {
                payload = ok.payload();
            }
        }
        claimAndReleaseOwner(owner, payload);
    }

    /**
     * Finishes {@code owner} with an {@code Error} completion if it carries a wire invocation ID.
     *
     * @param owner invocation owner
     * @param wireError sanitized wire error string
     */
    private void finishInvocationWithError(InvocationOwner owner, String wireError) {
        FramedPayload payload = null;
        if (owner.wireInvocationId.isPresent() && activeBodyCodec != null) {
            WireMessage.Completion comp = new WireMessage.Completion(
                    Map.of(), owner.wireInvocationId.get(), new WireMessage.Completion.Outcome.Error(wireError));
            WireEncodeResult encoded = WireEncoder.encode(activeBodyCodec, comp);
            if (encoded instanceof WireEncodeResult.Encoded ok) {
                payload = ok.payload();
            }
        }
        claimAndReleaseOwner(owner, payload);
    }

    /**
     * Finishes {@code owner} when {@code CancelInvocation} wins the terminal race: emits {@code VoidResult}
     * for streaming output or {@code Error("Invocation cancelled.")} for unary calls.
     *
     * @param owner cancelled invocation owner
     */
    private void finishInvocationOnCancellation(InvocationOwner owner) {
        if (owner.registration.kind() == MethodKind.STREAM) {
            finishInvocationVoid(owner);
        } else {
            finishInvocationWithError(owner, HubErrorMessages.INVOCATION_CANCELLED);
        }
    }

    /**
     * Claims the single terminal outcome for {@code owner}, releases unused reservations, enqueues any
     * mandatory completion frame (terminating with {@code OVERLOADED} if a mandatory completion still
     * cannot fit after reclaiming unused reservations), tears down uploads and subscriptions by owner,
     * releases permits once, and pumps the ordinary FIFO queue.
     *
     * @param owner invocation owner to retire
     * @param completionPayload optional framed completion payload to emit
     */
    private void claimAndReleaseOwner(InvocationOwner owner, FramedPayload completionPayload) {
        if (owner.terminalClaimed) {
            return;
        }
        owner.terminalClaimed = true;
        InvocationPhase prevPhase = owner.phase;
        owner.phase = InvocationPhase.DONE;

        // Reclaim unused stream credit reservation of this call before trying to admit its mandatory completion.
        releaseStreamCreditIfHeld(owner);

        if (prevPhase == InvocationPhase.QUEUED) {
            ordinaryQueue.remove(owner);
            retainedInboundBytes = Math.max(0, retainedInboundBytes - owner.retainedFrameBytes);
        }

        // Remove wire invocation ID conditionally so a reused ID can never be clobbered.
        if (owner.wireInvocationId.isPresent()) {
            String wid = owner.wireInvocationId.get();
            if (activeByWireId.get(wid) == owner) {
                activeByWireId.remove(wid);
            }
        }
        liveOwners.remove(owner.ownerId);

        // Close owned uploads by exact UploadChannel identity so reused IDs of later parents are untouched.
        closeOwnedUploads(
                owner,
                prevPhase,
                failureFactory.create(HubFailure.Code.CANCELLED, "Owning invocation completed."));

        // Cancel server stream subscription if present.
        if (owner.streamSubscriber != null) {
            owner.streamSubscriber.cancel();
            owner.streamSubscriber = null;
        }

        // Enqueue mandatory completion before freeing invocation ID for reuse if session is still live.
        if (completionPayload != null
                && (state == SessionLifecycleState.ACTIVE || state == SessionLifecycleState.CONNECTING)) {
            boolean admitted = tryEnqueueOrdinaryOutbound(completionPayload, true, null, null);
            if (!admitted) {
                // SR-RUN: if mandatory completion cannot be admitted even after reclaiming unused reservations,
                // terminate with overload instead of losing a response.
                releaseLanePermitOnce(owner, prevPhase);
                executeBeginClose(new TerminalDecision(
                        false,
                        Optional.of(failureFactory.create(
                                HubFailure.Code.OVERLOADED, "Outbound queue saturated for mandatory completion.")),
                        buildErrorCloseHandoff(false, true),
                        false));
                return;
            }
            pumpOutbound();
        }

        releaseLanePermitOnce(owner, prevPhase);
        pumpStreamCreditWaiters();
        pumpOrdinaryQueue();
    }

    /**
     * Retires {@code owner} locally without writing wire output (used during terminal session closure).
     *
     * @param owner invocation owner
     */
    private void retireInvocationLocally(InvocationOwner owner) {
        claimAndReleaseOwner(owner, null);
    }

    /**
     * Releases the ordinary, parked, or streaming slot held by {@code owner} exactly once.
     *
     * @param owner retiring invocation owner
     * @param prevPhase phase immediately before retirement
     */
    private void releaseLanePermitOnce(InvocationOwner owner, InvocationPhase prevPhase) {
        if (prevPhase == InvocationPhase.QUEUED) {
            return;
        }
        if (owner.streamingLane) {
            if (activeStreamingCalls > 0) {
                activeStreamingCalls--;
            }
            return;
        }
        switch (owner.parkState) {
            case PARKED -> {
                if (parkedOrdinaryCalls > 0) {
                    parkedOrdinaryCalls--;
                }
            }
            case RESERVED -> {
                if (reservedParkSlots > 0) {
                    reservedParkSlots--;
                }
                owner.pendingParkRefs = 0;
                if (activeOrdinaryCalls > 0) {
                    activeOrdinaryCalls--;
                }
            }
            case NOT_PARKED -> {
                if (activeOrdinaryCalls > 0) {
                    activeOrdinaryCalls--;
                }
            }
        }
        owner.parkState = ParkState.NOT_PARKED;
    }

    /**
     * Starts queued ordinary invocations in strict start-order FIFO while active ordinary permits are available.
     */
    private void pumpOrdinaryQueue() {
        while (state == SessionLifecycleState.ACTIVE
                && activeOrdinaryCalls < options.maximumParallelInvocationsPerClient()
                && !ordinaryQueue.isEmpty()) {
            InvocationOwner next = ordinaryQueue.pollFirst();
            retainedInboundBytes = Math.max(0, retainedInboundBytes - next.retainedFrameBytes);
            if (next.terminalClaimed) {
                continue;
            }
            if (next.cancelled) {
                finishInvocationOnCancellation(next);
                continue;
            }
            next.phase = InvocationPhase.BINDING;
            activeOrdinaryCalls++;
            startAuthorizeAndBind(next);
        }
    }

    /**
     * Emits an error {@code Completion} for a rejected invocation that never reserved an owner record,
     * suppressing output when {@code wireInvocationId} is absent.
     *
     * @param wireInvocationId optional wire invocation ID
     * @param wireError exact SR-RUN wire error message
     */
    private void sendWireErrorIfRequested(Optional<String> wireInvocationId, String wireError) {
        if (wireInvocationId.isEmpty() || activeBodyCodec == null) {
            return;
        }
        WireMessage.Completion comp = new WireMessage.Completion(
                Map.of(), wireInvocationId.get(), new WireMessage.Completion.Outcome.Error(wireError));
        WireEncodeResult encoded = WireEncoder.encode(activeBodyCodec, comp);
        if (encoded instanceof WireEncodeResult.Encoded ok) {
            if (!tryEnqueueOrdinaryOutbound(ok.payload(), true, null, null)) {
                executeBeginClose(new TerminalDecision(
                        false,
                        Optional.of(failureFactory.create(
                                HubFailure.Code.OVERLOADED, "Outbound queue saturated for error completion.")),
                        buildErrorCloseHandoff(false, true),
                        false));
                return;
            }
            pumpOutbound();
        }
    }

    // -------------------------------------------------------------------------
    // Upload stream handling (RUN-07, RUN-08)
    // -------------------------------------------------------------------------

    /**
     * Routes an inbound {@code StreamItem} to local upload bindings first, then to local pending reverse
     * calls (where a {@code StreamItem} for a unary reverse call is a {@code PROTOCOL} mismatch), ignoring
     * unknown IDs.
     *
     * @param item decoded stream item
     * @param frameBytes exact framed byte size
     */
    private void handleInboundStreamItem(WireMessage.StreamItem item, int frameBytes) {
        String id = item.invocationId();
        UploadChannel upload = activeUploads.get(id);
        if (upload != null) {
            if (item.item() instanceof WireValue.Bound boundVal) {
                if (upload.offerItem(boundVal.value(), frameBytes)) {
                    retainedInboundBytes += frameBytes;
                }
            } else {
                // Unbindable item (e.g., MessagePack extension or non-finite float) fails the upload with BINDING
                // after delivering earlier buffered items in order.
                unbindUploadWireMapping(upload);
                upload.fail(failureFactory.create(HubFailure.Code.BINDING, "Invalid upload stream item."));
            }
            return;
        }

        // StreamItem for a unary reverse client result fails that request with PROTOCOL.
        PendingReverseCall<?> reverse = pendingReverseCalls.get(id);
        if (reverse != null) {
            claimAndFailReverseCall(
                    reverse,
                    failureFactory.create(
                            HubFailure.Code.PROTOCOL, "Unexpected stream item received for unary client result."));
        }
    }

    /**
     * Routes an inbound {@code Completion} to local upload bindings first, then local pending reverse
     * calls, and finally checks {@link HubDirectory} for a forged completion targeting another connection
     * on the same endpoint (closing this offending session with {@code PROTOCOL}).
     *
     * @param comp decoded completion message
     */
    private void handleInboundCompletion(WireMessage.Completion comp) {
        String id = comp.invocationId();
        UploadChannel upload = activeUploads.get(id);
        if (upload != null) {
            unbindUploadWireMapping(upload);
            switch (comp.outcome()) {
                case WireMessage.Completion.Outcome.VoidResult _, WireMessage.Completion.Outcome.Result _ -> {
                    // SR-RUN: RESULT carrying an upload termination counts as normal end-of-stream with no extra item.
                    upload.complete();
                }
                case WireMessage.Completion.Outcome.Error _ -> {
                    // Never copy peer error text.
                    upload.fail(failureFactory.create(
                            HubFailure.Code.CLIENT_ERROR, "Client upload stream failed."));
                }
            }
            // Removing an upload binding may unblock a paused undecided upload frame for this stream ID.
            maybeResumePausedUpload(id);
            return;
        }

        PendingReverseCall<?> reverse = pendingReverseCalls.get(id);
        if (reverse != null) {
            handleReverseCallCompletion(reverse, comp.outcome());
            return;
        }

        // RUN-12: known wrong-owner completion closes this offending session with PROTOCOL while preserving owner's waiter!
        if (directory.isReverseCallOwnedByAnother(id, this)) {
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(
                            HubFailure.Code.PROTOCOL, "Completion received for another connection's invocation.")),
                    buildErrorCloseHandoff(false, true),
                    false));
        }
    }

    /**
     * Removes {@code upload} from {@link #activeUploads} if and only if the map still references this
     * exact channel instance.
     *
     * @param upload upload channel to unbind
     */
    private void unbindUploadWireMapping(UploadChannel upload) {
        upload.markWireUnbound();
        if (activeUploads.get(upload.streamId()) == upload) {
            activeUploads.remove(upload.streamId());
        }
    }

    /**
     * Closes and unbinds all uploads owned by {@code owner} without affecting any later owner that reused
     * a previously completed upload ID.
     *
     * @param owner retiring parent invocation
     * @param prevPhase invocation phase immediately prior to retirement
     * @param abortCause cause delivered to any still-open upload subscribers
     */
    private void closeOwnedUploads(InvocationOwner owner, InvocationPhase prevPhase, HubFailure abortCause) {
        for (UploadChannel channel : owner.uploadChannels) {
            unbindUploadWireMapping(channel);
            if (prevPhase == InvocationPhase.QUEUED || prevPhase == InvocationPhase.BINDING) {
                int released = channel.disposeProvisional();
                retainedInboundBytes = Math.max(0, retainedInboundBytes - released);
            } else {
                channel.abort(abortCause);
            }
            maybeResumePausedUpload(channel.streamId());
        }
        owner.uploadChannels.clear();
    }

    /**
     * Handles freed upload buffer credit and retained byte release after an upload item is dequeued.
     *
     * @param channel upload channel that freed credit
     * @param freedBytes exact inbound framed byte count released
     */
    private void handleUploadCreditFreed(UploadChannel channel, int freedBytes) {
        retainedInboundBytes = Math.max(0, retainedInboundBytes - freedBytes);
        maybeResumePausedUpload(channel.streamId());
    }

    /**
     * Fails the owning invocation when an upload subscriber throws from a JDK Flow callback.
     *
     * @param channel upload channel whose subscriber failed
     */
    private void handleUploadSubscriberFailure(UploadChannel channel) {
        unbindUploadWireMapping(channel);
        maybeResumePausedUpload(channel.streamId());
        InvocationOwner owner = liveOwners.get(channel.parentOwnerId());
        if (owner != null && !owner.terminalClaimed) {
            finishInvocationWithError(owner, HubErrorMessages.INVOCATION_FAILED);
        }
    }

    /**
     * Releases wire mapping and retained bytes when an upload channel disposes or its subscriber cancels.
     *
     * @param channel disposed upload channel
     * @param releasedBytes remaining retained bytes released on disposal
     */
    private void handleUploadDisposed(UploadChannel channel, int releasedBytes) {
        retainedInboundBytes = Math.max(0, retainedInboundBytes - releasedBytes);
        unbindUploadWireMapping(channel);
        maybeResumePausedUpload(channel.streamId());
    }

    /**
     * Fails the owning invocation with overload if {@code applicationExecutor} rejects upload pumping.
     *
     * @param channel affected upload channel
     */
    private void handleUploadExecutorRejected(UploadChannel channel) {
        unbindUploadWireMapping(channel);
        maybeResumePausedUpload(channel.streamId());
        InvocationOwner owner = liveOwners.get(channel.parentOwnerId());
        if (owner != null && !owner.terminalClaimed) {
            finishInvocationWithError(owner, HubErrorMessages.HUB_BUSY);
        }
    }

    /**
     * Resumes ingress if an undecided upload frame was waiting for {@code streamId} and can now proceed.
     *
     * @param streamId stream identifier whose capacity or lifecycle changed
     */
    private void maybeResumePausedUpload(String streamId) {
        if (undecidedFrame != null && streamId.equals(undecidedFrame.waitingUploadId())) {
            UploadChannel current = activeUploads.get(streamId);
            if (current == null || (current.hasCapacity()
                    && (long) retainedInboundBytes + undecidedFrame.frameBytes() <= MAX_INBOUND_RETAINED_BYTES)) {
                cancelTimer(uploadPauseTimer);
                uploadPauseTimer = null;
                if (ingressPaused) {
                    ingressPaused = false;
                    callbacks.onIntakePaused(currentEpoch, false);
                }
                scheduleIngressWakeup();
            }
        }
    }

    /**
     * Arms the 5-second monotonic no-progress timer for a paused undecided upload frame.
     */
    private void armUploadPauseTimer() {
        cancelTimer(uploadPauseTimer);
        long gen = ++uploadPauseGen;
        long deadline = nanoClock.getAsLong() + UPLOAD_PAUSE_TIMEOUT_NANOS;
        uploadPauseTimer = scheduleTimer(
                UPLOAD_PAUSE_TIMEOUT_NANOS, () -> enqueueEvent(() -> onUploadPauseTimedOut(gen, deadline)));
    }

    /**
     * Handles expiry of the 5-second upload pause deadline: fails the stalled upload's owning parent with
     * {@code OVERLOADED}, reclaims its capacity, processes the held undecided frame as a late item
     * (advancing SR-ACK once), and resumes transport intake.
     *
     * @param gen timer generation guarding against stale callbacks
     * @param deadline monotonic expiry timestamp
     */
    private void onUploadPauseTimedOut(long gen, long deadline) {
        if (gen != uploadPauseGen || undecidedFrame == null || undecidedFrame.waitingUploadId() == null) {
            return;
        }
        if (nanoClock.getAsLong() - deadline < 0L) {
            return;
        }
        uploadPauseTimer = null;
        String stalledId = undecidedFrame.waitingUploadId();
        UploadChannel stalled = activeUploads.get(stalledId);
        if (stalled != null) {
            InvocationOwner parent = liveOwners.get(stalled.parentOwnerId());
            unbindUploadWireMapping(stalled);
            stalled.abort(failureFactory.create(HubFailure.Code.OVERLOADED, "Upload stream stalled without demand."));
            if (parent != null && !parent.terminalClaimed) {
                finishInvocationWithError(parent, HubErrorMessages.HUB_BUSY);
            }
        }
        // Now process the held frame as a late item (advancing SR-ACK count once) and resume intake.
        if (ingressPaused) {
            ingressPaused = false;
            callbacks.onIntakePaused(currentEpoch, false);
        }
        tryAdmitUndecidedFrame();
        scheduleIngressWakeup();
    }

    // -------------------------------------------------------------------------
    // CancelInvocation handling (RUN-10)
    // -------------------------------------------------------------------------

    /**
     * Matches an inbound {@code CancelInvocation} strictly against active client-initiated invocations
     * ({@link #activeByWireId}), leaving upload and reverse-call lookup spaces untouched.
     *
     * @param cancel decoded cancel invocation message
     */
    private void handleInboundCancel(WireMessage.CancelInvocation cancel) {
        InvocationOwner owner = activeByWireId.get(cancel.invocationId());
        if (owner == null || owner.terminalClaimed || owner.cancelled) {
            return;
        }
        owner.cancelled = true;

        if (owner.phase == InvocationPhase.QUEUED) {
            finishInvocationOnCancellation(owner);
            return;
        }
        if (owner.phase == InvocationPhase.BINDING) {
            // Run cooperative cancellation on applicationExecutor; binding completion will discard result.
            scheduleCancellationSourceCancel(owner.cancellationSource);
            return;
        }

        // Running invocation: notify cooperative token on applicationExecutor, cancel uploads and stream output,
        // and claim terminal winner (VOID for stream, ERROR for unary).
        scheduleCancellationSourceCancel(owner.cancellationSource);
        finishInvocationOnCancellation(owner);
    }

    /**
     * Schedules {@link CancellationSource#cancel()} on {@code applicationExecutor} so cooperative
     * cancellation listeners never run on the session actor thread.
     *
     * @param source cancellation source to signal
     */
    private void scheduleCancellationSourceCancel(CancellationSource source) {
        try {
            applicationExecutor.execute(source::cancel);
        } catch (RejectedExecutionException rejected) {
            // If applicationExecutor rejects, record teardown/overload pressure without running listeners on actor thread.
        }
    }

    // -------------------------------------------------------------------------
    // Reverse RPC (RUN-11, RUN-12)
    // -------------------------------------------------------------------------

    /**
     * Asynchronously reserves a single provisional park slot on this caller session prior to reverse
     * invocation without blocking any caller thread or acquiring any target session lock.
     *
     * @param callerOwnerId active ordinary invocation owner identifier
     * @return stage settling with a park reservation callback token or an {@code OVERLOADED}/{@code DISCONNECTED} failure
     */
    private CompletionStage<HubDirectory.ParkReservation> reserveCallerParkSlot(long callerOwnerId) {
        if (visibleState == SessionLifecycleState.CLOSING || visibleState == SessionLifecycleState.CLOSED) {
            return CompletableFuture.completedStage(new HubDirectory.ParkReservation.Rejected(
                    failureFactory.create(HubFailure.Code.DISCONNECTED, "Caller connection is disconnected.")));
        }
        CompletableFuture<HubDirectory.ParkReservation> reservationFuture = new CompletableFuture<>();
        boolean accepted = enqueueEvent(() -> {
            if (state == SessionLifecycleState.CLOSING || state == SessionLifecycleState.CLOSED) {
                reservationFuture.complete(new HubDirectory.ParkReservation.Rejected(
                        failureFactory.create(HubFailure.Code.DISCONNECTED, "Caller connection is disconnected.")));
                return;
            }
            InvocationOwner caller = liveOwners.get(callerOwnerId);
            if (caller == null || caller.terminalClaimed || caller.streamingLane) {
                // Streaming callers or already-finished callers do not hold a parkable ordinary slot.
                reservationFuture.complete(new HubDirectory.ParkReservation.Reserved(ReverseCallParkToken.NO_OP));
                return;
            }
            if (caller.parkState == ParkState.PARKED) {
                // Already parked on a prior reverse call; never release a second ordinary permit.
                reservationFuture.complete(new HubDirectory.ParkReservation.Reserved(ReverseCallParkToken.NO_OP));
                return;
            }
            if (caller.parkState == ParkState.RESERVED) {
                caller.pendingParkRefs++;
                reservationFuture.complete(new HubDirectory.ParkReservation.Reserved(
                        new CallerParkToken(callerOwnerId)));
                return;
            }
            if (parkedOrdinaryCalls + reservedParkSlots >= MAX_PARKED_ORDINARY_CALLS) {
                reservationFuture.complete(new HubDirectory.ParkReservation.Rejected(
                        failureFactory.create(HubFailure.Code.OVERLOADED, "Parked invocation pool is exhausted.")));
                return;
            }
            caller.parkState = ParkState.RESERVED;
            caller.pendingParkRefs = 1;
            reservedParkSlots++;
            reservationFuture.complete(new HubDirectory.ParkReservation.Reserved(
                    new CallerParkToken(callerOwnerId)));
        });
        if (!accepted) {
            return CompletableFuture.completedStage(new HubDirectory.ParkReservation.Rejected(
                    failureFactory.create(HubFailure.Code.DISCONNECTED, "Caller connection is disconnected.")));
        }
        return reservationFuture.minimalCompletionStage();
    }

    /**
     * Commits caller parking after the first accepted reverse request admission, releasing the caller's
     * ordinary active permit at most once and pumping the ordinary FIFO queue.
     *
     * @param callerOwnerId ordinary caller invocation owner ID
     */
    private void commitCallerPark(long callerOwnerId) {
        InvocationOwner caller = liveOwners.get(callerOwnerId);
        if (caller == null || caller.terminalClaimed || caller.parkState != ParkState.RESERVED) {
            return;
        }
        caller.parkState = ParkState.PARKED;
        caller.pendingParkRefs = 0;
        if (reservedParkSlots > 0) {
            reservedParkSlots--;
        }
        parkedOrdinaryCalls++;
        if (activeOrdinaryCalls > 0) {
            activeOrdinaryCalls--;
        }
        pumpOrdinaryQueue();
    }

    /**
     * Unwinds a provisional park reservation when a target rejects reverse admission, keeping the
     * reservation intact if another concurrent reverse request for the same caller still needs it.
     *
     * @param callerOwnerId ordinary caller invocation owner ID
     */
    private void unwindCallerParkReservation(long callerOwnerId) {
        InvocationOwner caller = liveOwners.get(callerOwnerId);
        if (caller == null || caller.terminalClaimed || caller.parkState != ParkState.RESERVED) {
            return;
        }
        if (caller.pendingParkRefs > 0) {
            caller.pendingParkRefs--;
        }
        if (caller.pendingParkRefs == 0) {
            caller.parkState = ParkState.NOT_PARKED;
            if (reservedParkSlots > 0) {
                reservedParkSlots--;
            }
        }
    }

    /**
     * Admits one reverse invocation on this target session inside the target actor.
     *
     * @param <R> expected decoded result type
     * @param target client method name
     * @param arguments immutable argument snapshot
     * @param resultCodec typed result decoder
     * @param deadlineNanos monotonic deadline timestamp
     * @param cancellation cooperative cancellation token
     * @param parkToken caller park callback token
     * @param resultFuture external result future to settle
     */
    private <R> void handleAdmitReverseCall(
            String target,
            List<HubValue> arguments,
            HubCodec<R> resultCodec,
            long deadlineNanos,
            CancellationToken cancellation,
            ReverseCallParkToken parkToken,
            CompletableFuture<R> resultFuture) {
        if (state == SessionLifecycleState.CONNECTING || state == SessionLifecycleState.HANDSHAKING) {
            parkToken.onRejected();
            resultFuture.completeExceptionally(
                    failureFactory.create(HubFailure.Code.NOT_CONNECTED, "Target connection is not active."));
            return;
        }
        if (state != SessionLifecycleState.ACTIVE) {
            parkToken.onRejected();
            resultFuture.completeExceptionally(
                    failureFactory.create(HubFailure.Code.DISCONNECTED, "Target connection is disconnected."));
            return;
        }
        if (cancellation.isCancelled()) {
            parkToken.onRejected();
            resultFuture.completeExceptionally(
                    failureFactory.create(HubFailure.Code.CANCELLED, "Invocation cancelled."));
            return;
        }
        long remainingNanos = deadlineNanos - nanoClock.getAsLong();
        if (remainingNanos <= 0L) {
            parkToken.onRejected();
            resultFuture.completeExceptionally(
                    failureFactory.create(HubFailure.Code.TIMEOUT, "Client result deadline expired."));
            return;
        }
        if (pendingReverseSlotCount >= MAX_PENDING_REVERSE_CALLS) {
            parkToken.onRejected();
            resultFuture.completeExceptionally(
                    failureFactory.create(HubFailure.Code.OVERLOADED, "Target pending reverse call limit reached."));
            return;
        }

        // Allocate endpoint-wide unique server invocation ID skipping any active upload ID on this target.
        String serverId;
        try {
            serverId = allocateNonCollidingServerInvocationId();
        } catch (HubFailure exhausted) {
            parkToken.onRejected();
            resultFuture.completeExceptionally(exhausted);
            return;
        }

        // Encode outbound Invocation before mutating waiter tables.
        List<WireValue> wireArgs = new ArrayList<>(arguments.size());
        for (HubValue arg : arguments) {
            wireArgs.add(WireValue.of(arg));
        }
        WireMessage.Invocation wireInv = new WireMessage.Invocation(
                Map.of(), Optional.of(serverId), target, wireArgs, List.of());
        WireEncodeResult encoded = WireEncoder.encode(activeBodyCodec, wireInv);
        if (encoded instanceof WireEncodeResult.Failure) {
            parkToken.onRejected();
            resultFuture.completeExceptionally(
                    failureFactory.create(HubFailure.Code.BINDING, "Failed to encode reverse invocation."));
            return;
        }
        FramedPayload payload = ((WireEncodeResult.Encoded) encoded).payload();

        // Check outbound queue capacity BEFORE registering waiter or sending.
        if (!canAdmitOrdinaryOutbound(payload.length())) {
            parkToken.onRejected();
            resultFuture.completeExceptionally(
                    failureFactory.create(HubFailure.Code.OVERLOADED, "Target outbound queue is full."));
            return;
        }

        // Register waiter, directory ownership, timer, and cancellation BEFORE handing frame to writer.
        PendingReverseCall<R> pending = new PendingReverseCall<>(serverId, resultCodec, deadlineNanos);
        pending.resultFuture.whenComplete((val, err) -> {
            if (err != null) {
                resultFuture.completeExceptionally(err);
            } else {
                resultFuture.complete(val);
            }
        });
        pendingReverseCalls.put(serverId, pending);
        directory.registerPendingReverseCall(serverId, this);
        pendingReverseSlotCount++;

        // Handle synchronous cancellation callback racing registration.
        AtomicBoolean cancelledSync = new AtomicBoolean(false);
        CancellationToken.Registration reg = cancellation.onCancel(() -> {
            cancelledSync.set(true);
            enqueueEvent(() -> cancelReverseCallById(serverId));
        });
        pending.cancelRegistration = reg;

        if (cancelledSync.get() || pending.settled) {
            claimAndFailReverseCall(
                    pending, failureFactory.create(HubFailure.Code.CANCELLED, "Invocation cancelled."));
            parkToken.onRejected();
            return;
        }

        pending.timeoutTimer = scheduleTimer(
                remainingNanos, () -> enqueueEvent(() -> onReverseCallTimedOut(serverId)));

        boolean enqueued = tryEnqueueOrdinaryOutbound(
                payload,
                true,
                null,
                () -> enqueueEvent(() -> failReverseCallOnWriteError(serverId)));
        if (!enqueued) {
            claimAndFailReverseCall(
                    pending, failureFactory.create(HubFailure.Code.OVERLOADED, "Target outbound queue is full."));
            parkToken.onRejected();
            return;
        }

        // Admission succeeded: notify caller park token and pump outbound!
        parkToken.onAdmitted();
        pumpOutbound();
    }

    /**
     * Allocates an endpoint-wide unique server invocation ID skipping any active upload ID on this target.
     *
     * @return non-colliding server invocation ID
     */
    private String allocateNonCollidingServerInvocationId() {
        for (int attempt = 0; attempt <= MAX_ACTIVE_UPLOAD_STREAMS + 1; attempt++) {
            String candidate = directory.nextServerInvocationId();
            if (!activeUploads.containsKey(candidate) && !pendingReverseCalls.containsKey(candidate)) {
                return candidate;
            }
        }
        throw failureFactory.create(HubFailure.Code.OVERLOADED, "Unable to allocate non-colliding reverse ID.");
    }

    /**
     * Claims a matching pending reverse call on receiving its wire {@code Completion}, retiring its wire
     * mapping immediately while holding the target slot until typed decoding finishes on a worker.
     *
     * @param <R> expected result type
     * @param pending matching pending reverse call
     * @param outcome decoded wire completion outcome
     */
    private <R> void handleReverseCallCompletion(
            PendingReverseCall<R> pending, WireMessage.Completion.Outcome outcome) {
        if (pending.settled) {
            return;
        }
        pending.settled = true;
        retireReverseWireMapping(pending);

        switch (outcome) {
            case WireMessage.Completion.Outcome.Error _ -> {
                releaseReverseSlot();
                pending.resultFuture.completeExceptionally(
                        failureFactory.create(HubFailure.Code.CLIENT_ERROR, "Client invocation failed."));
            }
            case WireMessage.Completion.Outcome.VoidResult _ -> {
                releaseReverseSlot();
                pending.resultFuture.completeExceptionally(
                        failureFactory.create(HubFailure.Code.BINDING, "Client returned void instead of a result."));
            }
            case WireMessage.Completion.Outcome.Result result -> {
                if (!(result.value() instanceof WireValue.Bound boundVal)) {
                    releaseReverseSlot();
                    pending.resultFuture.completeExceptionally(
                            failureFactory.create(HubFailure.Code.BINDING, "Client returned an unbindable value."));
                    return;
                }
                HubValue rawValue = boundVal.value();
                // Keep target slot held until decode finishes on applicationExecutor (RUN-12).
                try {
                    applicationExecutor.execute(() -> {
                        R decoded = null;
                        HubFailure bindingFailure = null;
                        try {
                            decoded = pending.resultCodec.decode(rawValue);
                            if (decoded == null) {
                                bindingFailure = failureFactory.create(
                                        HubFailure.Code.BINDING, "Result codec returned null.");
                            }
                        } catch (VirtualMachineError vme) {
                            throw vme;
                        } catch (Throwable ignored) {
                            bindingFailure = failureFactory.create(
                                    HubFailure.Code.BINDING, "Failed to decode client result.");
                        }
                        enqueueEvent(this::releaseReverseSlot);
                        if (bindingFailure != null) {
                            pending.resultFuture.completeExceptionally(bindingFailure);
                        } else {
                            pending.resultFuture.complete(decoded);
                        }
                    });
                } catch (RejectedExecutionException rejected) {
                    releaseReverseSlot();
                    pending.resultFuture.completeExceptionally(
                            failureFactory.create(HubFailure.Code.OVERLOADED, "Executor rejected result decoding."));
                }
            }
        }
    }

    /**
     * Cancels a still-pending reverse call by ID when its explicit cancellation token fires.
     *
     * @param serverId server invocation identifier
     */
    private void cancelReverseCallById(String serverId) {
        PendingReverseCall<?> pending = pendingReverseCalls.get(serverId);
        if (pending != null) {
            claimAndFailReverseCall(
                    pending, failureFactory.create(HubFailure.Code.CANCELLED, "Invocation cancelled."));
        }
    }

    /**
     * Times out a still-pending reverse call when its monotonic deadline elapses.
     *
     * @param serverId server invocation identifier
     */
    private void onReverseCallTimedOut(String serverId) {
        PendingReverseCall<?> pending = pendingReverseCalls.get(serverId);
        if (pending != null && !pending.settled && (nanoClock.getAsLong() - pending.deadlineNanos) >= 0L) {
            claimAndFailReverseCall(
                    pending, failureFactory.create(HubFailure.Code.TIMEOUT, "Client result timed out."));
        }
    }

    /**
     * Fails a still-pending reverse call if its outbound Invocation write failed non-recoverably.
     *
     * @param serverId server invocation identifier
     */
    private void failReverseCallOnWriteError(String serverId) {
        PendingReverseCall<?> pending = pendingReverseCalls.get(serverId);
        if (pending != null && !pending.settled) {
            claimAndFailReverseCall(
                    pending, failureFactory.create(HubFailure.Code.DISCONNECTED, "Outbound reverse call failed."));
        }
    }

    /**
     * Atomically claims a pending reverse call, removes its wire mapping and timers, releases its slot,
     * and fails its waiter stage with {@code failure}.
     *
     * @param pending pending reverse call
     * @param failure categorized server failure
     */
    private void claimAndFailReverseCall(PendingReverseCall<?> pending, HubFailure failure) {
        if (pending.settled) {
            return;
        }
        pending.settled = true;
        retireReverseWireMapping(pending);
        releaseReverseSlot();
        pending.resultFuture.completeExceptionally(failure);
    }

    /**
     * Removes wire routing, directory ownership, timeout alarm, and cancellation listener for {@code pending}.
     *
     * @param pending pending reverse call
     */
    private void retireReverseWireMapping(PendingReverseCall<?> pending) {
        if (pending.wireMapped) {
            pending.wireMapped = false;
            if (pendingReverseCalls.get(pending.serverInvocationId) == pending) {
                pendingReverseCalls.remove(pending.serverInvocationId);
            }
            directory.unregisterPendingReverseCall(pending.serverInvocationId, this);
        }
        if (pending.timeoutTimer != null) {
            pending.timeoutTimer.cancel();
            pending.timeoutTimer = null;
        }
        if (pending.cancelRegistration != null) {
            pending.cancelRegistration.close();
            pending.cancelRegistration = null;
        }
    }

    /**
     * Releases one target reverse-call slot after failure or completed typed decode.
     */
    private void releaseReverseSlot() {
        if (pendingReverseSlotCount > 0) {
            pendingReverseSlotCount--;
        }
    }

    // -------------------------------------------------------------------------
    // Outbound queue, keep-alive, and replay pumping
    // -------------------------------------------------------------------------

    /**
     * Admits an external broadcast frame into the bounded ordinary outbound queue.
     *
     * @param payload pre-encoded immutable framed invocation
     * @param future settlement stage
     */
    private void handleEnqueueBroadcast(FramedPayload payload, CompletableFuture<Void> future) {
        if (state != SessionLifecycleState.CONNECTING && state != SessionLifecycleState.ACTIVE) {
            future.completeExceptionally(
                    failureFactory.create(HubFailure.Code.DISCONNECTED, "Session is disconnected."));
            return;
        }
        if (!tryEnqueueOrdinaryOutbound(payload, true, future, null)) {
            future.completeExceptionally(
                    failureFactory.create(HubFailure.Code.OVERLOADED, "Session outbound queue is full."));
            return;
        }
        pumpOutbound();
    }

    /**
     * Checks whether an ordinary outbound frame of {@code payloadBytes} fits within the 64-frame and
     * 1 MiB combined ordinary outbound bounds.
     *
     * @param payloadBytes framed length in bytes
     * @return {@code true} if space is available
     */
    private boolean canAdmitOrdinaryOutbound(int payloadBytes) {
        int totalFrames = queuedOrdinaryFrames + reservedOutboundFrames;
        int totalBytes = queuedOrdinaryBytes + reservedOutboundBytes;
        return totalFrames + 1 <= MAX_OUTBOUND_ORDINARY_FRAMES
                && (long) totalBytes + payloadBytes <= MAX_OUTBOUND_ORDINARY_BYTES;
    }

    /**
     * Enqueues an ordinary outbound frame if capacity permits.
     *
     * @param payload immutable framed bytes
     * @param trackable whether SR-ACK counts this frame
     * @param completion optional external completion stage
     * @param onWriteFailed optional write-failure callback
     * @return {@code true} if admitted
     */
    private boolean tryEnqueueOrdinaryOutbound(
            FramedPayload payload,
            boolean trackable,
            CompletableFuture<Void> completion,
            Runnable onWriteFailed) {
        if (!canAdmitOrdinaryOutbound(payload.length())) {
            return false;
        }
        queuedOrdinaryFrames++;
        queuedOrdinaryBytes += payload.length();
        outboundOrdinaryQueue.addLast(new OutboundEntry(payload, trackable, completion, onWriteFailed));
        return true;
    }

    /**
     * Pumps pending outbound controls and ordinary FIFO frames to the active transport writer, or delegates
     * to {@link SessionReplayAdapter} when stateful reconnect is active.
     */
    private void pumpOutbound() {
        if (state != SessionLifecycleState.CONNECTING && state != SessionLifecycleState.ACTIVE) {
            return;
        }

        if (replayAdapter != null) {
            while (!outboundOrdinaryQueue.isEmpty()) {
                OutboundEntry entry = outboundOrdinaryQueue.pollFirst();
                ReplayPump.OutboundSubmission submission = replayAdapter.submitOutboundTrackable(entry.payload);
                submission.stage().whenComplete((_, err) -> enqueueEvent(() -> {
                    queuedOrdinaryFrames = Math.max(0, queuedOrdinaryFrames - 1);
                    queuedOrdinaryBytes = Math.max(0, queuedOrdinaryBytes - entry.payload.length());
                    pumpStreamCreditWaiters();
                    if (err == null) {
                        lastOutputNanos = nanoClock.getAsLong();
                        if (entry.completion != null) {
                            entry.completion.complete(null);
                        }
                    } else {
                        if (entry.completion != null) {
                            entry.completion.completeExceptionally(
                                    (HubErrorMessages.unwrap(err) instanceof HubFailure hf)
                                            ? hf
                                            : failureFactory.create(
                                                    HubFailure.Code.DISCONNECTED, "Replay outbound send failed."));
                        }
                        if (entry.onWriteFailed != null) {
                            entry.onWriteFailed.run();
                        }
                    }
                }));
            }
            return;
        }

        if (detached || outboundWriteInFlight || currentWriter == null) {
            return;
        }

        if (currentWriter.isPaused()) {
            if (!writableListenerRegistered) {
                writableListenerRegistered = true;
                long epoch = currentEpoch;
                currentWriter.onWritable(() -> enqueueEvent(() -> {
                    if (epoch == currentEpoch) {
                        writableListenerRegistered = false;
                        pumpOutbound();
                    }
                }));
            }
            return;
        }

        // 1. Ordinary FIFO queue.
        if (!outboundOrdinaryQueue.isEmpty()) {
            OutboundEntry head = outboundOrdinaryQueue.pollFirst();
            sendOrdinaryFrame(head);
            return;
        }

        // 2. Independent Ping slot (only when idle and not LP).
        if (pingPending && !transportKind.hasInherentKeepAlive()) {
            pingPending = false;
            WireEncodeResult encoded = WireEncoder.encode(activeBodyCodec, WireMessage.Ping.INSTANCE);
            if (encoded instanceof WireEncodeResult.Encoded ok) {
                sendControlFrame(ok.payload(), null);
            }
        }
    }

    /**
     * Sends one ordinary frame through the active transport writer, keeping its byte/frame charges
     * accounted through async completion.
     *
     * @param entry ordinary outbound entry
     */
    private void sendOrdinaryFrame(OutboundEntry entry) {
        long epoch = currentEpoch;
        TransportOutput writer = currentWriter;
        outboundWriteInFlight = true;
        CompletionStage<Void> writeStage;
        try {
            writeStage = Objects.requireNonNull(
                    writer.send(activeTransferFormat, entry.payload), "TransportOutput.send returned null");
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable err) {
            onOrdinaryWriteSettled(epoch, entry, err);
            return;
        }
        writeStage.whenComplete((_, err) -> enqueueEvent(() -> onOrdinaryWriteSettled(epoch, entry, err)));
    }

    /**
     * Completes accounting for an ordinary outbound write on {@code epoch}.
     *
     * @param epoch physical epoch on which the write ran
     * @param entry written ordinary entry
     * @param err write failure, or {@code null} on success
     */
    private void onOrdinaryWriteSettled(long epoch, OutboundEntry entry, Throwable err) {
        queuedOrdinaryFrames = Math.max(0, queuedOrdinaryFrames - 1);
        queuedOrdinaryBytes = Math.max(0, queuedOrdinaryBytes - entry.payload.length());
        pumpStreamCreditWaiters();

        if (epoch != currentEpoch) {
            if (entry.completion != null && !entry.completion.isDone()) {
                entry.completion.completeExceptionally(
                        failureFactory.create(HubFailure.Code.DISCONNECTED, "Transport epoch replaced."));
            }
            return;
        }

        outboundWriteInFlight = false;
        if (err == null) {
            lastOutputNanos = nanoClock.getAsLong();
            if (entry.completion != null) {
                entry.completion.complete(null);
            }
            pumpOutbound();
        } else {
            if (entry.completion != null) {
                entry.completion.completeExceptionally(
                        failureFactory.create(HubFailure.Code.DISCONNECTED, "Outbound write failed."));
            }
            if (entry.onWriteFailed != null) {
                entry.onWriteFailed.run();
            }
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.DISCONNECTED, "Physical outbound write failed.")),
                    new TerminalHandoff.SilentClose(false),
                    false));
        }
    }

    /**
     * Sends one fixed-slot control frame (Ping or Ack) without consuming ordinary frame or byte budgets.
     *
     * @param payload immutable framed control payload
     * @param onSuccess optional actor-thread hook invoked on successful completion on the current epoch
     */
    private void sendControlFrame(FramedPayload payload, Runnable onSuccess) {
        long epoch = currentEpoch;
        TransportOutput writer = currentWriter;
        outboundWriteInFlight = true;
        CompletionStage<Void> writeStage;
        try {
            writeStage = Objects.requireNonNull(
                    writer.send(activeTransferFormat, payload), "TransportOutput.send returned null");
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable err) {
            onControlWriteSettled(epoch, onSuccess, err);
            return;
        }
        writeStage.whenComplete((_, err) -> enqueueEvent(() -> onControlWriteSettled(epoch, onSuccess, err)));
    }

    /**
     * Handles completion of a control frame write (Ping or Ack).
     *
     * @param epoch physical epoch on which the control write ran
     * @param onSuccess optional success hook
     * @param err write error, or {@code null}
     */
    private void onControlWriteSettled(long epoch, Runnable onSuccess, Throwable err) {
        if (epoch != currentEpoch) {
            return;
        }
        outboundWriteInFlight = false;
        if (err == null) {
            lastOutputNanos = nanoClock.getAsLong();
            if (onSuccess != null) {
                onSuccess.run();
            }
            pumpOutbound();
        } else {
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.DISCONNECTED, "Control frame write failed.")),
                    new TerminalHandoff.SilentClose(false),
                    false));
        }
    }

    // -------------------------------------------------------------------------
    // Keep-alive, client timeout, and replay timers (RUN-03)
    // -------------------------------------------------------------------------

    /**
     * Arms the single handshake deadline timer.
     *
     * @param timeoutNanos handshake timeout duration in nanoseconds
     */
    private void armHandshakeTimer(long timeoutNanos) {
        handshakeTimer = scheduleTimer(timeoutNanos, () -> enqueueEvent(this::onHandshakeTimedOut));
    }

    /**
     * Handles expiry of the monotonic handshake deadline.
     */
    private void onHandshakeTimedOut() {
        if (state != SessionLifecycleState.HANDSHAKING) {
            return;
        }
        long elapsed = nanoClock.getAsLong() - handshakeStartNanos;
        if (elapsed < options.handshakeTimeout().toNanos()) {
            return;
        }
        handshakeTimer = null;
        TerminalHandoff handoff = new TerminalHandoff.SilentClose(false);
        WireEncodeResult encoded = WireEncoder.handshake(Optional.of(HandshakeCodec.HANDSHAKE_CANCELED_ERROR));
        if (encoded instanceof WireEncodeResult.Encoded ok) {
            handoff = new TerminalHandoff.HandshakeError(ok.payload());
        }
        executeBeginClose(new TerminalDecision(
                false,
                Optional.of(failureFactory.create(HubFailure.Code.TIMEOUT, "Hub handshake timed out.")),
                handoff,
                false));
    }

    /**
     * Arms or reschedules the single periodic keep-alive timer.
     *
     * @param delayNanos monotonic delay in nanoseconds
     */
    private void armKeepAliveTimer(long delayNanos) {
        cancelTimer(keepAliveTimer);
        if (state != SessionLifecycleState.CONNECTING && state != SessionLifecycleState.ACTIVE) {
            keepAliveTimer = null;
            return;
        }
        long clamped = Math.max(1_000_000L, delayNanos);
        keepAliveTimer = scheduleTimer(clamped, this::enqueueKeepAliveWakeup);
    }

    /**
     * Evaluates keep-alive on timer expiry: emits at most one Ping when idle and writable, skipping busy,
     * detached, replaying, or Long Polling periods without creating a Ping backlog.
     */
    private void handleKeepAliveTick() {
        keepAliveTimer = null;
        if ((state != SessionLifecycleState.CONNECTING && state != SessionLifecycleState.ACTIVE)
                || transportKind.hasInherentKeepAlive()) {
            return;
        }
        long intervalNanos = options.keepAliveInterval().toNanos();
        long elapsed = nanoClock.getAsLong() - lastOutputNanos;
        if (elapsed < intervalNanos) {
            armKeepAliveTimer(intervalNanos - elapsed);
            return;
        }
        boolean busy = detached
                || (replayAdapter != null && replayAdapter.isOutboundReplaying())
                || outboundWriteInFlight
                || !outboundOrdinaryQueue.isEmpty()
                || currentWriter == null
                || currentWriter.isPaused();
        if (!busy) {
            if (replayAdapter != null) {
                WireEncodeResult encoded = WireEncoder.encode(activeBodyCodec, WireMessage.Ping.INSTANCE);
                if (encoded instanceof WireEncodeResult.Encoded ok
                        && replayAdapter.trySendPing(currentEpoch, ok.payload())) {
                    lastOutputNanos = nanoClock.getAsLong();
                }
            } else {
                pingPending = true;
                pumpOutbound();
            }
        }
        armKeepAliveTimer(intervalNanos);
    }

    /**
     * Arms client timeout on the first inbound Hub Ping, or resets the already-armed deadline on any
     * subsequent complete recognized Hub message.
     *
     * @param isPing {@code true} if triggered by an inbound Hub {@code Ping}
     */
    private void armOrResetClientTimeout(boolean isPing) {
        if (!clientTimeoutArmed && !isPing) {
            return;
        }
        clientTimeoutArmed = true;
        long timeoutNanos = options.clientTimeout().toNanos();
        clientTimeoutDeadlineNanos = nanoClock.getAsLong() + timeoutNanos;
        long gen = ++clientTimeoutGen;
        cancelTimer(clientTimeoutTimer);
        clientTimeoutTimer = scheduleTimer(timeoutNanos, () -> enqueueEvent(() -> onClientTimeoutFired(gen)));
    }

    /**
     * Verifies session generation and monotonic deadline before firing client timeout closure.
     *
     * @param gen expected timer generation
     */
    private void onClientTimeoutFired(long gen) {
        if (gen != clientTimeoutGen
                || !clientTimeoutArmed
                || (state != SessionLifecycleState.CONNECTING && state != SessionLifecycleState.ACTIVE)) {
            return;
        }
        if (nanoClock.getAsLong() - clientTimeoutDeadlineNanos < 0L) {
            return;
        }
        fireClientTimeout();
    }

    /**
     * Closes the session on armed client timeout, sending a generic error Close with
     * {@code allowReconnect=true} when writable.
     */
    private void fireClientTimeout() {
        cancelTimer(clientTimeoutTimer);
        clientTimeoutTimer = null;
        executeBeginClose(new TerminalDecision(
                false,
                Optional.of(failureFactory.create(HubFailure.Code.TIMEOUT, "Client inactivity timeout elapsed.")),
                buildErrorCloseHandoff(true, true),
                false));
    }

    /**
     * Arms the 1-second periodic Ack evaluation timer for an enabled stateful reconnect session.
     */
    private void armAckTickTimer() {
        cancelTimer(ackTickTimer);
        if (replayAdapter == null || (state != SessionLifecycleState.CONNECTING && state != SessionLifecycleState.ACTIVE)) {
            ackTickTimer = null;
            return;
        }
        ackTickTimer = scheduleTimer(ACK_TICK_INTERVAL_NANOS, this::enqueueAckTickWakeup);
    }

    /**
     * Evaluates whether a cumulative Ack should be transmitted on the 1-second tick.
     */
    private void handleAckTick() {
        ackTickTimer = null;
        if (replayAdapter == null || (state != SessionLifecycleState.CONNECTING && state != SessionLifecycleState.ACTIVE)) {
            return;
        }
        replayAdapter.sendDueAckIfReady(currentEpoch);
        armAckTickTimer();
    }

    /**
     * Adapts a {@link ReplayPump.TimerScheduler} request onto this session's tracked monotonic scheduler,
     * executing expiry callbacks serialized on the session actor.
     *
     * @param delayNanos positive monotonic delay in nanoseconds
     * @param task callback invoked on expiry
     * @return cancellation handle for the scheduled timer
     */
    private ReplayPump.TimerRegistration scheduleReplayTimer(long delayNanos, Runnable task) {
        TrackedTimer timer = scheduleTimer(delayNanos, () -> enqueueEvent(task));
        return timer::cancel;
    }

    /**
     * Handles a terminal protocol or progress-timeout failure surfaced asynchronously by {@link ReplayPump}.
     *
     * @param code failure category reported by SR-ACK
     */
    private void onReplayTerminalFailure(HubFailure.Code code) {
        triggerDeferredErrorClose(
                failureFactory.create(code, "Stateful reconnect replay failed."),
                false,
                false);
    }

    // -------------------------------------------------------------------------
    // Stateful reconnect detach & resume
    // -------------------------------------------------------------------------

    /**
     * Detaches the active physical epoch for an eligible stateful WebSocket session, discarding partial
     * wire bytes and any undecided ingress frame while keeping logical state intact.
     *
     * @param epoch physical epoch detaching
     */
    private void handleDetach(long epoch) {
        if (replayAdapter == null
                || detached
                || epoch != currentEpoch
                || (state != SessionLifecycleState.CONNECTING && state != SessionLifecycleState.ACTIVE)) {
            return;
        }
        detached = true;
        currentWriter = null;
        outboundWriteInFlight = false;
        writableListenerRegistered = false;

        // Discard partial wire bytes and queued unread raw fragments from the retired epoch.
        wireDecoder.discardPartialOnDetach();
        currentFrameBytes = 0;
        synchronized (actorLock) {
            // A replacement can already have queued its Sequence before this event runs.
            while (!ingressChunks.isEmpty() && ingressChunks.peekFirst().epoch() <= epoch) {
                IngressChunk stale = ingressChunks.removeFirst();
                ingressQueuedBytes -= stale.bytes().length - stale.offset();
            }
        }

        // Discard any undecided frame and its 5-second deadline without advancing SR-ACK counters.
        undecidedFrame = null;
        ingressPaused = false;
        cancelTimer(uploadPauseTimer);
        uploadPauseTimer = null;

        replayAdapter.detach(epoch);
    }

    /**
     * Installs a replacement physical epoch and writer on a detached stateful WebSocket session,
     * starting outbound replay concurrently with inbound peer {@code Sequence} handling.
     *
     * @param newEpoch newly installed monotonic physical epoch
     * @param writer replacement outbound writer
     * @param stage external resume stage to settle
     */
    private void handleResume(long newEpoch, TransportOutput writer, CompletableFuture<Void> stage) {
        if (replayAdapter == null
                || (state != SessionLifecycleState.CONNECTING && state != SessionLifecycleState.ACTIVE)
                || newEpoch <= currentEpoch) {
            stage.completeExceptionally(
                    failureFactory.create(HubFailure.Code.DISCONNECTED, "Session cannot resume."));
            return;
        }

        currentEpoch = newEpoch;
        currentWriter = writer;
        detached = false;
        outboundWriteInFlight = false;
        writableListenerRegistered = false;
        ingressPaused = false;
        undecidedFrame = null;
        currentFrameBytes = 0;
        synchronized (actorLock) {
            // Discard only chunks belonging to epochs older than newEpoch; preserve any queued newEpoch bytes!
            while (!ingressChunks.isEmpty() && ingressChunks.peekFirst().epoch() < newEpoch) {
                IngressChunk stale = ingressChunks.pollFirst();
                ingressQueuedBytes -= (stale.bytes().length - stale.offset());
            }
            if (!ingressChunks.isEmpty()) {
                ingressWakeup = true;
            }
        }
        wireDecoder = WireDecoder.active(activeBodyCodec, options.maximumReceiveMessageBytes());

        CompletionStage<ReplayPump.ReplayOutcome> replayStage = replayAdapter.startReplay(newEpoch, writer);
        replayStage.whenComplete((outcome, err) -> enqueueEvent(() -> {
            if (err != null) {
                HubFailure failure = (HubErrorMessages.unwrap(err) instanceof HubFailure hf)
                        ? hf
                        : failureFactory.create(HubFailure.Code.TIMEOUT, "Outbound replay failed.");
                stage.completeExceptionally(failure);
                if (epochStillCurrent(newEpoch)) {
                    executeBeginClose(new TerminalDecision(
                            false, Optional.of(failure), new TerminalHandoff.SilentClose(false), false));
                }
            } else if (outcome == ReplayPump.ReplayOutcome.COMPLETED && epochStillCurrent(newEpoch)) {
                lastOutputNanos = nanoClock.getAsLong();
                stage.complete(null);
                pumpOutbound();
            } else {
                stage.completeExceptionally(
                        failureFactory.create(HubFailure.Code.DISCONNECTED, "Replay superseded by detach or new epoch."));
            }
        }));
    }

    /**
     * Checks whether {@code epoch} is still the active attached physical epoch.
     *
     * @param epoch candidate epoch
     * @return {@code true} if still attached on {@code epoch}
     */
    private boolean epochStillCurrent(long epoch) {
        return epoch == currentEpoch
                && !detached
                && (state == SessionLifecycleState.CONNECTING || state == SessionLifecycleState.ACTIVE);
    }

    // -------------------------------------------------------------------------
    // Transport end, HubConnection.abort, and CLOSING -> CLOSED teardown
    // -------------------------------------------------------------------------

    /**
     * Translates a transport-initiated {@link TransportEndCause} into a terminal decision, checking for
     * truncated partial frames at EOF when closing after handshake.
     *
     * @param cause transport end cause
     */
    private void handleTransportEnd(TransportEndCause cause) {
        if (state == SessionLifecycleState.CLOSING || state == SessionLifecycleState.CLOSED) {
            return;
        }

        // Check for a truncated partial frame on clean transport EOF.
        boolean truncatedAtEof = false;
        if (cause == TransportEndCause.ORDERLY_CLOSE || cause == TransportEndCause.PEER_LOST) {
            if (state == SessionLifecycleState.HANDSHAKING || handshakeCompleted) {
                try {
                    WireDecodeResult eofRes = wireDecoder.feed(EMPTY_READ_ONLY_BUFFER, true);
                    if (eofRes instanceof WireDecodeResult.Failure) {
                        truncatedAtEof = true;
                    }
                } catch (IllegalStateException ignored) {
                    // Decoder already ended or failed.
                }
            }
        }

        if (truncatedAtEof) {
            executeBeginClose(new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.PROTOCOL, "Truncated frame at end of input.")),
                    new TerminalHandoff.SilentClose(false),
                    false));
            return;
        }

        TerminalDecision decision = switch (cause) {
            case ORDERLY_CLOSE -> new TerminalDecision(
                    true, Optional.empty(), new TerminalHandoff.SilentClose(true), false);
            case SERVER_SHUTDOWN -> {
                TerminalHandoff handoff = handshakeCompleted
                        ? new TerminalHandoff.ServerClose(encodeCloseFrame(Optional.empty(), false), true, false)
                        : new TerminalHandoff.SilentClose(true);
                yield new TerminalDecision(true, Optional.empty(), handoff, false);
            }
            case UNAUTHORIZED -> {
                TerminalHandoff handoff = handshakeCompleted
                        ? buildErrorCloseHandoff(false, false)
                        : new TerminalHandoff.SilentClose(false);
                yield new TerminalDecision(
                        false,
                        Optional.of(failureFactory.create(
                                HubFailure.Code.UNAUTHORIZED, "Connection credentials expired or revoked.")),
                        handoff,
                        false);
            }
            case SEND_TIMEOUT, INACTIVE_TIMEOUT -> new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.TIMEOUT, "Transport deadline expired.")),
                    new TerminalHandoff.SilentClose(false),
                    false);
            case READ_OVERFLOW -> new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.OVERLOADED, "Transport inbound limit exceeded.")),
                    new TerminalHandoff.SilentClose(false),
                    false);
            case PEER_LOST -> new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.DISCONNECTED, "Transport connection lost.")),
                    new TerminalHandoff.SilentClose(false),
                    false);
            case INTERNAL_ERROR -> new TerminalDecision(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.INTERNAL, "Internal transport failure.")),
                    new TerminalHandoff.SilentClose(false),
                    false);
        };
        executeBeginClose(decision);
    }

    /**
     * Initiates idempotent explicit connection abort invoked via {@link HubConnection#abort()}.
     * Disables resume, sends an empty Close without a reconnect hint if writable, and closes orderly.
     */
    private void handleApplicationAbort() {
        if (state == SessionLifecycleState.CLOSING || state == SessionLifecycleState.CLOSED) {
            return;
        }
        TerminalHandoff handoff = handshakeCompleted
                ? new TerminalHandoff.ServerClose(encodeCloseFrame(Optional.empty(), false), true, true)
                : new TerminalHandoff.SilentClose(true);
        executeBeginClose(new TerminalDecision(true, Optional.empty(), handoff, false));
    }

    /**
     * Executes the single winning terminal retirement sequence ({@code CLOSING -> CLOSED}):
     * unpublishes routes immediately, cancels timers, fails pending calls/writes, hands off terminal
     * closure to transport, runs {@code aborted} cancellation and paired {@code disconnected} lifecycle
     * on {@code applicationExecutor} bounded by 15 seconds each, and signals {@link SessionCallbacks#onSessionClosed()}.
     *
     * @param decision winning terminal decision
     */
    private void executeBeginClose(TerminalDecision decision) {
        if (state == SessionLifecycleState.CLOSING || state == SessionLifecycleState.CLOSED) {
            return;
        }
        if (decision.teardownFailure()) {
            teardownFailureRecorded.set(true);
        }

        transitionState(SessionLifecycleState.CLOSING);
        viewRetired = true;

        // 1. Immediately unpublish all routes from HubDirectory.
        directory.unregister(this);

        // 2. Cancel all protocol timers and clear ingress buffers.
        cancelAllTimers();
        synchronized (actorLock) {
            ingressChunks.clear();
            ingressQueuedBytes = 0;
        }
        undecidedFrame = null;
        ingressPaused = false;
        detached = false;
        currentWriter = null;
        outboundWriteInFlight = false;

        // 3. Cancel and clean all live inbound invocations, uploads, and output streams.
        HubFailure disconnectedFailure = failureFactory.create(
                HubFailure.Code.DISCONNECTED, "Hub connection closed.");
        List<CancellationSource> callCancellations = new ArrayList<>();
        for (InvocationOwner owner : new ArrayList<>(liveOwners.values())) {
            callCancellations.add(owner.cancellationSource);
            retireInvocationLocally(owner);
        }
        liveOwners.clear();
        activeByWireId.clear();
        ordinaryQueue.clear();
        streamCreditWaiters.clear();
        for (UploadChannel stray : new ArrayList<>(activeUploads.values())) {
            unbindUploadWireMapping(stray);
            int released = stray.disposeProvisional();
            retainedInboundBytes = Math.max(0, retainedInboundBytes - released);
        }
        activeUploads.clear();
        activeOrdinaryCalls = 0;
        parkedOrdinaryCalls = 0;
        reservedParkSlots = 0;
        activeStreamingCalls = 0;
        retainedInboundBytes = 0;

        // 4. Fail all pending reverse calls and unregister from directory.
        for (PendingReverseCall<?> reverse : new ArrayList<>(pendingReverseCalls.values())) {
            claimAndFailReverseCall(reverse, disconnectedFailure);
        }
        pendingReverseCalls.clear();
        pendingReverseSlotCount = 0;

        // 5. Fail all unclaimed ordinary outbound entries and release replay entries/leases.
        while (!outboundOrdinaryQueue.isEmpty()) {
            OutboundEntry entry = outboundOrdinaryQueue.pollFirst();
            if (entry.completion != null) {
                entry.completion.completeExceptionally(disconnectedFailure);
            }
        }
        queuedOrdinaryFrames = 0;
        queuedOrdinaryBytes = 0;
        reservedOutboundFrames = 0;
        reservedOutboundBytes = 0;
        pingPending = false;

        if (replayAdapter != null) {
            replayAdapter.close();
        }

        // 6. Notify transport layer with TerminalHandoff (resolving any deferred error close on actor thread).
        TerminalHandoff handoff = decision.handoff() != null
                ? decision.handoff()
                : buildErrorCloseHandoff(decision.deferredAllowReconnect(), decision.deferredAllowFinalPollDrain());
        CompletableFuture<Void> transportDone = new CompletableFuture<>();
        try {
            CompletionStage<Void> handoffStage = Objects.requireNonNull(
                    callbacks.onSessionClosing(handoff), "onSessionClosing returned null");
            handoffStage.whenComplete((_, _) -> transportDone.complete(null));
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            teardownFailureRecorded.set(true);
            transportDone.complete(null);
        }

        // 7. Arbitrate connected callback entry vs retirement before scheduling aborted + disconnected.
        boolean connectedWasEntered = !connectedPhase.compareAndSet(CallbackPhase.NOT_ENTERED, CallbackPhase.RETIRED);
        if (!connectedWasEntered) {
            connectedSettled.complete(null);
        }

        CompletableFuture<Void> lifecycleDone = new CompletableFuture<>();
        runTerminalNotificationChain(
                connectedWasEntered, callCancellations, decision.disconnectReason(), lifecycleDone);

        // 8. Finalize CLOSED once both transport handoff and lifecycle notification finish.
        CompletableFuture.allOf(transportDone, lifecycleDone).whenComplete((_, _) -> {
            enqueueEvent(this::finalizeClosed);
        });
    }

    /**
     * Runs the bounded terminal notification chain on {@code applicationExecutor}:
     * signals per-call cancellation tokens and {@code aborted}, awaits an entered {@code connected}
     * callback up to its original 15-second deadline, then invokes {@code disconnected} once (bounded to 15s).
     *
     * @param connectedWasEntered {@code true} if {@code connected} entered and requires paired {@code disconnected}
     * @param callCancellations active invocation cancellation sources to cancel
     * @param disconnectReason optional disconnect reason for {@code disconnected}
     * @param lifecycleDone future completed once the chain settles or times out
     */
    private void runTerminalNotificationChain(
            boolean connectedWasEntered,
            List<CancellationSource> callCancellations,
            Optional<HubFailure> disconnectReason,
            CompletableFuture<Void> lifecycleDone) {
        // Cancel call tokens and connection aborted token on applicationExecutor, bounded to 15s.
        CompletableFuture<Void> cancelPhaseDone = new CompletableFuture<>();
        TrackedTimer cancelTimer = scheduleTimer(LIFECYCLE_TIMEOUT_NANOS, () -> {
            if (cancelPhaseDone.complete(null)) {
                teardownFailureRecorded.set(true);
            }
        });
        try {
            applicationExecutor.execute(() -> {
                try {
                    for (CancellationSource src : callCancellations) {
                        src.cancel();
                    }
                    abortedSource.cancel();
                } finally {
                    cancelTimer.cancel();
                    cancelPhaseDone.complete(null);
                }
            });
        } catch (RejectedExecutionException rejected) {
            cancelTimer.cancel();
            teardownFailureRecorded.set(true);
            cancelPhaseDone.complete(null);
        }

        if (!connectedWasEntered) {
            cancelPhaseDone.whenComplete((_, _) -> lifecycleDone.complete(null));
            return;
        }

        // Join entered connected() up to its original 15-second deadline before invoking disconnected().
        CompletableFuture<Void> connectedGate = new CompletableFuture<>();
        long rem = connectedDeadlineNanos - nanoClock.getAsLong();
        if (connectedSettled.isDone() || rem <= 0L) {
            connectedGate.complete(null);
        } else {
            TrackedTimer joinTimer = scheduleTimer(rem, () -> {
                if (connectedGate.complete(null)) {
                    teardownFailureRecorded.set(true);
                }
            });
            connectedSettled.whenComplete((_, _) -> {
                joinTimer.cancel();
                connectedGate.complete(null);
            });
        }

        CompletableFuture.allOf(cancelPhaseDone, connectedGate).whenComplete((_, _) -> {
            TrackedTimer discTimer = scheduleTimer(LIFECYCLE_TIMEOUT_NANOS, () -> {
                if (lifecycleDone.complete(null)) {
                    teardownFailureRecorded.set(true);
                }
            });
            try {
                applicationExecutor.execute(() -> {
                    CompletionStage<Void> discStage;
                    try {
                        discStage = endpoint.lifecycle().disconnected(retiredConnectionView, disconnectReason);
                    } catch (VirtualMachineError vme) {
                        throw vme;
                    } catch (Throwable thrown) {
                        teardownFailureRecorded.set(true);
                        discTimer.cancel();
                        lifecycleDone.complete(null);
                        return;
                    }
                    if (discStage == null) {
                        teardownFailureRecorded.set(true);
                        discTimer.cancel();
                        lifecycleDone.complete(null);
                        return;
                    }
                    discStage.whenComplete((_, err) -> {
                        if (err != null) {
                            teardownFailureRecorded.set(true);
                        }
                        discTimer.cancel();
                        lifecycleDone.complete(null);
                    });
                });
            } catch (RejectedExecutionException rejected) {
                discTimer.cancel();
                teardownFailureRecorded.set(true);
                lifecycleDone.complete(null);
            }
        });
    }

    /**
     * Completes transition into {@link SessionLifecycleState#CLOSED}, cancels any straggling timers,
     * notifies transport and server observers, and settles {@link #teardownFuture}.
     */
    private void finalizeClosed() {
        if (state == SessionLifecycleState.CLOSED) {
            return;
        }
        transitionState(SessionLifecycleState.CLOSED);
        cancelAllTimers();
        synchronized (actorLock) {
            actorQueue.clear();
            ingressChunks.clear();
            ingressQueuedBytes = 0;
            ingressWakeup = false;
            outboundWakeup = false;
            keepAliveWakeup = false;
            ackTickWakeup = false;
            terminalPending = false;
        }

        try {
            callbacks.onSessionClosed();
        } catch (Throwable ignored) {
            teardownFailureRecorded.set(true);
        }
        if (onFinalClosed != null) {
            onFinalClosed.run();
        }

        if (teardownFailureRecorded.get()) {
            teardownFuture.completeExceptionally(
                    failureFactory.create(HubFailure.Code.INTERNAL, "Hub session teardown encountered a failure."));
        } else {
            teardownFuture.complete(null);
        }
    }

    // -------------------------------------------------------------------------
    // Utility helpers & views
    // -------------------------------------------------------------------------

    /**
     * Updates both the actor-confined and volatile lifecycle states.
     *
     * @param nextState target lifecycle state
     */
    private void transitionState(SessionLifecycleState nextState) {
        this.state = nextState;
        this.visibleState = nextState;
    }

    /**
     * Sets the coalesced ingress wakeup flag so the actor continues draining buffered bytes.
     */
    private void scheduleIngressWakeup() {
        synchronized (actorLock) {
            ingressWakeup = true;
        }
    }

    /**
     * Builds a {@link TerminalHandoff.ServerClose} carrying the generic error Close frame if a body codec
     * has already been selected, or a {@link TerminalHandoff.SilentClose} otherwise.
     *
     * @param allowReconnect advisory reconnect hint on the wire Close message
     * @param allowFinalPollDrain whether Long Polling may retain the final sealed batch for one GET
     * @return terminal handoff directive
     */
    private TerminalHandoff buildErrorCloseHandoff(boolean allowReconnect, boolean allowFinalPollDrain) {
        if (!handshakeCompleted || activeBodyCodec == null) {
            return new TerminalHandoff.SilentClose(false);
        }
        Optional<FramedPayload> closeFrame = encodeCloseFrame(
                Optional.of(HubErrorMessages.CONNECTION_ERROR_CLOSE), allowReconnect);
        return new TerminalHandoff.ServerClose(closeFrame, false, allowFinalPollDrain);
    }

    /**
     * Encodes a Hub {@code Close} control message using the active body codec.
     *
     * @param error optional error string
     * @param allowReconnect advisory reconnect flag
     * @return encoded Close frame if encoding succeeded
     */
    private Optional<FramedPayload> encodeCloseFrame(Optional<String> error, boolean allowReconnect) {
        if (activeBodyCodec == null) {
            return Optional.empty();
        }
        WireEncodeResult encoded = WireEncoder.encode(activeBodyCodec, new WireMessage.Close(error, allowReconnect));
        if (encoded instanceof WireEncodeResult.Encoded ok) {
            return Optional.of(ok.payload());
        }
        return Optional.empty();
    }

    /**
     * Schedules a tracked monotonic timer on the borrowed scheduler, degrading gracefully if the scheduler
     * rejects scheduling.
     *
     * @param delayNanos positive delay in nanoseconds
     * @param action callback invoked on expiry
     * @return tracked timer handle
     */
    private TrackedTimer scheduleTimer(long delayNanos, Runnable action) {
        TrackedTimer timer = new TrackedTimer();
        long delay = Math.max(1L, delayNanos);
        try {
            ScheduledFuture<?> future = scheduler.schedule(() -> {
                if (timer.markFired()) {
                    action.run();
                }
            }, delay, TimeUnit.NANOSECONDS);
            timer.attach(future);
        } catch (RejectedExecutionException rejected) {
            timer.cancel();
            teardownFailureRecorded.set(true);
            triggerTerminal(
                    false,
                    Optional.of(failureFactory.create(HubFailure.Code.OVERLOADED, "Scheduler rejected timer.")),
                    new TerminalHandoff.SilentClose(false),
                    true);
        }
        return timer;
    }

    /**
     * Cancels a nullable tracked timer handle.
     *
     * @param timer timer handle to cancel, or {@code null}
     */
    private static void cancelTimer(TrackedTimer timer) {
        if (timer != null) {
            timer.cancel();
        }
    }

    /**
     * Cancels every protocol and operation timer owned directly by this session.
     */
    private void cancelAllTimers() {
        cancelTimer(handshakeTimer);
        handshakeTimer = null;
        cancelTimer(connectedTimer);
        connectedTimer = null;
        cancelTimer(keepAliveTimer);
        keepAliveTimer = null;
        cancelTimer(clientTimeoutTimer);
        clientTimeoutTimer = null;
        cancelTimer(uploadPauseTimer);
        uploadPauseTimer = null;
        cancelTimer(ackTickTimer);
        ackTickTimer = null;
    }

    /**
     * Constructs an immutable {@link HubCall} context for {@code owner} capturing {@code snapIdentity}
     * and wiring a call-scoped {@link HubConnection} whose {@code clients().invoke(...)} parks an
     * ordinary caller's active slot once.
     *
     * @param owner invocation owner
     * @param snapIdentity identity snapshot taken at authorization
     * @return immutable call context
     */
    private HubCall createHubCall(InvocationOwner owner, HubIdentity snapIdentity) {
        HubConnection callConnection = owner.streamingLane
                ? activeConnectionView
                : new SessionConnectionView(
                        directory.scopedClients(
                                () -> viewRetired,
                                () -> true,
                                () -> reserveCallerParkSlot(owner.ownerId)),
                        directory.scopedGroups(() -> viewRetired));

        return new SessionHubCall(
                callConnection,
                snapIdentity,
                owner.wireInvocationId,
                owner.headers,
                owner.cancellationSource.token());
    }

    /** One-shot caller-side park callback token bridging target admission back to this caller session. */
    private final class CallerParkToken implements ReverseCallParkToken {

        private final long callerOwnerId;
        private final AtomicBoolean settled = new AtomicBoolean(false);

        /**
         * Creates a park callback token for {@code callerOwnerId}.
         *
         * @param callerOwnerId ordinary caller invocation owner ID
         */
        private CallerParkToken(long callerOwnerId) {
            this.callerOwnerId = callerOwnerId;
        }

        /** Posts one-shot park commit to the caller session actor. */
        @Override
        public void onAdmitted() {
            if (settled.compareAndSet(false, true)) {
                enqueueEvent(() -> commitCallerPark(callerOwnerId));
            }
        }

        /** Posts one-shot provisional reservation unwind to the caller session actor. */
        @Override
        public void onRejected() {
            if (settled.compareAndSet(false, true)) {
                enqueueEvent(() -> unwindCallerParkReservation(callerOwnerId));
            }
        }
    }

    /** Scoped {@link HubConnection} implementation backed by this session. */
    private final class SessionConnectionView implements HubConnection {

        private final HubClients clients;
        private final HubGroups groups;

        /**
         * Creates a connection view exposing the supplied scoped {@link HubClients} and {@link HubGroups}.
         *
         * @param clients scoped clients facade
         * @param groups scoped groups facade
         */
        private SessionConnectionView(HubClients clients, HubGroups groups) {
            this.clients = clients;
            this.groups = groups;
        }

        /** Returns the canonical endpoint path. */
        @Override
        public String path() {
            return endpoint.path();
        }

        /** Returns the immutable logical connection identifier. */
        @Override
        public String connectionId() {
            return connectionId;
        }

        /** Returns the latest published principal for this logical connection. */
        @Override
        public HubIdentity identity() {
            return currentIdentity;
        }

        /** Returns the connection-wide cooperative abort cancellation token. */
        @Override
        public CancellationToken aborted() {
            return abortedSource.token();
        }

        /** Returns this view's scoped {@link HubClients} facade. */
        @Override
        public HubClients clients() {
            return clients;
        }

        /** Returns this view's scoped {@link HubGroups} facade. */
        @Override
        public HubGroups groups() {
            return groups;
        }

        /** Triggers idempotent explicit connection termination. */
        @Override
        public void abort() {
            enqueueEvent(HubSession.this::handleApplicationAbort);
        }

        /**
         * Returns a redacted diagnostic summary omitting connection ID and identity details.
         *
         * @return redacted connection summary
         */
        @Override
        public String toString() {
            return "HubConnection[path=" + endpoint.path() + ", retired=" + viewRetired + "]";
        }
    }

    /** Immutable per-invocation {@link HubCall} context delivered to authorization and handlers. */
    private record SessionHubCall(
            HubConnection connection,
            HubIdentity identity,
            Optional<String> invocationId,
            Map<String, String> headers,
            CancellationToken cancellation) implements HubCall {

        /**
         * Returns a redacted diagnostic summary omitting invocation IDs, headers, connection IDs,
         * and identity details per SR-API.
         *
         * @return redacted call summary
         */
        @Override
        public String toString() {
            return "HubCall[hasInvocationId=" + invocationId.isPresent()
                    + ", headers=" + headers.size()
                    + ", cancelled=" + cancellation.isCancelled() + "]";
        }
    }
}
