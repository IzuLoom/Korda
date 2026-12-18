package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.device.DeviceClient;
import io.github.izuloom.korda.device.ServiceHandler;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.device.BridgeAuthority;
import io.github.izuloom.korda.mcp.device.Correlations;
import io.github.izuloom.korda.mcp.device.DeviceInput;
import io.github.izuloom.korda.mcp.device.DeviceOutput;
import io.github.izuloom.korda.mcp.device.DeviceRoute;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Internal runtime state and lifecycle coordinator backing
 * {@link io.github.izuloom.korda.mcp.device.McpDeviceBridge}.
 *
 * <p>Keeps all coordinator adapters and concurrency tracking inside {@code internal} so no
 * anonymous or internal-typed helper classes appear in the exported package.
 */
public final class BridgeState implements OutboundHandler.BridgeCoordinator, Receiver.ReceiverCoordinator {

    /** Maximum concurrent outbound calls admitted per bridge instance. */
    private static final int MAX_BRIDGE_CALLS = 32;

    /** Maximum concurrent outbound calls admitted per fixed route. */
    private static final int MAX_ROUTE_CALLS = 4;

    /** Default drain ceiling used by close in seconds. */
    private static final long CLOSE_DRAIN_SECONDS = 5L;

    private final DeviceClient client;
    private final BridgeAuthority authority;
    private final CorrelationWriter correlations;
    private final TargetPolicy targetPolicy;
    private final ScheduledExecutorService timer;
    private final Executor worker;
    private final Clock clock;

    private final Object admissionLock = new Object();
    private final Map<String, Integer> activeByRoute = new HashMap<>();
    private final Set<OutboundHandler.ActiveOutbound> activeOutbounds = ConcurrentHashMap.newKeySet();
    private final Set<Receiver.ActiveReceiver> activeReceivers = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean durabilityFailed = new AtomicBoolean();

    private int activeTotal;
    private volatile boolean sealed;
    private CompletableFuture<Void> drainFuture;

    /**
     * Constructs internal bridge runtime state borrowing host dependencies without performing I/O.
     *
     * @param client borrowed host device client
     * @param authority host security authority
     * @param journal append-only durable correlation journal
     * @param localPolicy local MCP visibility and execution policy
     * @param timer borrowed scheduler
     * @param worker borrowed bounded worker executor
     * @param clock host UTC clock
     */
    public BridgeState(
            DeviceClient client,
            BridgeAuthority authority,
            Correlations journal,
            ToolPolicy localPolicy,
            ScheduledExecutorService timer,
            Executor worker,
            Clock clock) {
        this.client = Objects.requireNonNull(client, "client");
        this.authority = Objects.requireNonNull(authority, "authority");
        this.correlations = new CorrelationWriter(Objects.requireNonNull(journal, "journal"));
        this.targetPolicy = new TargetPolicy(this.authority, Objects.requireNonNull(localPolicy, "localPolicy"),
                Objects.requireNonNull(clock, "clock"));
        this.timer = Objects.requireNonNull(timer, "timer");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.clock = clock;
    }

    /**
     * Validates {@code route} offline and builds an outbound {@link ToolHandler}.
     *
     * @param route fixed device route
     * @return outbound tool handler
     */
    public ToolHandler expose(DeviceRoute route) {
        Objects.requireNonNull(route, "route");
        if (sealed) {
            throw new McpFailure("CLOSED", "local");
        }
        McpValidation.definition(route.definition());
        return new OutboundHandler(
                route, client, authority, correlations, targetPolicy, timer, worker, clock, this);
    }

    /**
     * Snapshots 1..64 routes into an immutable receiver {@link ServiceHandler}.
     *
     * @param routes non-empty map of distinct routes and local tool handlers
     * @return immutable receiver service handler
     */
    public ServiceHandler<DeviceInput, DeviceOutput> receiver(Map<DeviceRoute, ToolHandler> routes) {
        Objects.requireNonNull(routes, "routes");
        if (sealed) {
            throw new McpFailure("CLOSED", "local");
        }
        return new Receiver(routes, authority, correlations, targetPolicy, timer, worker, clock, this);
    }

    /**
     * Seals admission and returns the single shared drain completion stage.
     *
     * @param deadline exclusive UTC instant capping the drain wait
     * @return shared drain completion stage
     */
    public CompletionStage<Void> drain(Instant deadline) {
        Objects.requireNonNull(deadline, "deadline");
        CompletableFuture<Void> shared;
        boolean startNow;
        synchronized (admissionLock) {
            if (drainFuture != null) {
                return drainFuture.minimalCompletionStage();
            }
            sealed = true;
            drainFuture = new CompletableFuture<>();
            shared = drainFuture;
            startNow = true;
        }
        if (startNow) {
            beginDrain(deadline, shared);
        }
        return shared.minimalCompletionStage();
    }

