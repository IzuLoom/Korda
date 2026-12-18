package io.github.izuloom.korda.device.spring.internal;

import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.GatewayRelay;
import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.Verdict;
import io.github.izuloom.korda.device.spring.DeviceGateway;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Core server-side {@link DeviceGateway} implementation coordinating authenticated upgrades,
 * authoritative lease claims and manifest publications, local and remote worker dispatch,
 * multi-node {@link #receiveRelay(Lease, Dispatch)}, session heartbeats, disconnection and
 * graceful drain.
 */
public final class DispatchCoordinator implements DeviceGateway {

    /** Lease TTL in milliseconds claimed on register and renewed on Heartbeat (30 seconds). */
    public static final long LEASE_TTL_MS = 30_000L;

    /** Heartbeat interval advertised in Registered (10 seconds). */
    public static final long HEARTBEAT_MS = 10_000L;

    /** Maximum drain timeout in milliseconds (60 seconds). */
    private static final long MAX_DRAIN_MS = 60_000L;

    /** Per-subject concurrent call cap across connections per DEV-C01. */
    public static final int MAX_CALLS_PER_SUBJECT = 128;

    private final GatewayBindings bindings;
    private final RelayCoordinator relayCoordinator;
    private final RecoveryGate recoveryGate;
    private final Object lifecycleLock = new Object();
    private final ConcurrentHashMap<String, AcceptedAuth> acceptedConnections = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LiveSession> sessionsByConnectionId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingWorkerCall> workerWaiters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> activeCallsBySubject = new ConcurrentHashMap<>();

    private boolean draining;
    private CompletableFuture<Void> drainFuture;

    /**
     * Creates a default {@link DeviceGateway} coordinator bound to validated {@code bindings}.
     *
     * @param bindings validated immutable host bindings
     */
    public DispatchCoordinator(GatewayBindings bindings) {
        this(bindings, GatewayBindings::randomHex128);
    }

    /**
     * Creates a {@link DeviceGateway} coordinator with an injectable worker attempt ID generator
     * for deterministic DEV-D18 relay verification.
     *
     * @param bindings validated immutable host bindings
     * @param workerAttemptGenerator supplier producing 32-hex worker attempt IDs
     */
    public DispatchCoordinator(GatewayBindings bindings, Supplier<String> workerAttemptGenerator) {
        this.bindings = Objects.requireNonNull(bindings, "bindings");
        this.relayCoordinator = new RelayCoordinator(bindings, workerAttemptGenerator);
        this.recoveryGate = new RecoveryGate(bindings);
    }

    /**
     * Returns the server-side recovery and transfer control gate used by {@link SessionHandler}.
     *
     * @return recovery gate
     */
    public RecoveryGate recoveryGate() {
        return recoveryGate;
    }

    /**
     * Authenticates handshake proof without creating any lease, closes {@code proof} after
     * authentication settles, and stores a short-lived pending acceptance bound to
     * {@code proof.transportId()}.
     *
     * @param proof short-lived handshake evidence
     * @return stage resolving to the authenticated {@link Principal}
     */
    @Override
    public CompletionStage<Principal> accept(Evidence proof) {
        Objects.requireNonNull(proof, "proof");
        synchronized (lifecycleLock) {
            if (draining) {
                proof.close();
                return CompletableFuture.failedFuture(new DeviceException(
                        new Problem("CLOSED", "Gateway is draining", false, 0L, "local")));
            }
        }
        String connId = proof.transportId();
        CompletionStage<Principal> authStage;
        try {
            authStage = bindings.authenticator().authenticate(proof);
        } catch (Throwable ex) {
            proof.close();
            return CompletableFuture.failedFuture(toSafeException(ex, "AUTH_FAILED", "local"));
        }
        if (authStage == null) {
            proof.close();
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("AUTH_FAILED", "Authenticator returned null stage", false, 0L, "local")));
        }
        return authStage.handle((principal, err) -> {
            proof.close();
            if (err != null) {
                throw toSafeException(unwrap(err), "AUTH_FAILED", "local");
            }
            long now = bindings.clock().millis();
            if (principal == null || principal.validUntilMs() <= now) {
                throw new DeviceException(new Problem("AUTH_FAILED", "Invalid or expired principal", false, 0L, "local"));
            }
            AcceptedAuth pending = new AcceptedAuth(connId, principal, now + HandshakeGuard.TICKET_TTL_MS);
            if (acceptedConnections.putIfAbsent(connId, pending) != null) {
                throw new DeviceException(new Problem("PROTOCOL", "Duplicate connection identifier", false, 0L, "local"));
            }
            return principal;
        });
    }

    /**
     * Verifies pending acceptance for {@code connectionId}, authorizes all manifest capabilities,
     * claims an authoritative lease, and publishes the manifest to {@code ServiceCatalog}.
     * On publication failure, conditionally releases only the claimed lease.
     *
     * @param owner authenticated principal matching the accepted connection
     * @param manifest endpoint capability manifest to advertise
     * @param connectionId accepted connection identifier
     * @return stage resolving to the claimed and published {@link Lease}
     */
    @Override
    public CompletionStage<Lease> register(Principal owner, Manifest manifest, String connectionId) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(manifest, "manifest");
        EnvelopeCodec.requirePlainId(connectionId, "connectionId");
        synchronized (lifecycleLock) {
            if (draining) {
                return CompletableFuture.failedFuture(new DeviceException(
                        new Problem("CLOSED", "Gateway is draining", false, 0L, "local")));
            }
        }
        AcceptedAuth accepted = acceptedConnections.remove(connectionId);
        long now = bindings.clock().millis();
        if (accepted == null
                || accepted.expiresMs <= now
                || !accepted.principal.equals(owner)
                || owner.validUntilMs() <= now) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("ACCESS_DENIED", "Unauthenticated or mismatched registration", false, 0L, "local")));
        }
        if (sessionsByConnectionId.containsKey(connectionId)) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("PROTOCOL", "Connection ID already registered", false, 0L, "local")));
        }

        // Validate every advertised capability with the host authorizer before claiming a lease.
        CompletableFuture<Void> capabilityCheck = CompletableFuture.completedFuture(null);
        for (Capability cap : manifest.methods()) {
            CallOptions regCheckOpts = new CallOptions(
                    "reg-" + connectionId,
                    "reg-" + connectionId,
                    Math.min(now + 5_000L, owner.validUntilMs()),
                    "reg",
                    "register");
            String digest = EnvelopeCodec.dispatchDigest(
                    owner.subject(), manifest.instance(), cap, "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            capabilityCheck = capabilityCheck.thenCompose(ignored ->
                    bindings.authorizer().decide(owner, cap, manifest.instance(), regCheckOpts, digest)
                            .thenAccept(dec -> {
                                if (dec == null
                                        || dec.verdict() != Verdict.ALLOW
                                        || dec.expiresMs() <= bindings.clock().millis()) {
                                    throw new DeviceException(new Problem(
                                            "ACCESS_DENIED", "Advertised capability is not authorized", false, 0L, "local"));
                                }
                            }));
        }

        return capabilityCheck
                .thenCompose(ignored -> bindings.registry().claim(
                        owner.tenant(), manifest.instance(), bindings.nodeId(), connectionId, LEASE_TTL_MS))
                .thenCompose(lease -> {
                    if (lease == null) {
                        return CompletableFuture.failedFuture(new DeviceException(
                                new Problem("INTERNAL", "Registry returned null lease", false, 0L, "local")));
                    }
                    return bindings.catalog().publish(owner, lease, manifest)
                            .handle((ignored, pubErr) -> new PublishOutcome(lease, pubErr))
                            .thenCompose(outcome -> {
                                if (outcome.error != null) {
                                    return bindings.registry().releaseIfOwner(owner.tenant(), outcome.lease)
                                            .handle((rel, relErr) -> {
                                                throw toSafeException(unwrap(outcome.error), "ACCESS_DENIED", "local");
                                            });
                                }
                                LiveSession session = new LiveSession(connectionId, owner, lease, manifest);
                                sessionsByConnectionId.put(connectionId, session);
                                return CompletableFuture.completedFuture(lease);
                            });
                });
    }

    /**
     * Attaches a live WebSocket writer and negotiated frame limit to a registered session.
     *
     * @param connectionId registered connection ID
     * @param writer per-session serialized writer
     * @param negotiatedMaxBytes negotiated UTF-8 envelope limit
     */
    public void attachSessionTransport(String connectionId, SerialWriter writer, int negotiatedMaxBytes) {
        LiveSession session = sessionsByConnectionId.get(connectionId);
        if (session != null) {
            session.writer = writer;
            session.negotiatedMaxBytes = negotiatedMaxBytes;
        }
    }

    /**
     * Processes a host-initiated typed {@link DeviceClient#call}, resolving the principal from
     * {@code options.grantRef()}, authorizing, checking ownership, and dispatching locally or via
     * single-hop multi-node relay.
     *
     * @param <I> input type
     * @param <O> output type
     * @param target resolved target endpoint
     * @param method method definition
     * @param input typed input object
     * @param options call options carrying opaque host {@code grantRef}
     * @return call handle observing decoded result, coalesced progress and cancellation
     */
    @Override
    public <I, O> CallHandle<O> call(Endpoint target, Method<I, O> method, I input, CallOptions options) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(options, "options");
        synchronized (lifecycleLock) {
            if (draining) {
                return failedTypedHandle(options, new Problem("CLOSED", "Gateway is draining", false, 0L, options.traceId()));
            }
        }
        long now = bindings.clock().millis();
        if (options.deadlineMs() <= now) {
            return failedTypedHandle(options, new Problem("DEADLINE_EXCEEDED", "Deadline already expired", false, 0L, options.traceId()));
        }
        byte[] inputBytes;
        try {
            inputBytes = method.inputCodec().encode(input);
            if (inputBytes == null) {
                throw new IllegalArgumentException("Input codec returned null");
            }
            EnvelopeCodec.validateDecodedJsonPayload(inputBytes);
        } catch (Throwable ex) {
            return failedTypedHandle(options, new Problem("INVALID_ARGUMENT", "Input encoding failed", false, 0L, options.traceId()));
        }

        CompletableFuture<O> resultFuture = new CompletableFuture<>();
        AtomicReference<GatewayRelay.Forward> forwardRef = new AtomicReference<>();
        CompletionStage<GatewayRelay.Forward> forwardStage = bindings.authenticator()
                .resolve(options.grantRef(), target, method.capability())
                .thenCompose(principal -> {
                    long cur = bindings.clock().millis();
                    if (principal == null || principal.validUntilMs() <= cur) {
                        return CompletableFuture.<GatewayRelay.Forward>failedFuture(new DeviceException(
                                new Problem("ACCESS_DENIED", "Grant expired or invalid", false, 0L, options.traceId())));
                    }
                    String digest = EnvelopeCodec.dispatchDigest(principal.subject(), target, method.capability(), inputBytes);
                    Dispatch dispatch = new Dispatch(
                            principal, target, method.capability(), options, digest, inputBytes, 0);
                    return dispatchIngress(dispatch);
                });

        RelayCoordinator.OrderedForward proxyForward = new RelayCoordinator.OrderedForward(
                options.requestId(),
                method.cancellable(),
                options.traceId(),
                bindings.workers(),
                reason -> {
                    GatewayRelay.Forward f = forwardRef.get();
                    if (f == null) {
                        return CompletableFuture.completedFuture(new CancelAck(options.requestId(), CancelState.UNKNOWN));
                    }
                    return f.cancel(reason);
                });

        forwardStage.whenComplete((forward, err) -> {
            if (err != null) {
                DeviceException de = toSafeException(unwrap(err), "ACCESS_DENIED", options.traceId());
                proxyForward.failBeforeAccept(de);
                resultFuture.completeExceptionally(de);
                return;
            }
            forwardRef.set(forward);
            forward.progress().subscribe(new Flow.Subscriber<>() {
                /** Requests unbounded progress samples for proxy forwarding. */
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                /** Forwards progress samples to the caller's coalescing publisher. */
                @Override
                public void onNext(Progress item) {
                    proxyForward.offerProgress(item);
                }

                /** Ignores progress stream errors because result() governs terminal state. */
                @Override
                public void onError(Throwable throwable) {}

                /** Ignores progress stream completion. */
                @Override
                public void onComplete() {}
            });
            forward.accepted().whenComplete((ignored, accErr) -> {
                if (accErr == null) {
                    proxyForward.markAccepted();
                }
            });
            forward.result().whenComplete((dr, resErr) -> {
                if (resErr != null) {
                    DeviceException de = toSafeException(unwrap(resErr), "UNKNOWN", options.traceId());
                    resultFuture.completeExceptionally(de);
                    return;
                }
                if (dr.failure().isPresent()) {
                    resultFuture.completeExceptionally(new DeviceException(dr.failure().get()));
                    return;
                }
                try {
                    O decoded = method.outputCodec().decode(dr.output().orElseThrow());
                    if (decoded == null) {
                        throw new IllegalArgumentException("Output codec returned null");
                    }
                    resultFuture.complete(decoded);
                } catch (Throwable decodeErr) {
                    resultFuture.completeExceptionally(new DeviceException(
                            new Problem("INTERNAL", "Output decode failed", false, 0L, options.traceId())));
                }
            });
        });

        return new CallHandle<>() {
            /** Returns the decoded typed result stage. */
            @Override
            public CompletionStage<O> result() {
                return resultFuture.minimalCompletionStage();
            }

            /** Returns the coalescing progress publisher. */
            @Override
            public Flow.Publisher<Progress> progress() {
                return proxyForward.progress();
            }

            /** Requests authorized cancellation on the active forward handle. */
            @Override
            public CompletionStage<CancelAck> cancel(String reason) {
                return proxyForward.cancel(reason);
            }
        };
    }

    /**
     * Trusted cluster receiver entry point handling an authenticated single-hop relayed
     * {@link Dispatch} ({@code hops == 1}) owned by this gateway node.
     *
     * @param owner authoritative owner lease resolved for the target endpoint
     * @param request verified relayed dispatch carrying {@code hops == 1}
     * @return ordered {@link GatewayRelay.Forward} handle
     */
    @Override
    public GatewayRelay.Forward receiveRelay(Lease owner, Dispatch request) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(request, "request");
        String traceId = request.options().traceId();
        synchronized (lifecycleLock) {
            if (draining) {
                return relayCoordinator.failedForward(request.options().requestId(),
                        new DeviceException(new Problem("CLOSED", "Gateway is draining", false, 0L, traceId)));
            }
        }
        if (!bindings.multiNode()) {
            return relayCoordinator.failedForward(request.options().requestId(),
                    new DeviceException(new Problem("ACCESS_DENIED", "Multi-node relay is disabled", false, 0L, traceId)));
        }
        if (request.hops() != 1) {
            return relayCoordinator.failedForward(request.options().requestId(),
                    new DeviceException(new Problem("STALE_ROUTE", "Relayed dispatch must have hops=1", true, 1_000L, traceId)));
        }
        if (!bindings.nodeId().equals(owner.node()) || !owner.instance().equals(request.target())) {
            return relayCoordinator.failedForward(request.options().requestId(),
                    new DeviceException(new Problem("STALE_ROUTE", "Target lease is not owned by this node", true, 1_000L, traceId)));
        }
        return executeOnOwner(owner, request);
    }

    /**
     * Handles an inbound connector-initiated {@code Invoke} ({@code direction="up"}) received by
     * {@link SessionHandler}, routing locally or forwarding once over {@link GatewayRelay}.
     *
     * @param connectionId presenting connection ID
     * @param frame decoded invoke frame
     */
    public void handleInboundUpInvoke(String connectionId, EnvelopeCodec.InvokeFrame frame) {
        LiveSession originSession = sessionsByConnectionId.get(connectionId);
        if (originSession == null
                || !originSession.lease.connectionId().equals(frame.connectionId())
                || originSession.lease.epoch() != frame.epoch()) {
            return;
        }
        if (!"up".equals(frame.direction())) {
            sendErrorFrame(originSession, "up", frame.requestId(),
                    new Problem("PROTOCOL", "Expected up direction on connector Invoke", false, 0L, frame.traceId()));
            return;
        }
        // Look up target capability from the target's live session or local services manifest,
        // or synthesize the requested capability after resolving grant.
        Capability cap = resolveTargetCapability(frame);
        if (cap == null) {
            sendErrorFrame(originSession, "up", frame.requestId(),
                    new Problem("UNSUPPORTED", "Requested method is not available", false, 0L, frame.traceId()));
            return;
        }
        CallOptions opts = new CallOptions(
                frame.requestId(), frame.idempotencyKey(), frame.deadlineMs(), frame.traceId(), frame.grantRef());
        bindings.authenticator().resolve(frame.grantRef(), frame.target(), cap).whenComplete((principal, err) -> {
            if (err != null || principal == null || principal.validUntilMs() <= bindings.clock().millis()) {
                sendErrorFrame(originSession, "up", frame.requestId(),
                        new Problem("ACCESS_DENIED", "Grant verification failed", false, 0L, frame.traceId()));
                return;
            }
            if (!principal.tenant().equals(originSession.principal.tenant())) {
                sendErrorFrame(originSession, "up", frame.requestId(),
                        new Problem("ACCESS_DENIED", "Cross-tenant invocation forbidden", false, 0L, frame.traceId()));
                return;
            }
            String digest = EnvelopeCodec.dispatchDigest(principal.subject(), frame.target(), cap, frame.payload());
            Dispatch dispatch = new Dispatch(principal, frame.target(), cap, opts, digest, frame.payload(), 0);
            dispatchIngress(dispatch).whenComplete((forward, fErr) -> {
                if (fErr != null) {
                    DeviceException de = toSafeException(unwrap(fErr), "ACCESS_DENIED", frame.traceId());
                    sendErrorFrame(originSession, "up", frame.requestId(), de.problem());
                    return;
                }
                originSession.activeUpForwards.put(frame.requestId(), forward);
                forward.accepted().whenComplete((ignored, accErr) -> {
                    if (accErr == null) {
                        sendAcceptedFrame(originSession, "up", frame.requestId());
                    }
                });
                forward.progress().subscribe(new Flow.Subscriber<>() {
                    /** Requests unbounded progress samples. */
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(Long.MAX_VALUE);
                    }

                    /** Emits translated Progress frame back to originating caller session. */
                    @Override
                    public void onNext(Progress item) {
                        SerialWriter w = originSession.writer;
                        if (w != null) {
                            byte[] bytes = EnvelopeCodec.encodeProgress(new EnvelopeCodec.ProgressFrame(
                                    EnvelopeCodec.WIRE_VERSION,
                                    originSession.lease.connectionId(),
                                    originSession.lease.epoch(),
                                    "up",
                                    frame.requestId(),
                                    item));
                            if (bytes.length <= originSession.negotiatedMaxBytes) {
                                w.offerProgress(originSession.connectionId + ":" + frame.requestId(), bytes);
                            }
                        }
                    }

                    /** Ignores progress error. */
                    @Override
                    public void onError(Throwable throwable) {}

                    /** Ignores progress completion. */
                    @Override
                    public void onComplete() {}
                });
                forward.result().whenComplete((dr, rErr) -> {
                    originSession.activeUpForwards.remove(frame.requestId(), forward);
                    if (rErr != null) {
                        DeviceException de = toSafeException(unwrap(rErr), "UNKNOWN", frame.traceId());
                        sendErrorFrame(originSession, "up", frame.requestId(), de.problem());
                        return;
                    }
                    if (dr.output().isPresent()) {
                        sendResultFrame(originSession, "up", frame.requestId(), dr.output().get(), frame.traceId());
                    } else {
                        Problem p = dr.failure().orElseGet(() ->
                                new Problem("INTERNAL", "Dispatch failed", false, 0L, frame.traceId()));
                        sendErrorFrame(originSession, "up", frame.requestId(), p);
                    }
                });
            });
        });
    }

    /**
     * Handles an inbound connector {@code Cancel} frame for an active up-call.
     *
     * @param connectionId presenting connection ID
     * @param frame decoded cancel frame
     */
    public void handleInboundUpCancel(String connectionId, EnvelopeCodec.CancelFrame frame) {
        LiveSession originSession = sessionsByConnectionId.get(connectionId);
        if (originSession == null
                || !originSession.lease.connectionId().equals(frame.connectionId())
                || originSession.lease.epoch() != frame.epoch()) {
            return;
        }
        GatewayRelay.Forward forward = originSession.activeUpForwards.get(frame.requestId());
        if (forward == null) {
            sendCancelAckFrame(originSession, "up", frame.requestId(), CancelState.UNKNOWN);
            return;
        }
        forward.cancel(frame.reason()).whenComplete((ack, err) -> {
            CancelState state = (err != null || ack == null) ? CancelState.UNKNOWN : ack.state();
            sendCancelAckFrame(originSession, "up", frame.requestId(), state);
        });
    }

    /** Routes inbound worker Accepted/Result/Error/Progress/CancelAck frames to pending worker calls. */
    public void handleWorkerFrame(String connectionId, EnvelopeCodec.WireFrame frame) {
        LiveSession workerSession = sessionsByConnectionId.get(connectionId);
        if (workerSession == null) {
            return;
        }
        switch (frame) {
            case EnvelopeCodec.AcceptedFrame acc -> {
                if ("down".equals(acc.direction()) && workerSession.matches(acc.connectionId(), acc.epoch())) {
                    PendingWorkerCall call = workerWaiters.get(workerKey(acc.connectionId(), acc.epoch(), acc.requestId()));
                    if (call != null) {
                        call.workerAccepted.set(true);
                    }
                }
            }
            case EnvelopeCodec.ProgressFrame prog -> {
                if ("down".equals(prog.direction()) && workerSession.matches(prog.connectionId(), prog.epoch())) {
                    PendingWorkerCall call = workerWaiters.get(workerKey(prog.connectionId(), prog.epoch(), prog.requestId()));
                    if (call != null) {
                        Progress translated = RelayCoordinator.translateProgress(
                                prog.progress(), call.workerRequestId, call.original.options().requestId());
                        call.forward.offerProgress(translated);
                    }
                }
            }
            case EnvelopeCodec.ResultFrame res -> {
                if ("down".equals(res.direction()) && workerSession.matches(res.connectionId(), res.epoch())) {
                    String wk = workerKey(res.connectionId(), res.epoch(), res.requestId());
                    PendingWorkerCall call = workerWaiters.get(wk);
                    if (call != null && workerWaiters.remove(wk, call)) {
                        call.cancelTimer();
                        releaseSubjectQuota(call.original.caller());
                        call.forward.completeResult(new DispatchResult(Optional.of(res.payload()), Optional.empty()));
                    }
                }
            }
            case EnvelopeCodec.ErrorFrame err -> {
                if ("down".equals(err.direction()) && workerSession.matches(err.connectionId(), err.epoch())) {
                    String wk = workerKey(err.connectionId(), err.epoch(), err.requestId());
                    PendingWorkerCall call = workerWaiters.get(wk);
                    if (call != null && workerWaiters.remove(wk, call)) {
                        call.cancelTimer();
                        releaseSubjectQuota(call.original.caller());
                        call.forward.completeResult(new DispatchResult(Optional.empty(), Optional.of(err.problem())));
                    }
                }
            }
            case EnvelopeCodec.CancelAckFrame cack -> {
                if ("down".equals(cack.direction()) && workerSession.matches(cack.connectionId(), cack.epoch())) {
                    PendingWorkerCall call = workerWaiters.get(workerKey(cack.connectionId(), cack.epoch(), cack.requestId()));
                    if (call != null) {
                        call.completeWorkerCancelAck(new CancelAck(call.original.options().requestId(), cack.state()));
                    }
                }
            }
            default -> {
                // Other frame kinds are dispatched directly by SessionHandler.
            }
        }
    }

    /**
     * Renews an active session lease on a valid business {@code Heartbeat} and returns the encoded
     * {@code Heartbeat} renewal response with paired {@code ownerNode} and {@code ownerExpiresMs}.
     *
     * @param connectionId active connection ID
     * @param hb decoded heartbeat request
     * @return stage resolving to encoded Heartbeat echo bytes
     */
    public CompletionStage<byte[]> handleHeartbeat(String connectionId, EnvelopeCodec.HeartbeatFrame hb) {
        LiveSession session = sessionsByConnectionId.get(connectionId);
        if (session == null || !session.matches(hb.connectionId(), hb.epoch())) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("STALE_ROUTE", "Unknown or stale heartbeat session", true, 1_000L, "local")));
        }
        return bindings.registry().renew(session.principal.tenant(), session.lease, LEASE_TTL_MS)
                .thenApply(renewed -> {
                    session.lease = renewed;
                    return EnvelopeCodec.encodeHeartbeat(new EnvelopeCodec.HeartbeatFrame(
                            EnvelopeCodec.WIRE_VERSION,
                            renewed.connectionId(),
                            renewed.epoch(),
                            hb.revision(),
                            hb.load(),
                            hb.nonce(),
                            Optional.of(LEASE_TTL_MS),
                            Optional.of(renewed.node()),
                            Optional.of(renewed.expiresMs())));
                });
    }

    /**
     * Returns the live session record for {@code connectionId}, or {@code null} if disconnected.
     *
     * @param connectionId connection ID
     * @return live session or {@code null}
     */
    public LiveSession liveSession(String connectionId) {
        return sessionsByConnectionId.get(connectionId);
    }

    /**
     * Idempotently disconnects {@code connectionId}, sealing admission, reconciling waiters with
     * {@code UNKNOWN}, withdrawing only its matching catalog publication, and conditionally
     * releasing only its matching lease.
     *
     * @param connectionId connection identifier to disconnect
     * @return stage completing once cleanup finishes
     */
    @Override
    public CompletionStage<Void> disconnect(String connectionId) {
        EnvelopeCodec.requirePlainId(connectionId, "connectionId");
        acceptedConnections.remove(connectionId);
        LiveSession session = sessionsByConnectionId.remove(connectionId);
        if (session == null) {
            return CompletableFuture.completedFuture(null);
        }
        SerialWriter w = session.writer;
        if (w != null) {
            w.close(new IllegalStateException("Session disconnected"));
        }
        failWorkerWaitersForConnection(session.connectionId, session.lease.epoch());
        String tenant = session.principal.tenant();
        Lease lease = session.lease;
        return bindings.catalog().withdraw(tenant, lease)
                .handle((ignored, err) -> null)
                .thenCompose(ignored -> bindings.registry().releaseIfOwner(tenant, lease))
                .handle((ignored, err) -> null);
    }

    /**
     * Seals new gateway admissions, awaits active traffic up to {@code grace}, disconnects and
     * withdraws all local sessions, and returns one stable shared stage across calls.
     *
     * @param grace drain ceiling in {@code 0..60000} whole milliseconds
     * @return shared drain completion stage
     */
    @Override
    public CompletionStage<Void> drain(Duration grace) {
        Objects.requireNonNull(grace, "grace");
        if (grace.isNegative() || grace.toMillis() > MAX_DRAIN_MS || (grace.toNanosPart() % 1_000_000) != 0) {
            throw new IllegalArgumentException("drain grace must be 0..60000 whole milliseconds");
        }
        CompletableFuture<Void> shared;
        synchronized (lifecycleLock) {
            if (drainFuture != null) {
                return drainFuture.minimalCompletionStage();
            }
            draining = true;
            drainFuture = new CompletableFuture<>();
            shared = drainFuture;
        }
        acceptedConnections.clear();
        List<String> connIds = new ArrayList<>(sessionsByConnectionId.keySet());
        CompletableFuture<?>[] disconnects = connIds.stream()
                .map(id -> disconnect(id).toCompletableFuture())
                .toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(disconnects).whenComplete((ignored, err) -> {
            if (err != null) {
                shared.completeExceptionally(toSafeException(unwrap(err), "INTERNAL", "local"));
            } else {
                shared.complete(null);
            }
        });
        return shared.minimalCompletionStage();
    }

    /** Routes a validated ingress dispatch (hops=0) to local owner or remote node via single relay. */
    private CompletionStage<GatewayRelay.Forward> dispatchIngress(Dispatch dispatch) {
        String traceId = dispatch.options().traceId();
        return bindings.registry().ownerOf(dispatch.caller().tenant(), dispatch.target())
                .thenApply(ownerOpt -> {
                    long now = bindings.clock().millis();
                    if (ownerOpt.isEmpty() || ownerOpt.get().expiresMs() <= now) {
                        throw new DeviceException(new Problem("OFFLINE", "Target instance is offline", true, 1_000L, traceId));
                    }
                    Lease owner = ownerOpt.get();
                    if (bindings.nodeId().equals(owner.node())) {
                        return executeOnOwner(owner, dispatch);
                    }
                    return relayCoordinator.forwardOnce(owner, dispatch);
                });
    }

    /** Executes authoritative decision, reservation, and local/worker delivery on the owning node. */
    private GatewayRelay.Forward executeOnOwner(Lease owner, Dispatch request) {
        String traceId = request.options().traceId();
        String expectedDigest = EnvelopeCodec.dispatchDigest(
                request.caller().subject(), request.target(), request.method(), request.input());
        if (!expectedDigest.equals(request.digest())) {
            return relayCoordinator.failedForward(request.options().requestId(),
                    new DeviceException(new Problem("INVALID_ARGUMENT", "Dispatch digest mismatch", false, 0L, traceId)));
        }
        if (!tryAcquireSubjectQuota(request.caller())) {
            return relayCoordinator.failedForward(request.options().requestId(),
                    new DeviceException(new Problem("BUSY", "Per-subject concurrency limit reached", true, 1_000L, traceId)));
        }

        AtomicReference<PendingWorkerCall> workerCallRef = new AtomicReference<>();
        AtomicBoolean localCancelFlag = new AtomicBoolean();
        RelayCoordinator.OrderedForward forward = new RelayCoordinator.OrderedForward(
                request.options().requestId(),
                request.method().cancellable(),
                traceId,
                bindings.workers(),
                reason -> authorizeAndCancel(request, owner, workerCallRef.get(), localCancelFlag, reason));

        bindings.workers().execute(() -> runOwnerPipeline(owner, request, forward, workerCallRef, localCancelFlag));
        return forward;
    }

    /** Runs owner-side grant re-resolution, decision, reservation and local/worker dispatch. */
    private void runOwnerPipeline(
            Lease owner,
            Dispatch request,
            RelayCoordinator.OrderedForward forward,
            AtomicReference<PendingWorkerCall> workerCallRef,
            AtomicBoolean localCancelFlag) {
        String traceId = request.options().traceId();
        boolean quotaHeld = true;
        try {
            long now = bindings.clock().millis();
            if (request.options().deadlineMs() <= now || owner.expiresMs() <= now) {
                forward.failBeforeAccept(new DeviceException(
                        new Problem("DEADLINE_EXCEEDED", "Dispatch deadline or lease expired", false, 0L, traceId)));
                return;
            }
            Principal resolved = bindings.authenticator()
                    .resolve(request.options().grantRef(), request.target(), request.method())
                    .toCompletableFuture()
                    .join();
            now = bindings.clock().millis();
            if (resolved == null
                    || resolved.validUntilMs() <= now
                    || !resolved.tenant().equals(request.caller().tenant())
                    || !resolved.subject().equals(request.caller().subject())
                    || resolved.revocationVersion() != request.caller().revocationVersion()) {
                forward.failBeforeAccept(new DeviceException(
                        new Problem("ACCESS_DENIED", "Grant principal mismatch or revoked", false, 0L, traceId)));
                return;
            }
            Optional<Lease> currentOwnerOpt = bindings.registry()
                    .ownerOf(resolved.tenant(), request.target())
                    .toCompletableFuture()
                    .join();
            if (currentOwnerOpt.isEmpty() || !sameLease(currentOwnerOpt.get(), owner)) {
                forward.failBeforeAccept(new DeviceException(
                        new Problem("STALE_ROUTE", "Lease ownership changed prior to reservation", true, 1_000L, traceId)));
                return;
            }
            Decision decision = bindings.authorizer()
                    .decide(resolved, request.method(), request.target(), request.options(), request.digest())
                    .toCompletableFuture()
                    .join();
            now = bindings.clock().millis();
            if (decision == null || decision.expiresMs() <= now) {
                forward.failBeforeAccept(new DeviceException(
                        new Problem("ACCESS_DENIED", "Authorization denied or expired", false, 0L, traceId)));
                return;
            }
            if (decision.verdict() == Verdict.APPROVAL_REQUIRED) {
                forward.failBeforeAccept(new DeviceException(
                        new Problem("APPROVAL_REQUIRED", "Approval required before dispatch", false, 0L, traceId)));
                return;
            }
            if (decision.verdict() != Verdict.ALLOW) {
                forward.failBeforeAccept(new DeviceException(
                        new Problem("ACCESS_DENIED", "Authorization denied", false, 0L, traceId)));
                return;
            }
            Reservation reservation = bindings.journal().reserve(owner, request).toCompletableFuture().join();
            if (reservation == null || !request.digest().equals(reservation.digest())) {
                forward.failBeforeAccept(new DeviceException(
                        new Problem("IDEMPOTENCY_CONFLICT", "Reservation digest mismatch", false, 0L, traceId)));
                return;
            }
            if (reservation.state() == Reservation.State.COMPLETE) {
                forward.markAccepted();
                forward.completeResult(reservation.previous().orElseGet(() -> new DispatchResult(
                        Optional.empty(),
                        Optional.of(new Problem("UNKNOWN", "Stored result unavailable", false, 0L, traceId)))));
                return;
            }
            if (reservation.state() == Reservation.State.IN_FLIGHT) {
                forward.markAccepted();
                relayCoordinator.observeUntilComplete(request, forward);
                return;
            }

            // State is NEW: check gateway-local service vs remote worker session.
            if (bindings.localEndpoint().equals(request.target())) {
                forward.markAccepted();
                Boolean consumed = bindings.journal().consume(reservation, owner, decision).toCompletableFuture().join();
                if (!Boolean.TRUE.equals(consumed)) {
                    relayCoordinator.observeUntilComplete(request, forward);
                    return;
                }
                InvocationContext ctx = new InvocationContext(
                        request.target(), resolved, request.options(), owner.epoch(),
                        localCancelFlag::get,
                        progress -> {
                            forward.offerProgress(progress);
                            return true;
                        });
                quotaHeld = false;
                bindings.services().invoke(request.method(), ctx, request.input()).whenComplete((out, err) -> {
                    try {
                        DispatchResult dr = err != null
                                ? new DispatchResult(Optional.empty(), Optional.of(toSafeException(unwrap(err), "INTERNAL", traceId).problem()))
                                : new DispatchResult(Optional.of(out), Optional.empty());
                        bindings.journal().complete(reservation, dr).toCompletableFuture().join();
                        forward.completeResult(dr);
                    } catch (Throwable completeErr) {
                        forward.completeResult(new DispatchResult(
                                Optional.empty(),
                                Optional.of(new Problem("UNKNOWN", "Terminal commit failed", false, 0L, traceId))));
                    } finally {
                        releaseSubjectQuota(request.caller());
                    }
                });
                return;
            }

            // Remote connected worker on this owner node.
            LiveSession workerSession = sessionsByConnectionId.get(owner.connectionId());
            if (workerSession == null || !workerSession.matches(owner.connectionId(), owner.epoch()) || workerSession.writer == null) {
                Problem offline = new Problem("OFFLINE", "Worker session disconnected", true, 1_000L, traceId);
                settlePreConsumeRejection(reservation, owner, request, offline, forward);
                return;
            }
            String workerAttemptId = relayCoordinator.nextWorkerAttemptId(request.options().requestId());
            CallOptions workerOpts;
            try {
                workerOpts = bindings.authorizer()
                        .issueDownstream(request, owner, reservation, decision, workerAttemptId)
                        .toCompletableFuture()
                        .join();
                relayCoordinator.verifyDownstreamOptions(request, owner, decision, workerAttemptId, workerOpts);
            } catch (Throwable issueErr) {
                Problem denied = toSafeException(unwrap(issueErr), "ACCESS_DENIED", traceId).problem();
                settlePreConsumeRejection(reservation, owner, request, denied, forward);
                return;
            }
            byte[] invokeFrame = EnvelopeCodec.encodeInvoke(new EnvelopeCodec.InvokeFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    owner.connectionId(),
                    owner.epoch(),
                    "down",
                    workerAttemptId,
                    request.target(),
                    request.method().service(),
                    request.method().methodId(),
                    request.method().version(),
                    workerOpts.deadlineMs(),
                    workerOpts.idempotencyKey(),
                    workerOpts.traceId(),
                    workerOpts.grantRef(),
                    request.input()));
            if (invokeFrame.length > workerSession.negotiatedMaxBytes) {
                Problem tooBig = new Problem("INVALID_ARGUMENT", "Invoke exceeds worker negotiated maxBytes", false, 0L, traceId);
                settlePreConsumeRejection(reservation, owner, request, tooBig, forward);
                return;
            }

            // Install worker waiter W BEFORE sending Invoke to worker!
            String wk = workerKey(owner.connectionId(), owner.epoch(), workerAttemptId);
            PendingWorkerCall workerCall = new PendingWorkerCall(
                    wk, owner, request, workerAttemptId, workerSession, forward);
            if (workerWaiters.putIfAbsent(wk, workerCall) != null) {
                Problem dup = new Problem("INTERNAL", "Duplicate worker attempt ID", false, 0L, traceId);
                settlePreConsumeRejection(reservation, owner, request, dup, forward);
                return;
            }
            workerCallRef.set(workerCall);
            long waitMs = Math.max(1L, Math.min(workerOpts.deadlineMs() - bindings.clock().millis(), 60_000L));
            workerCall.timeout = bindings.timers().schedule(() -> onWorkerTimeout(workerCall), waitMs, TimeUnit.MILLISECONDS);
            forward.markAccepted();
            quotaHeld = false;

            CompletionStage<Void> writeStage = workerSession.writer.enqueueOrdinary(invokeFrame);
            if (writeStage == null) {
                if (workerWaiters.remove(wk, workerCall)) {
                    workerCall.cancelTimer();
                    releaseSubjectQuota(request.caller());
                    Problem busy = new Problem("BUSY", "Worker outbound queue saturated", true, 1_000L, traceId);
                    settlePreConsumeRejection(reservation, owner, request, busy, forward);
                }
                return;
            }
            writeStage.whenComplete((ignored, wErr) -> {
                if (wErr != null && workerWaiters.remove(wk, workerCall)) {
                    workerCall.cancelTimer();
                    releaseSubjectQuota(request.caller());
                    forward.failAfterAccept(new DeviceException(
                            new Problem("UNKNOWN", "Worker invoke write aborted", false, 0L, traceId)));
                }
            });
        } catch (Throwable ex) {
            forward.failBeforeAccept(toSafeException(unwrap(ex), "INTERNAL", traceId));
        } finally {
            if (quotaHeld) {
                releaseSubjectQuota(request.caller());
            }
        }
    }

    /** Races rejectBeforeConsume against worker consume, reloading via observe on CAS loss. */
    private void settlePreConsumeRejection(
            Reservation reservation,
            Lease owner,
            Dispatch request,
            Problem failure,
            RelayCoordinator.OrderedForward forward) {
        try {
            Boolean rejected = bindings.journal().rejectBeforeConsume(reservation, owner, failure)
                    .toCompletableFuture()
                    .join();
            if (Boolean.TRUE.equals(rejected)) {
                forward.markAccepted();
                forward.completeResult(new DispatchResult(Optional.empty(), Optional.of(failure)));
            } else {
                forward.markAccepted();
                relayCoordinator.observeUntilComplete(request, forward);
            }
        } catch (Throwable ex) {
            forward.markAccepted();
            forward.completeResult(new DispatchResult(
                    Optional.empty(),
                    Optional.of(new Problem("UNKNOWN", "Pre-consume rejection ambiguous", false, 0L, request.options().traceId()))));
        }
    }

    /** Authorizes cancellation independently via {@code decideCancellation} and signals worker once. */
    private CompletionStage<CancelAck> authorizeAndCancel(
            Dispatch original,
            Lease owner,
            PendingWorkerCall workerCall,
            AtomicBoolean localCancelFlag,
            String reason) {
        String traceId = original.options().traceId();
        return bindings.authorizer().decideCancellation(original, reason).thenCompose(decision -> {
            long now = bindings.clock().millis();
            if (decision == null || decision.verdict() != Verdict.ALLOW || decision.expiresMs() <= now) {
                return CompletableFuture.failedFuture(new DeviceException(
                        new Problem("ACCESS_DENIED", "Cancellation denied by policy", false, 0L, traceId)));
            }
            if (bindings.localEndpoint().equals(original.target())) {
                localCancelFlag.set(true);
                return CompletableFuture.completedFuture(
                        new CancelAck(original.options().requestId(), CancelState.DELIVERED));
            }
            if (workerCall == null || workerCall.forward.isResultDone()) {
                return CompletableFuture.completedFuture(
                        new CancelAck(original.options().requestId(), CancelState.FINISHED));
            }
            SerialWriter w = workerCall.workerSession.writer;
            if (w == null) {
                return CompletableFuture.completedFuture(
                        new CancelAck(original.options().requestId(), CancelState.UNKNOWN));
            }
            CompletableFuture<CancelAck> ackStage = workerCall.prepareCancelAckStage();
            byte[] cancelFrame = EnvelopeCodec.encodeCancel(new EnvelopeCodec.CancelFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    owner.connectionId(),
                    owner.epoch(),
                    "down",
                    workerCall.workerRequestId,
                    reason));
            CompletionStage<Void> write = w.enqueueControl(cancelFrame);
            if (write == null) {
                workerCall.completeWorkerCancelAck(new CancelAck(original.options().requestId(), CancelState.UNKNOWN));
            } else {
                write.whenComplete((ignored, err) -> {
                    if (err != null) {
                        workerCall.completeWorkerCancelAck(new CancelAck(original.options().requestId(), CancelState.UNKNOWN));
                    }
                });
            }
            return ackStage;
        });
    }

    /** Fails an unresolved worker call on deadline expiry without emitting a physical cancel. */
    private void onWorkerTimeout(PendingWorkerCall call) {
        if (workerWaiters.remove(call.workerKey, call)) {
            releaseSubjectQuota(call.original.caller());
            call.forward.completeResult(new DispatchResult(
                    Optional.empty(),
                    Optional.of(new Problem("DEADLINE_EXCEEDED", "Worker call deadline expired", false, 0L, call.original.options().traceId()))));
            call.completeWorkerCancelAck(new CancelAck(call.original.options().requestId(), CancelState.UNKNOWN));
        }
    }

    /** Fails all pending worker waiters for a disconnected worker session with UNKNOWN. */
    private void failWorkerWaitersForConnection(String connectionId, long epoch) {
        String prefix = connectionId + ":" + epoch + ":";
        for (Map.Entry<String, PendingWorkerCall> entry : new ArrayList<>(workerWaiters.entrySet())) {
            if (entry.getKey().startsWith(prefix) && workerWaiters.remove(entry.getKey(), entry.getValue())) {
                PendingWorkerCall call = entry.getValue();
                call.cancelTimer();
                releaseSubjectQuota(call.original.caller());
                call.forward.failAfterAccept(new DeviceException(
                        new Problem("UNKNOWN", "Worker session disconnected before result", false, 0L, call.original.options().traceId())));
                call.completeWorkerCancelAck(new CancelAck(call.original.options().requestId(), CancelState.UNKNOWN));
            }
        }
    }

    /** Resolves target capability descriptor from registered sessions or local services. */
    private Capability resolveTargetCapability(EnvelopeCodec.InvokeFrame frame) {
        for (LiveSession session : sessionsByConnectionId.values()) {
            if (session.manifest.instance().equals(frame.target())) {
                for (Capability cap : session.manifest.methods()) {
                    if (cap.service().equals(frame.service())
                            && cap.methodId().equals(frame.methodId())
                            && cap.version() == frame.version()) {
                        return cap;
                    }
                }
            }
        }
        return null;
    }

    /** Sends Accepted control frame on an active session. */
    private static void sendAcceptedFrame(LiveSession session, String direction, String requestId) {
        SerialWriter w = session.writer;
        if (w != null) {
            w.enqueueControl(EnvelopeCodec.encodeAccepted(new EnvelopeCodec.AcceptedFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    session.lease.connectionId(),
                    session.lease.epoch(),
                    direction,
                    requestId,
                    "RESERVED")));
        }
    }

    /** Sends Result control frame enforcing negotiated maxBytes without truncation. */
    private static void sendResultFrame(
            LiveSession session, String direction, String requestId, byte[] payload, String traceId) {
        SerialWriter w = session.writer;
        if (w == null) {
            return;
        }
        byte[] encoded = EnvelopeCodec.encodeResult(new EnvelopeCodec.ResultFrame(
                EnvelopeCodec.WIRE_VERSION,
                session.lease.connectionId(),
                session.lease.epoch(),
                direction,
                requestId,
                payload));
        if (encoded.length > session.negotiatedMaxBytes) {
            sendErrorFrame(session, direction, requestId,
                    new Problem("UNKNOWN", "Result exceeds negotiated envelope", false, 0L, traceId));
            return;
        }
        w.enqueueControl(encoded);
    }

    /** Sends Error control frame on an active session. */
    private static void sendErrorFrame(LiveSession session, String direction, String requestId, Problem problem) {
        SerialWriter w = session.writer;
        if (w != null) {
            w.enqueueControl(EnvelopeCodec.encodeError(new EnvelopeCodec.ErrorFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    session.lease.connectionId(),
                    session.lease.epoch(),
                    direction,
                    requestId,
                    problem)));
        }
    }

    /** Sends CancelAck control frame on an active session. */
    private static void sendCancelAckFrame(
            LiveSession session, String direction, String requestId, CancelState state) {
        SerialWriter w = session.writer;
        if (w != null) {
            w.enqueueControl(EnvelopeCodec.encodeCancelAck(new EnvelopeCodec.CancelAckFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    session.lease.connectionId(),
                    session.lease.epoch(),
                    direction,
                    requestId,
                    state)));
        }
    }

    /** Acquires one per-subject concurrency permit up to 128 across connections. */
    private boolean tryAcquireSubjectQuota(Principal caller) {
        String key = caller.tenant() + "\0" + caller.subject();
        AtomicLong counter = activeCallsBySubject.computeIfAbsent(key, ignored -> new AtomicLong());
        while (true) {
            long cur = counter.get();
            if (cur >= MAX_CALLS_PER_SUBJECT) {
                return false;
            }
            if (counter.compareAndSet(cur, cur + 1L)) {
                return true;
            }
        }
    }

    /** Releases one per-subject concurrency permit. */
    private void releaseSubjectQuota(Principal caller) {
        String key = caller.tenant() + "\0" + caller.subject();
        AtomicLong counter = activeCallsBySubject.get(key);
        if (counter != null) {
            counter.updateAndGet(v -> v > 0L ? v - 1L : 0L);
        }
    }

    /** Checks exact live lease equality. */
    private boolean sameLease(Lease authoritative, Lease observed) {
        return authoritative.expiresMs() > bindings.clock().millis()
                && authoritative.epoch() == observed.epoch()
                && authoritative.node().equals(observed.node())
                && authoritative.connectionId().equals(observed.connectionId());
    }

    /** Builds worker waiter correlation key. */
    private static String workerKey(String connId, long epoch, String workerRequestId) {
        return connId + ":" + epoch + ":" + workerRequestId;
    }

    /** Builds a pre-failed typed CallHandle. */
    private static <O> CallHandle<O> failedTypedHandle(CallOptions options, Problem problem) {
        CompletableFuture<O> failed = CompletableFuture.failedFuture(new DeviceException(problem));
        return new CallHandle<>() {
            /** Returns pre-failed stage. */
            @Override
            public CompletionStage<O> result() {
                return failed.minimalCompletionStage();
            }

            /** Returns empty single-subscriber publisher. */
            @Override
            public Flow.Publisher<Progress> progress() {
                return sub -> {
                    Objects.requireNonNull(sub, "subscriber");
                    sub.onSubscribe(new Flow.Subscription() {
                        /** Signals error on nonpositive demand or completes immediately. */
                        @Override
                        public void request(long n) {
                            if (n <= 0L) {
                                sub.onError(new IllegalArgumentException("Demand must be positive"));
                            } else {
                                sub.onComplete();
                            }
                        }

                        /** Ignores cancel. */
                        @Override
                        public void cancel() {}
                    });
                };
            }

            /** Returns FINISHED for a call rejected before admission. */
            @Override
            public CompletionStage<CancelAck> cancel(String reason) {
                EnvelopeCodec.requirePlainId(reason, "reason");
                return CompletableFuture.completedFuture(new CancelAck(options.requestId(), CancelState.FINISHED))
                        .minimalCompletionStage();
            }
        };
    }

    /** Converts a throwable into a sanitized DeviceException. */
    private static DeviceException toSafeException(Throwable t, String fallbackCode, String traceId) {
        if (t instanceof DeviceException de) {
            return de;
        }
        return new DeviceException(new Problem(fallbackCode, "Gateway operation failed", false, 0L, traceId));
    }

    /** Unwraps nested CompletionException wrappers. */
    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    /** Pending authenticated upgrade ticket awaiting Register. */
    private record AcceptedAuth(String connectionId, Principal principal, long expiresMs) {}

    /** Internal holder pairing claimed lease with optional publish error. */
    private record PublishOutcome(Lease lease, Throwable error) {}

    /**
     * Live registered device session managed by {@link DispatchCoordinator}.
     */
    public static final class LiveSession {
        /** Server-assigned connection ID. */
        public final String connectionId;
        /** Authenticated principal owning this session. */
        public final Principal principal;
        /** Frozen registered manifest. */
        public final Manifest manifest;
        /** Active up-call forward handles keyed by caller request ID. */
        public final ConcurrentHashMap<String, GatewayRelay.Forward> activeUpForwards = new ConcurrentHashMap<>();
        /** Current active lease (updated on Heartbeat renewal). */
        public volatile Lease lease;
        /** Active serialized WebSocket writer. */
        public volatile SerialWriter writer;
        /** Negotiated maximum UTF-8 envelope bytes. */
        public volatile int negotiatedMaxBytes = EnvelopeCodec.MAX_ENVELOPE_BYTES;

        /** Creates a live registered session record. */
        LiveSession(String connectionId, Principal principal, Lease lease, Manifest manifest) {
            this.connectionId = connectionId;
            this.principal = principal;
            this.lease = lease;
            this.manifest = manifest;
        }

        /** Checks whether frame metadata matches this live session. */
        public boolean matches(String connId, long epoch) {
            Lease l = lease;
            return l != null && l.connectionId().equals(connId) && l.epoch() == epoch;
        }
    }

    /** Tracks one active downstream worker dispatch correlating W -> U. */
    private static final class PendingWorkerCall {
        final String workerKey;
        final Lease owner;
        final Dispatch original;
        final String workerRequestId;
        final LiveSession workerSession;
        final RelayCoordinator.OrderedForward forward;
        final AtomicBoolean workerAccepted = new AtomicBoolean();
        final AtomicReference<CompletableFuture<CancelAck>> cancelAckFuture = new AtomicReference<>();
        volatile ScheduledFuture<?> timeout;

        /** Creates a pending worker call tracker. */
        PendingWorkerCall(
                String workerKey,
                Lease owner,
                Dispatch original,
                String workerRequestId,
                LiveSession workerSession,
                RelayCoordinator.OrderedForward forward) {
            this.workerKey = workerKey;
            this.owner = owner;
            this.original = original;
            this.workerRequestId = workerRequestId;
            this.workerSession = workerSession;
            this.forward = forward;
        }

        /** Allocates or returns the shared CancelAck future for this worker call. */
        CompletableFuture<CancelAck> prepareCancelAckStage() {
            CompletableFuture<CancelAck> existing = cancelAckFuture.get();
            if (existing != null) {
                return existing;
            }
            CompletableFuture<CancelAck> created = new CompletableFuture<>();
            return cancelAckFuture.compareAndSet(null, created) ? created : cancelAckFuture.get();
        }

        /** Completes the pending CancelAck future if present. */
        void completeWorkerCancelAck(CancelAck ack) {
            CompletableFuture<CancelAck> f = cancelAckFuture.get();
            if (f != null) {
                f.complete(ack);
            }
        }

        /** Cancels the worker deadline timer if armed. */
        void cancelTimer() {
            ScheduledFuture<?> t = timeout;
            timeout = null;
            if (t != null) {
                t.cancel(false);
            }
        }
    }
}
