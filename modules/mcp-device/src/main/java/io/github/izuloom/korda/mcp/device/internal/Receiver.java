package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.device.ServiceHandler;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.device.BridgeAuthority;
import io.github.izuloom.korda.mcp.device.DeviceInput;
import io.github.izuloom.korda.mcp.device.DeviceOutput;
import io.github.izuloom.korda.mcp.device.DeviceRoute;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Receiver-side DEV-C01 {@link ServiceHandler} snapshotting up to 64 distinct {@link DeviceRoute}
 * entries mapped to host-local {@link ToolHandler} instances (MD01..MD14).
 *
 * <p>Rejects forwarding loops (an {@link OutboundHandler} cannot be registered as a receiver
 * handler), revalidates target endpoint, route version, eight-field digest, {@link BridgeAuthority#receive},
 * local {@link TargetPolicy}, durable receiver {@code RESERVED -> SENT -> OBSERVED/RECONCILE}
 * correlation writes, 100 ms cooperative {@link CancelObserver} polling, hop-local progress
 * encoding on stream {@code W}, and 32 KiB output bounds without truncation.
 */
public final class Receiver implements ServiceHandler<DeviceInput, DeviceOutput> {

    /** Maximum routes permitted per receiver snapshot. */
    public static final int MAX_ROUTES = 64;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DeviceOutput REFUSED_OUTPUT =
            new DeviceOutput(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty());
    private static final DeviceOutput CANCELLED_OUTPUT =
            new DeviceOutput(Outcome.CANCELLED, List.of(), Optional.empty(), Optional.empty());

    /**
     * Bridge-level lifecycle hook tracking active receiver executions during drain.
     */
    public interface ReceiverCoordinator {
        /** Returns whether bridge admission is sealed. */
        boolean isSealed();

        /** Registers an active receiver watcher for drain cancellation/wait. */
        void registerReceiver(ActiveReceiver active);

        /** Unregisters an active receiver upon completion. */
        void unregisterReceiver(ActiveReceiver active);

        /** Marks a journal durability failure for drain error propagation. */
        void markDurabilityFailure();
    }

    /**
     * Active receiver lifecycle hook for drain cleanup.
     */
    public interface ActiveReceiver {
        /** Triggers cooperative stop and disposes polling timers on drain deadline. */
        void onDrainDeadline();

        /** Returns the completion barrier future. */
        CompletableFuture<Void> completionBarrier();
    }

    private final Map<String, RouteBinding> routesByToken;
    private final BridgeAuthority authority;
    private final CorrelationWriter correlations;
    private final TargetPolicy policy;
    private final ScheduledExecutorService timer;
    private final Executor worker;
    private final Clock clock;
    private final ReceiverCoordinator coordinator;
    private final DeviceInputCodec inputCodec = new DeviceInputCodec();
    private final DeviceOutputCodec outputCodec = new DeviceOutputCodec();

    /**
     * Validates and snapshots {@code routes} into an immutable receiver service handler.
     *
     * @param routes non-empty map of 1..64 distinct routes to local {@link ToolHandler}s
     * @param authority host bridge authority
     * @param correlations receiver-partition correlation writer
     * @param policy policy evaluator
     * @param timer borrowed scheduler for 100 ms cancel polling
     * @param worker borrowed worker executor
     * @param clock host UTC clock
     * @param coordinator shared bridge lifecycle coordinator
     * @throws NullPointerException if {@code routes} or any entry key/value is null
     * @throws IllegalArgumentException if {@code routes} is empty, exceeds 64 entries, has
     *     duplicate route tokens or tool keys, or contains a forwarding loop
     */
    public Receiver(
            Map<DeviceRoute, ToolHandler> routes,
            BridgeAuthority authority,
            CorrelationWriter correlations,
            TargetPolicy policy,
            ScheduledExecutorService timer,
            Executor worker,
            Clock clock,
            ReceiverCoordinator coordinator) {
        Objects.requireNonNull(routes, "routes");
        if (routes.isEmpty() || routes.size() > MAX_ROUTES) {
            throw new IllegalArgumentException("Receiver requires between 1 and 64 routes");
        }
        this.authority = Objects.requireNonNull(authority, "authority");
        this.correlations = Objects.requireNonNull(correlations, "correlations");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.timer = Objects.requireNonNull(timer, "timer");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");

        Map<String, RouteBinding> snapshot = new HashMap<>(routes.size() * 2);
        Set<ToolKey> seenKeys = new HashSet<>(routes.size() * 2);
        for (Map.Entry<DeviceRoute, ToolHandler> entry : routes.entrySet()) {
            DeviceRoute r = Objects.requireNonNull(entry.getKey(), "route");
            ToolHandler h = Objects.requireNonNull(entry.getValue(), "handler");
            if (h instanceof OutboundHandler) {
                throw new IllegalArgumentException("Receiver route cannot chain into an outbound Device route");
            }
            McpValidation.definition(r.definition());
            if (!seenKeys.add(r.definition().key())) {
                throw new IllegalArgumentException("Duplicate ToolKey in receiver route table");
            }
            if (snapshot.put(r.route(), new RouteBinding(r, h)) != null) {
                throw new IllegalArgumentException("Duplicate route token in receiver route table");
            }
        }
        this.routesByToken = Map.copyOf(snapshot);
    }

    /**
     * Handles one authorized DEV-C01 {@code mcp.invoke} invocation on the target device.
     *
     * @param context authenticated DEV-C01 invocation context
     * @param input decoded wire input
     * @return stage resolving to a validated {@link DeviceOutput}
     */
    @Override
    public CompletionStage<DeviceOutput> handle(InvocationContext context, DeviceInput input) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(input, "input");
        if (coordinator.isSealed()) {
            return CompletableFuture.completedFuture(REFUSED_OUTPUT);
        }
        RouteBinding binding = routesByToken.get(input.route());
        if (binding == null) {
            return CompletableFuture.completedFuture(REFUSED_OUTPUT);
        }
        DeviceRoute route = binding.route;
        if (!route.target().equals(context.target())
                || !route.definition().key().version().equals(input.version())) {
            return CompletableFuture.completedFuture(REFUSED_OUTPUT);
        }
        long nowMs = clock.millis();
        if (context.options().deadlineMs() <= nowMs || context.principal().validUntilMs() <= nowMs) {
            return CompletableFuture.completedFuture(REFUSED_OUTPUT);
        }
        byte[] canonicalInputBytes;
        try {
            canonicalInputBytes = inputCodec.encode(input);
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.completedFuture(REFUSED_OUTPUT);
        }
        String digest = DispatchDigest.compute(
                context.principal().subject(),
                context.target(),
                DeviceMethod.INSTANCE.capability(),
                canonicalInputBytes);

        ReceiverExecution exec = new ReceiverExecution(context, input, binding, digest);
        coordinator.registerReceiver(exec);
        exec.start();
        return exec.outputFuture.minimalCompletionStage();
    }

    /** Generates a fresh 128-bit lowercase hex identifier for target-local correlation. */
    private static String randomHex128() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** Immutable route-to-handler binding. */
    private record RouteBinding(DeviceRoute route, ToolHandler handler) {}

    /** Single receiver-side invocation state machine enforcing SENT ordering and timer cleanup. */
    private final class ReceiverExecution implements ActiveReceiver {
        private final Object lock = new Object();
        private final InvocationContext context;
        private final DeviceInput input;
        private final RouteBinding binding;
        private final String digest;
        private final String localRequestRef = randomHex128();
        private final String localToolCallId = randomHex128();
        private final CompletableFuture<DeviceOutput> outputFuture = new CompletableFuture<>();
        private final CompletableFuture<Void> barrier = new CompletableFuture<>();
        private final AtomicBoolean cleanedUp = new AtomicBoolean();

        private volatile Identity attenuatedIdentity;
        private volatile CancelObserver cancelObserver;
        private volatile Flow.Subscription localProgressSub;
        private boolean sentResolved;
        private boolean sentOk;
        private boolean resultBuffered;
        private ToolResult bufferedResult;
        private Throwable bufferedError;

        /** Creates a receiver execution tracker. */
        ReceiverExecution(InvocationContext context, DeviceInput input, RouteBinding binding, String digest) {
            this.context = context;
            this.input = input;
            this.binding = binding;
            this.digest = digest;
        }

        /** Executes receive -> validate -> localPolicy -> RESERVED -> invoke -> SENT -> OBSERVED. */
        void start() {
            CompletionStage<Identity> receiveStage;
            try {
                receiveStage = authority.receive(context, binding.route, digest);
            } catch (Throwable ex) {
                finish(REFUSED_OUTPUT);
                return;
            }
            if (receiveStage == null) {
                finish(REFUSED_OUTPUT);
                return;
            }
            receiveStage.whenComplete((identity, err) -> {
                if (err != null || identity == null || !identity.expiresAt().isAfter(clock.instant())) {
                    finish(REFUSED_OUTPUT);
                    return;
                }
                this.attenuatedIdentity = identity;
                ToolRequest localReq = new ToolRequest(
                        binding.route.definition().key(),
                        input.argumentsJson(),
                        localToolCallId,
                        context.options().idempotencyKey(),
                        Instant.ofEpochMilli(context.options().deadlineMs()));
                try {
                    McpValidation.arguments(binding.route.definition(), localReq);
                } catch (Throwable invalid) {
                    finish(REFUSED_OUTPUT);
                    return;
                }
                Invocation localInvocation = new Invocation(
                        identity, localRequestRef, context.options().traceId(), localReq);
                policy.checkExecutionAllowed(localInvocation, binding.route).whenComplete((allowed, pErr) -> {
                    if (pErr != null || !Boolean.TRUE.equals(allowed) || coordinator.isSealed()) {
                        finish(REFUSED_OUTPUT);
                        return;
                    }
                    correlations.appendReserved(
                                    identity,
                                    localRequestRef,
                                    localToolCallId,
                                    context.options().requestId(),
                                    context.options().idempotencyKey(),
                                    digest)
                            .whenComplete((ignored, resErr) -> {
                                if (resErr != null) {
                                    coordinator.markDurabilityFailure();
                                    finish(REFUSED_OUTPUT);
                                    return;
                                }
                                if (context.cancellation().requested()) {
                                    appendObservedAndFinish(identity, CANCELLED_OUTPUT);
                                    return;
                                }
                                if (clock.millis() >= context.options().deadlineMs() || coordinator.isSealed()) {
                                    appendObservedAndFinish(identity, REFUSED_OUTPUT);
                                    return;
                                }
                                invokeLocalHandler(identity, localInvocation);
                            });
                });
            });
        }

        /** Invokes the host-local ToolHandler once, starts CancelObserver, and appends SENT. */
        private void invokeLocalHandler(Identity identity, Invocation localInvocation) {
            ToolCall localCall;
            try {
                localCall = binding.handler.invoke(localInvocation);
                if (localCall == null) {
                    throw new IllegalStateException("Local ToolHandler returned null ToolCall");
                }
            } catch (Throwable ex) {
                appendReconcileAndFinish(identity);
                return;
            }
            CancelObserver observer = new CancelObserver(context.cancellation(), localCall, worker);
            this.cancelObserver = observer;
            observer.start(timer);
            attachLocalProgressForwarder(localCall);

            localCall.result().whenComplete((res, err) -> onLocalResult(res, err));

            correlations.appendSent(
                            identity,
                            localRequestRef,
                            localToolCallId,
                            context.options().requestId(),
                            context.options().idempotencyKey(),
                            digest)
                    .whenComplete((ignored, sentErr) -> {
                        ToolResult earlyRes = null;
                        Throwable earlyErr = null;
                        boolean hadEarly = false;
                        synchronized (lock) {
                            sentResolved = true;
                            sentOk = (sentErr == null);
                            if (resultBuffered) {
                                hadEarly = true;
                                earlyRes = bufferedResult;
                                earlyErr = bufferedError;
                                resultBuffered = false;
                                bufferedResult = null;
                                bufferedError = null;
                            }
                        }
                        if (sentErr != null) {
                            coordinator.markDurabilityFailure();
                        }
                        if (hadEarly) {
                            processLocalTerminal(identity, earlyRes, earlyErr, sentErr == null);
                        }
                    });
        }

        /** Forwards local MCP progress encoded via DeviceProgressCodec on stream W to context.sink(). */
        private void attachLocalProgressForwarder(ToolCall localCall) {
            try {
                localCall.progress().subscribe(new Flow.Subscriber<>() {
                    /** Requests unbounded local progress samples. */
                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        localProgressSub = subscription;
                        subscription.request(Long.MAX_VALUE);
                    }

                    /** Encodes and offers progress on stream W = context.options().requestId(). */
                    @Override
                    public void onNext(Progress item) {
                        if (item == null || outputFuture.isDone()) {
                            return;
                        }
                        DeviceProgressCodec.encodePayload(item).ifPresent(payload -> {
                            try {
                                context.sink().offer(new io.github.izuloom.korda.device.Progress(
                                        context.options().requestId(), item.sequence(), payload));
                            } catch (Throwable ignored) {
                                // Nonblocking progress sink errors never disturb execution.
                            }
                        });
                    }

                    /** Ignores progress stream error. */
                    @Override
                    public void onError(Throwable throwable) {}

                    /** Ignores progress stream completion. */
                    @Override
                    public void onComplete() {}
                });
            } catch (Throwable ignored) {
                // Progress subscription failures never stop tool execution.
            }
        }

        /** Buffers early synchronous result until receiver SENT settles. */
        private void onLocalResult(ToolResult result, Throwable error) {
            stopWatchers();
            boolean proceed;
            boolean ok;
            synchronized (lock) {
                if (!sentResolved) {
                    if (!resultBuffered) {
                        resultBuffered = true;
                        bufferedResult = result;
                        bufferedError = error;
                    }
                    return;
                }
                proceed = true;
                ok = sentOk;
            }
            if (proceed) {
                processLocalTerminal(attenuatedIdentity, result, error, ok);
            }
        }

        /** Validates result, checks disclosure & 32 KiB wire cap, appends OBSERVED/RECONCILE. */
        private void processLocalTerminal(Identity identity, ToolResult result, Throwable error, boolean sentSucceeded) {
            if (outputFuture.isDone()) {
                return;
            }
            if (!sentSucceeded || error != null || result == null) {
                appendReconcileAndFinish(identity);
                return;
            }
            DeviceOutput candidate;
            try {
                McpValidation.result(binding.route.definition(), result);
                candidate = new DeviceOutput(
                        result.outcome(), result.content(), result.structuredJson(), result.receiptId());
                // Enforce strict 32,768-byte encoded wire ceiling without truncation (MD13).
                outputCodec.encode(candidate);
            } catch (Throwable invalidOrOversized) {
                appendReconcileAndFinish(identity);
                return;
            }
            policy.checkDisclosureAllowed(identity, binding.route).whenComplete((disclosed, dErr) -> {
                if (dErr != null || !Boolean.TRUE.equals(disclosed)) {
                    appendReconcileAndFinish(identity);
                    return;
                }
                appendObservedAndFinish(identity, candidate);
            });
        }

        /** Appends OBSERVED with canonical output digest before resolving caller. */
        private void appendObservedAndFinish(Identity identity, DeviceOutput output) {
            correlations.appendObserved(
                            identity,
                            localRequestRef,
                            localToolCallId,
                            context.options().requestId(),
                            context.options().idempotencyKey(),
                            digest,
                            output)
                    .whenComplete((ignored, err) -> {
                        if (err != null) {
                            coordinator.markDurabilityFailure();
                            finish(DeviceOutputCodec.MINIMAL_UNKNOWN);
                        } else {
                            finish(output);
                        }
                    });
        }

        /** Appends RECONCILE and returns minimal 34-byte UNKNOWN output without content leakage. */
        private void appendReconcileAndFinish(Identity identity) {
            correlations.appendReconcile(
                            identity,
                            localRequestRef,
                            localToolCallId,
                            context.options().requestId(),
                            context.options().idempotencyKey(),
                            digest)
                    .whenComplete((ignored, err) -> {
                        if (err != null) {
                            coordinator.markDurabilityFailure();
                        }
                        finish(DeviceOutputCodec.MINIMAL_UNKNOWN);
                    });
        }

        /** Requests cooperative cancel and cleans up timers if drain deadline expires. */
        @Override
        public void onDrainDeadline() {
            CancelObserver obs = cancelObserver;
            if (obs != null) {
                obs.triggerCancelOnce();
            }
            Identity id = attenuatedIdentity;
            if (!outputFuture.isDone()) {
                if (id != null) {
                    appendReconcileAndFinish(id);
                } else {
                    finish(DeviceOutputCodec.MINIMAL_UNKNOWN);
                }
            }
        }

        /** Returns drain cleanup barrier. */
        @Override
        public CompletableFuture<Void> completionBarrier() {
            return barrier;
        }

        /** Stops cancel polling timer and local progress subscription. */
        private void stopWatchers() {
            CancelObserver obs = cancelObserver;
            if (obs != null) {
                obs.stop();
            }
            Flow.Subscription sub = localProgressSub;
            localProgressSub = null;
            if (sub != null) {
                try {
                    sub.cancel();
                } catch (Throwable ignored) {
                    // Best-effort progress subscription disposal.
                }
            }
        }

        /** Resolves the receiver future, disposes timers, and releases drain tracking once. */
        private void finish(DeviceOutput output) {
            stopWatchers();
            outputFuture.complete(output);
            if (cleanedUp.compareAndSet(false, true)) {
                coordinator.unregisterReceiver(this);
                barrier.complete(null);
            }
        }
    }
}