    /** Initiates the shared drain lifecycle with a 5-second ceiling. */
    public void close() {
        drain(clock.instant().plusSeconds(CLOSE_DRAIN_SECONDS));
    }

    /** Atomically reserves bridge-wide (32) and per-route (4) concurrency permits. */
    @Override
    public boolean tryAcquirePermit(String routeToken) {
        synchronized (admissionLock) {
            if (sealed || activeTotal >= MAX_BRIDGE_CALLS) {
                return false;
            }
            int perRoute = activeByRoute.getOrDefault(routeToken, 0);
            if (perRoute >= MAX_ROUTE_CALLS) {
                return false;
            }
            activeTotal++;
            activeByRoute.put(routeToken, perRoute + 1);
            return true;
        }
    }

    /** Releases both bridge-wide and per-route concurrency permits once. */
    @Override
    public void releasePermit(String routeToken) {
        synchronized (admissionLock) {
            activeTotal = Math.max(0, activeTotal - 1);
            int cur = activeByRoute.getOrDefault(routeToken, 0);
            if (cur <= 1) {
                activeByRoute.remove(routeToken);
            } else {
                activeByRoute.put(routeToken, cur - 1);
            }
        }
    }

    /** Returns whether admissions are sealed. */
    @Override
    public boolean isSealed() {
        return sealed;
    }

    /** Tracks an active outbound operation for drain. */
    @Override
    public void registerOutbound(OutboundHandler.ActiveOutbound active) {
        activeOutbounds.add(active);
    }

    /** Removes a settled outbound operation from drain tracking. */
    @Override
    public void unregisterOutbound(OutboundHandler.ActiveOutbound active) {
        activeOutbounds.remove(active);
    }

    /** Tracks an active receiver execution for drain. */
    @Override
    public void registerReceiver(Receiver.ActiveReceiver active) {
        activeReceivers.add(active);
    }

    /** Removes a completed receiver execution from drain tracking. */
    @Override
    public void unregisterReceiver(Receiver.ActiveReceiver active) {
        activeReceivers.remove(active);
    }

    /** Records missing journal durability confirmation. */
    @Override
    public void markDurabilityFailure() {
        durabilityFailed.set(true);
    }

    /** Coordinates drain wait, deadline expiry reconciliation, and final durability check. */
    private void beginDrain(Instant deadline, CompletableFuture<Void> shared) {
        List<OutboundHandler.ActiveOutbound> outSnapshot = new ArrayList<>(activeOutbounds);
        List<Receiver.ActiveReceiver> recSnapshot = new ArrayList<>(activeReceivers);
        List<CompletableFuture<Void>> barriers = new ArrayList<>(outSnapshot.size() + recSnapshot.size());
        for (OutboundHandler.ActiveOutbound o : outSnapshot) {
            barriers.add(o.completionBarrier());
        }
        for (Receiver.ActiveReceiver r : recSnapshot) {
            barriers.add(r.completionBarrier());
        }
        if (barriers.isEmpty()) {
            completeDrainStage(shared);
            return;
        }
        CompletableFuture<Void> allDone = CompletableFuture.allOf(barriers.toArray(CompletableFuture[]::new));
        long waitMs = Math.max(0L, deadline.toEpochMilli() - clock.millis());
        if (waitMs == 0L) {
            for (OutboundHandler.ActiveOutbound o : outSnapshot) {
                o.onDrainDeadlineReached();
            }
            for (Receiver.ActiveReceiver r : recSnapshot) {
                r.onDrainDeadline();
            }
            allDone.whenComplete((ignored, err) -> completeDrainStage(shared));
            return;
        }
        ScheduledFuture<?> deadlineTrigger = timer.schedule(() -> {
            for (OutboundHandler.ActiveOutbound o : outSnapshot) {
                o.onDrainDeadlineReached();
            }
            for (Receiver.ActiveReceiver r : recSnapshot) {
                r.onDrainDeadline();
            }
        }, waitMs, TimeUnit.MILLISECONDS);
        allDone.whenComplete((ignored, err) -> {
            deadlineTrigger.cancel(false);
            completeDrainStage(shared);
        });
    }

    /** Completes the shared drain future, failing with UNAVAILABLE if durability proof is missing. */
    private void completeDrainStage(CompletableFuture<Void> shared) {
        if (durabilityFailed.get()) {
            shared.completeExceptionally(new McpFailure("UNAVAILABLE", "local"));
        } else {
            shared.complete(null);
        }
    }
}
