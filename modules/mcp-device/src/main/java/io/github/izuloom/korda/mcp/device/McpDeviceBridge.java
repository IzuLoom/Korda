package io.github.izuloom.korda.mcp.device;

import io.github.izuloom.korda.device.DeviceClient;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.ServiceHandler;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.device.internal.BridgeState;
import io.github.izuloom.korda.mcp.device.internal.DeviceMethod;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Thread-safe MCP-to-Device bridge connecting explicit {@link DeviceRoute} definitions to a
 * host-supplied {@link DeviceClient} on the outbound side and to host-local {@link ToolHandler}s
 * on the receiver side.
 *
 * <p>Construction establishes no connection and grants no route. Outbound admission is bounded to
 * at most 4 active calls per route and 32 per bridge instance. The first {@link #drain(Instant)}
 * or {@link #close()} seals admission, shares a single drain stage across calls, awaits active
 * calls up to the deadline, persists uncertain outcomes, disposes owned timers and subscriptions,
 * and leaves borrowed client, authorities, executors and target handlers open.
 */
public final class McpDeviceBridge implements AutoCloseable {

    private final BridgeState state;

    /**
     * Constructs a bridge borrowing the host {@link DeviceClient}, {@link BridgeAuthority},
     * {@link Correlations} journal, local {@link ToolPolicy}, scheduler, worker executor and UTC
     * clock without performing I/O or registering routes.
     *
     * @param client borrowed host device client
     * @param authority host security authority issuing grants, receiving contexts and checking disclosure
     * @param journal append-only durable correlation journal
     * @param localPolicy local MCP visibility and execution policy
     * @param timer borrowed scheduler for deadlines and 100 ms cancel polling
     * @param worker borrowed bounded worker executor
     * @param clock host UTC clock
     * @throws NullPointerException if any dependency is null
     */
    public McpDeviceBridge(
            DeviceClient client,
            BridgeAuthority authority,
            Correlations journal,
            ToolPolicy localPolicy,
            ScheduledExecutorService timer,
            Executor worker,
            Clock clock) {
        this.state = new BridgeState(client, authority, journal, localPolicy, timer, worker, clock);
    }

    /**
     * Returns the immutable DEV-C01 {@link Method} descriptor for {@code mcp.invoke} v1
     * ({@code service="mcp"}, {@code methodId="invoke"}, {@code version=1},
     * {@code scope="mcp.invoke"}, {@code maxParallel=4}, {@code progress=true},
     * {@code cancellable=true}, schemas {@code mcp.invoke.input.v1} / {@code mcp.invoke.output.v1}).
     *
     * @return immutable {@code mcp.invoke} v1 method definition
     */
    public static Method<DeviceInput, DeviceOutput> method() {
        return DeviceMethod.INSTANCE;
    }

    /**
     * Returns an outbound MCP {@link ToolHandler} pinned to the exact fixed {@code route}.
     *
     * <p>Validates the route's {@link io.github.izuloom.korda.mcp.ToolDef} offline before returning.
     *
     * @param route immutable fixed route
     * @return outbound {@link ToolHandler} enforcing policy, schema, permits and correlations
     * @throws NullPointerException if {@code route} is null
     * @throws io.github.izuloom.korda.mcp.McpFailure with code {@code CLOSED} if this bridge is
     *     draining or closed, or {@code BAD_SCHEMA} if the route's tool definition is invalid
     */
    public ToolHandler expose(DeviceRoute route) {
        return state.expose(route);
    }

    /**
     * Snapshots 1..64 distinct {@link DeviceRoute} entries mapped to host-local
     * {@link ToolHandler}s into an immutable DEV-C01 {@link ServiceHandler} ready to register on
     * {@link io.github.izuloom.korda.device.Services} before manifest freeze.
     *
     * @param routes non-empty map of 1..64 distinct routes and local tool handlers
     * @return immutable DEV-C01 service handler
     * @throws NullPointerException if {@code routes} or any key/value is null
     * @throws IllegalArgumentException if {@code routes} is empty, exceeds 64 entries, has
     *     duplicate route tokens/tool keys, or attempts to chain an outbound device handler
     * @throws io.github.izuloom.korda.mcp.McpFailure with code {@code CLOSED} if this bridge is
     *     draining or closed, or {@code BAD_SCHEMA} if any route definition fails validation
     */
    public ServiceHandler<DeviceInput, DeviceOutput> receiver(Map<DeviceRoute, ToolHandler> routes) {
        return state.receiver(routes);
    }

    /**
     * Seals new acquisitions, awaits in-flight outbound and receiver operations until
     * {@code deadline}, requests pending stops, persists uncertain outcomes, disposes timers and
     * subscriptions, and returns a single shared completion stage across repeated invocations.
     *
     * <p>Fails with {@link io.github.izuloom.korda.mcp.McpFailure} {@code UNAVAILABLE} if journal
     * durability confirmation failed during execution or cleanup.
     *
     * @param deadline exclusive UTC instant capping the drain wait
     * @return shared drain completion stage
     * @throws NullPointerException if {@code deadline} is null
     */
    public CompletionStage<Void> drain(Instant deadline) {
        return state.drain(deadline);
    }

    /**
     * Initiates the shared nonblocking drain lifecycle with a 5-second ceiling while leaving all
     * borrowed host services, executors and target handlers active.
     */
    @Override
    public void close() {
        state.close();
    }
}
