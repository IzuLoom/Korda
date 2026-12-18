package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.DeviceClient;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.device.BridgeAuthority;
import io.github.izuloom.korda.mcp.device.DeviceGrant;
import io.github.izuloom.korda.mcp.device.DeviceInput;
import io.github.izuloom.korda.mcp.device.DeviceOutput;
import io.github.izuloom.korda.mcp.device.DeviceRoute;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Outbound MCP {@link ToolHandler} pinned to one fixed {@link DeviceRoute} (MD01..MD14).
 *
 * <p>Validates tool key, schema, policy, 32 KiB canonical input size, clamped 60-second deadline,
 * bridge/route concurrency permits (32/4), scoped grant issuance, durable {@code RESERVED -> SENT ->
 * OBSERVED/RECONCILE} transitions with callback-reentrancy ordering, disclosure recheck, and
 * single-shot cooperative cancellation.
 */
public final class OutboundHandler implements ToolHandler {

    /** Maximum outbound deadline clamp in milliseconds (60 seconds). */
    private static final long MAX_DEADLINE_CLAMP_MS = 60_000L;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ToolResult REFUSED_RESULT =
            new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty());
    private static final ToolResult UNKNOWN_RESULT =
            new ToolResult(Outcome.UNKNOWN, List.of(), Optional.empty(), Optional.empty());
    private static final ToolResult CANCELLED_RESULT =
            new ToolResult(Outcome.CANCELLED, List.of(), Optional.empty(), Optional.empty());
    private static final DeviceOutput REFUSED_WIRE =
            new DeviceOutput(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty());
    private static final DeviceOutput CANCELLED_WIRE =
            new DeviceOutput(Outcome.CANCELLED, List.of(), Optional.empty(), Optional.empty());

    /**
     * Bridge-level admission, permit and drain coordinator shared across exposed routes.
     */
    public interface BridgeCoordinator {
        /**
         * Atomically acquires one bridge-wide permit (cap 32) and one per-route permit (cap 4)
         * unless the bridge is sealed for drain/close.
         *
         * @param routeToken route token
         * @return {@code true} if both permits were acquired
         */
        boolean tryAcquirePermit(String routeToken);

        /**
         * Releases both the per-route and bridge-wide permits acquired for {@code routeToken}.
         *
         * @param routeToken route token
         */
        void releasePermit(String routeToken);

        /**
         * Returns whether the bridge has sealed new admissions for drain or close.
         *
         * @return {@code true} if sealed
         */
        boolean isSealed();

        /**
         * Registers an active outbound call for drain tracking.
         *
         * @param active active operation handle
         */
        void registerOutbound(ActiveOutbound active);

        /**
         * Unregisters an active outbound call upon terminal settlement.
         *
         * @param active active operation handle
         */
        void unregisterOutbound(ActiveOutbound active);

        /**
         * Records that a durable journal confirmation failed so {@code drain} will fail with
         * {@link McpFailure} {@code UNAVAILABLE}.
         */
        void markDurabilityFailure();
    }

    /**
     * Drain hook representing one active outbound call.
     */
    public interface ActiveOutbound {
        /**
         * Requests cancellation and reconciles unresolved state if the drain deadline expires.
         */
        void onDrainDeadlineReached();

        /**
         * Returns the stage completing when this outbound call finishes settlement and cleanup.
         *
         * @return completion future
         */
        CompletableFuture<Void> completionBarrier();
    }

    private final DeviceRoute route;
    private final DeviceClient client;
    private final BridgeAuthority authority;
    private final CorrelationWriter correlations;
    private final TargetPolicy policy;
    private final ScheduledExecutorService timer;
    private final Executor worker;
    private final Clock clock;
    private final BridgeCoordinator coordinator;
    private final DeviceInputCodec inputCodec = new DeviceInputCodec();

    /**
     * Creates an outbound handler pinned to {@code route}.
     *
     * @param route immutable fixed target route
     * @param client host device client
     * @param authority host bridge authority
     * @param correlations validating correlation journal writer
     * @param policy policy intersection helper
     * @param timer borrowed scheduler for monotonic deadlines
     * @param worker borrowed worker executor
     * @param clock host UTC clock
     * @param coordinator shared bridge permit and drain coordinator
     */
    public OutboundHandler(
            DeviceRoute route,
            DeviceClient client,
            BridgeAuthority authority,
            CorrelationWriter correlations,
            TargetPolicy policy,
            ScheduledExecutorService timer,
            Executor worker,
            Clock clock,
            BridgeCoordinator coordinator) {
        this.route = Objects.requireNonNull(route, "route");
        this.client = Objects.requireNonNull(client, "client");
        this.authority = Objects.requireNonNull(authority, "authority");
        this.correlations = Objects.requireNonNull(correlations, "correlations");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
    }

    /**
     * Validates the invocation synchronously and starts one authorized outbound DEV-C01 dispatch.
     *
     * @param invocation authenticated MCP invocation
     * @return nonblocking {@link ToolCall} observing result, coalesced progress and cancellation
     * @throws NullPointerException if {@code invocation} is null
     */
    @Override
    public ToolCall invoke(Invocation invocation) {
        Objects.requireNonNull(invocation, "invocation");
        if (coordinator.isSealed()) {
            return immediateCall(REFUSED_RESULT);
        }
        try {
            McpValidation.arguments(route.definition(), invocation.request());
        } catch (McpFailure failure) {
            return immediateCall(REFUSED_RESULT);
        }
        Instant now = clock.instant();
        Instant effectiveDeadline = clampDeadline(invocation, now);
        if (!effectiveDeadline.isAfter(now)) {
            return immediateCall(REFUSED_RESULT);
        }
        DeviceInput wireInput;
        byte[] canonicalInputBytes;
        try {
            wireInput = new DeviceInput(
                    route.route(),
                    route.definition().key().version(),
                    invocation.request().argumentsJson());
            canonicalInputBytes = inputCodec.encode(wireInput);
        } catch (IllegalArgumentException ex) {
            return immediateCall(REFUSED_RESULT);
        }
        if (!coordinator.tryAcquirePermit(route.route())) {
            return immediateCall(REFUSED_RESULT);
        }

        String deviceRequestId = freshDeviceRequestId(invocation.requestRef(), invocation.request().toolCallId());
        String digest = DispatchDigest.compute(
                invocation.identity().subjectRef(),
                route.target(),
                DeviceMethod.INSTANCE.capability(),
                canonicalInputBytes);
        long deadlineMs = effectiveDeadline.toEpochMilli();
        OutboundAttempt attempt = new OutboundAttempt(
                invocation, wireInput, deviceRequestId, digest, deadlineMs, Math.max(1L, deadlineMs - now.toEpochMilli()));
        coordinator.registerOutbound(attempt);
        attempt.start();
        return attempt.toolCall;
    }

    /** Computes the clamped exclusive UTC deadline {@code min(req.deadline, id.expiresAt, now + 60s)}. */
    private static Instant clampDeadline(Invocation invocation, Instant now) {
        Instant maxCap = now.plusMillis(MAX_DEADLINE_CLAMP_MS);
        Instant earliest = invocation.request().deadline();
        if (invocation.identity().expiresAt().isBefore(earliest)) {
            earliest = invocation.identity().expiresAt();
        }
        if (maxCap.isBefore(earliest)) {
            earliest = maxCap;
        }
        return Instant.ofEpochMilli(earliest.toEpochMilli());
    }

    /** Generates a 32-hex device request ID distinct from MCP requestRef and toolCallId. */
    private static String freshDeviceRequestId(String requestRef, String toolCallId) {
        for (int i = 0; i < 4; i++) {
            byte[] buf = new byte[16];
            RANDOM.nextBytes(buf);
            String hex = HexFormat.of().formatHex(buf);
            if (!hex.equals(requestRef) && !hex.equals(toolCallId)) {
                return hex;
            }
        }
        byte[] buf = new byte[16];
        RANDOM.nextBytes(buf);
        return HexFormat.of().formatHex(buf);
    }

    /** Returns an already-settled call handle for synchronous pre-dispatch refusals. */
    private ToolCall immediateCall(ToolResult result) {
        AttemptObserver obs = new AttemptObserver("refused", worker);
        DeviceToolCall call = new DeviceToolCall(
                obs, () -> CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL));
        call.completeResult(result);
        return call;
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
     * Stateful single-operation outbound mailbox enforcing callback reentrancy ordering
     * ({@code RESERVED -> possibleWrite -> SENT -> OBSERVED/RECONCILE}) and single permit release.
     */
    private final class OutboundAttempt implements ActiveOutbound {
        private final Object stateLock = new Object();
        private final Invocation invocation;
        private final DeviceInput wireInput;
        private final String deviceRequestId;
        private final String digest;
        private final long deadlineMs;
        private final long timeoutMs;
        private final CompletableFuture<Void> cleanupBarrier = new CompletableFuture<>();
        private final AtomicBoolean permitReleased = new AtomicBoolean();
        private final AtomicBoolean reservedPersisted = new AtomicBoolean();
        private final AtomicBoolean possibleWrite = new AtomicBoolean();
        private final AtomicBoolean preDispatchCancelWon = new AtomicBoolean();
        private final AtomicReference<ScheduledFuture<?>> deadlineTask = new AtomicReference<>();

        final DeviceToolCall toolCall;

        private boolean sentResolved;
        private boolean sentSucceeded;
        private boolean terminalBuffered;
        private DeviceOutput bufferedOutput;
        private Throwable bufferedError;

        /** Creates an outbound attempt state machine. */
        OutboundAttempt(
                Invocation invocation,
                DeviceInput wireInput,
                String deviceRequestId,
                String digest,
                long deadlineMs,
                long timeoutMs) {
            this.invocation = invocation;
            this.wireInput = wireInput;
            this.deviceRequestId = deviceRequestId;
            this.digest = digest;
            this.deadlineMs = deadlineMs;
            this.timeoutMs = timeoutMs;
            AttemptObserver observer = new AttemptObserver(deviceRequestId, worker);
            this.toolCall = new DeviceToolCall(observer, this::handleCancelRequest);
        }

        /** Arms the monotonic deadline timer and begins authorization -> issue -> RESERVED -> call. */
        void start() {
            ScheduledFuture<?> task = timer.schedule(this::onDeadlineTimeout, timeoutMs, TimeUnit.MILLISECONDS);
            deadlineTask.set(task);
            policy.checkExecutionAllowed(invocation, route).whenComplete((allowed, err) -> {
                if (err != null || !Boolean.TRUE.equals(allowed) || isExpiredOrCancelledBeforeWrite()) {
                    settlePreDispatch(preDispatchCancelWon.get() ? CANCELLED_RESULT : REFUSED_RESULT);
                    return;
                }
                CompletionStage<DeviceGrant> issueStage;
                try {
                    issueStage = authority.issue(invocation, route, deviceRequestId, digest, deadlineMs);
                } catch (Throwable ex) {
                    settlePreDispatch(REFUSED_RESULT);
                    return;
                }
                if (issueStage == null) {
                    settlePreDispatch(REFUSED_RESULT);
                    return;
                }
                issueStage.whenComplete((grant, issueErr) -> {
                    if (issueErr != null
                            || grant == null
                            || grant.expiresAt().toEpochMilli() < deadlineMs
                            || !grant.expiresAt().isAfter(clock.instant())
                            || isExpiredOrCancelledBeforeWrite()) {
                        settlePreDispatch(preDispatchCancelWon.get() ? CANCELLED_RESULT : REFUSED_RESULT);
                        return;
                    }
                    correlations.appendReserved(
                                    invocation.identity(),
                                    invocation.requestRef(),
                                    invocation.request().toolCallId(),
                                    deviceRequestId,
                                    invocation.request().idempotencyKey(),
                                    digest)
                            .whenComplete((ignored, resErr) -> {
                                if (resErr != null) {
                                    coordinator.markDurabilityFailure();
                                    settlePreDispatch(REFUSED_RESULT);
                                    return;
                                }
                                reservedPersisted.set(true);
                                synchronized (stateLock) {
                                    if (preDispatchCancelWon.get() || coordinator.isSealed() || clock.millis() >= deadlineMs) {
                                        Outcome preOutcome = preDispatchCancelWon.get() ? Outcome.CANCELLED : Outcome.REFUSED;
                                        settleObservedAfterReserved(preOutcome);
                                        return;
                                    }
                                    possibleWrite.set(true);
                                }
                                invokeDeviceClient(grant);
                            });
                });
            });
        }

        /** Invokes {@link DeviceClient#call} once, installs observers, and appends SENT holding early results. */
        private void invokeDeviceClient(DeviceGrant grant) {
            CallOptions callOptions = new CallOptions(
                    deviceRequestId,
                    invocation.request().idempotencyKey(),
                    deadlineMs,
                    invocation.traceId(),
                    grant.grantRef());
            CallHandle<DeviceOutput> handle;
            try {
                handle = client.call(route.target(), DeviceMethod.INSTANCE, wireInput, callOptions);
                if (handle == null) {
                    throw new IllegalStateException("DeviceClient returned null handle");
                }
            } catch (Throwable ex) {
                Throwable cause = unwrap(ex);
                if (cause instanceof DeviceException de && isProvenPreDispatchRefusal(de)) {
                    settleObservedAfterReserved(Outcome.REFUSED);
                } else {
                    settleUncertainAndReconcile();
                }
                return;
            }

            toolCall.attachHandle(handle);
            try {
                handle.progress().subscribe(toolCall.progressObserver());
            } catch (Throwable ignored) {
                // Progress observation failure never alters terminal outcome.
            }
            handle.result().whenComplete((out, err) -> onDeviceResultCallback(out, err));

            // Append SENT and drain any synchronous early terminal result strictly after SENT settles.
            correlations.appendSent(
                            invocation.identity(),
                            invocation.requestRef(),
                            invocation.request().toolCallId(),
                            deviceRequestId,
                            invocation.request().idempotencyKey(),
                            digest)
                    .whenComplete((ignored, sentErr) -> {
                        DeviceOutput earlyOut = null;
                        Throwable earlyErr = null;
                        boolean hadEarly = false;
                        synchronized (stateLock) {
                            sentResolved = true;
                            sentSucceeded = (sentErr == null);
                            if (terminalBuffered) {
                                hadEarly = true;
                                earlyOut = bufferedOutput;
                                earlyErr = bufferedError;
                                terminalBuffered = false;
                                bufferedOutput = null;
                                bufferedError = null;
                            }
                        }
                        if (sentErr != null) {
                            coordinator.markDurabilityFailure();
                        }
                        if (hadEarly) {
                            processTerminalAfterSent(earlyOut, earlyErr, sentErr == null);
                        }
                    });
        }

        /** Buffers early synchronous results until SENT settles, or processes immediately once SENT settled. */
        private void onDeviceResultCallback(DeviceOutput output, Throwable error) {
            boolean proceedNow;
            boolean sentOk;
            synchronized (stateLock) {
                if (!sentResolved) {
                    if (!terminalBuffered) {
                        terminalBuffered = true;
                        bufferedOutput = output;
                        bufferedError = error;
                    }
                    return;
                }
                proceedNow = true;
                sentOk = sentSucceeded;
            }
            if (proceedNow) {
                processTerminalAfterSent(output, error, sentOk);
            }
        }

        /** Validates output, checks disclosure, appends OBSERVED/RECONCILE, then resolves caller. */
        private void processTerminalAfterSent(DeviceOutput output, Throwable error, boolean sentOk) {
            if (toolCall.isSettled()) {
                return;
            }
            if (!sentOk) {
                settleUncertainAndReconcile();
                return;
            }
            if (error != null || output == null) {
                settleUncertainAndReconcile();
                return;
            }
            ToolResult candidateResult;
            try {
                candidateResult = new ToolResult(
                        output.outcome(), output.content(), output.structuredJson(), output.receiptId());
                McpValidation.result(route.definition(), candidateResult);
            } catch (Throwable invalid) {
                settleUncertainAndReconcile();
                return;
            }
            policy.checkDisclosureAllowed(invocation.identity(), route).whenComplete((disclosed, discErr) -> {
                if (discErr != null || !Boolean.TRUE.equals(disclosed)) {
                    settleUncertainAndReconcile();
                    return;
                }
                correlations.appendObserved(
                                invocation.identity(),
                                invocation.requestRef(),
                                invocation.request().toolCallId(),
                                deviceRequestId,
                                invocation.request().idempotencyKey(),
                                digest,
                                output)
                        .whenComplete((ignored, obsErr) -> {
                            if (obsErr != null) {
                                coordinator.markDurabilityFailure();
                                settleFinal(UNKNOWN_RESULT);
                            } else {
                                settleFinal(candidateResult);
                            }
                        });
            });
        }

        /** Handles pre-dispatch and post-dispatch cancellation requests. */
        private CompletionStage<CancelStatus> handleCancelRequest() {
            synchronized (stateLock) {
                if (toolCall.isSettled()) {
                    return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL);
                }
                if (!possibleWrite.get()) {
                    preDispatchCancelWon.set(true);
                    if (reservedPersisted.get()) {
                        settleObservedAfterReserved(Outcome.CANCELLED);
                    } else {
                        settlePreDispatch(CANCELLED_RESULT);
                    }
                    return CompletableFuture.completedFuture(CancelStatus.REQUESTED);
                }
            }
            CallHandle<DeviceOutput> handle = toolCall.attachedHandle();
            if (handle == null) {
                return CompletableFuture.completedFuture(CancelStatus.UNKNOWN);
            }
            try {
                return handle.cancel("CALLER_CANCEL").handle((ack, err) ->
                        err != null ? CancelStatus.UNKNOWN : AttemptObserver.mapCancelAck(deviceRequestId, ack));
            } catch (Throwable ex) {
                return CompletableFuture.completedFuture(CancelStatus.UNKNOWN);
            }
        }

        /** Handles monotonic deadline timeout. */
        private void onDeadlineTimeout() {
            if (toolCall.isSettled()) {
                return;
            }
            if (possibleWrite.get()) {
                settleUncertainAndReconcile();
            } else if (reservedPersisted.get()) {
                settleObservedAfterReserved(Outcome.REFUSED);
            } else {
                settlePreDispatch(REFUSED_RESULT);
            }
        }

        /** Requests stop and persists RECONCILE when drain deadline expires. */
        @Override
        public void onDrainDeadlineReached() {
            if (toolCall.isSettled()) {
                return;
            }
            CallHandle<DeviceOutput> handle = toolCall.attachedHandle();
            if (handle != null) {
                try {
                    handle.cancel("CALLER_CANCEL");
                } catch (Throwable ignored) {
                    // Best-effort stop during drain.
                }
            }
            if (possibleWrite.get()) {
                settleUncertainAndReconcile();
            } else if (reservedPersisted.get()) {
                settleObservedAfterReserved(Outcome.REFUSED);
            } else {
                settlePreDispatch(REFUSED_RESULT);
            }
        }

        /** Returns the drain cleanup barrier future. */
        @Override
        public CompletableFuture<Void> completionBarrier() {
            return cleanupBarrier;
        }

        /** Checks whether deadline elapsed, drain sealed, or pre-dispatch cancel already won. */
        private boolean isExpiredOrCancelledBeforeWrite() {
            return preDispatchCancelWon.get() || coordinator.isSealed() || clock.millis() >= deadlineMs;
        }

        /** Appends OBSERVED for an authenticated pre-send refusal or cancellation after RESERVED. */
        private void settleObservedAfterReserved(Outcome outcome) {
            DeviceOutput wire = outcome == Outcome.CANCELLED ? CANCELLED_WIRE : REFUSED_WIRE;
            ToolResult result = outcome == Outcome.CANCELLED ? CANCELLED_RESULT : REFUSED_RESULT;
            correlations.appendObserved(
                            invocation.identity(),
                            invocation.requestRef(),
                            invocation.request().toolCallId(),
                            deviceRequestId,
                            invocation.request().idempotencyKey(),
                            digest,
                            wire)
                    .whenComplete((ignored, err) -> {
                        if (err != null) {
                            coordinator.markDurabilityFailure();
                        }
                        settleFinal(result);
                    });
        }

        /** Appends RECONCILE and settles caller with UNKNOWN without leaking unauthorized content. */
        private void settleUncertainAndReconcile() {
            correlations.appendReconcile(
                            invocation.identity(),
                            invocation.requestRef(),
                            invocation.request().toolCallId(),
                            deviceRequestId,
                            invocation.request().idempotencyKey(),
                            digest)
                    .whenComplete((ignored, err) -> {
                        if (err != null) {
                            coordinator.markDurabilityFailure();
                        }
                        settleFinal(UNKNOWN_RESULT);
                    });
        }

        /** Settles synchronously before RESERVED was written. */
        private void settlePreDispatch(ToolResult result) {
            settleFinal(result);
        }

        /** Settles result, cancels deadline timer, releases both permits and signals drain barrier once. */
        private void settleFinal(ToolResult result) {
            ScheduledFuture<?> t = deadlineTask.getAndSet(null);
            if (t != null) {
                t.cancel(false);
            }
            toolCall.completeResult(result);
            if (permitReleased.compareAndSet(false, true)) {
                coordinator.releasePermit(route.route());
                coordinator.unregisterOutbound(this);
                cleanupBarrier.complete(null);
            }
        }

        /** Checks whether a synchronous DeviceException proves refusal strictly prior to transport handoff. */
        private static boolean isProvenPreDispatchRefusal(DeviceException ex) {
            String code = ex.problem().code();
            return "ACCESS_DENIED".equals(code)
                    || "BUSY".equals(code)
                    || "OFFLINE".equals(code)
                    || "CLOSED".equals(code)
                    || "INVALID_ARGUMENT".equals(code)
                    || "UNSUPPORTED".equals(code);
        }
    }
}
