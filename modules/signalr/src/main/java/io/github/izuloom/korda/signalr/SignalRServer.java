package io.github.izuloom.korda.signalr;

import io.github.izuloom.korda.signalr.internal.binding.EndpointCatalog;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.ServerBackend;
import io.github.izuloom.korda.signalr.internal.binding.ServerBackendBridge;
import io.github.izuloom.korda.signalr.spi.Exchange;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Single-process SignalR server facade managing immutable hub endpoints, host exchanges, and graceful shutdown.
 */
public final class SignalRServer implements AutoCloseable {

    private final ServerBackend backend;

    /**
     * Wraps an initialized {@link ServerBackend}.
     *
     * @param backend validated server backend
     */
    private SignalRServer(ServerBackend backend) {
        this.backend = backend;
    }

    /**
     * Creates and activates a new server from a non-empty list of non-colliding endpoints, validated options,
     * and distinct borrowed executors.
     *
     * @param endpoints non-null, non-empty list of hub endpoints
     * @param options non-null server options
     * @param applicationExecutor non-null bounded asynchronous executor for application callbacks
     * @param scheduler non-null live scheduler distinct from {@code applicationExecutor}
     * @return newly activated server instance
     * @throws NullPointerException if any argument or endpoint entry is null
     * @throws IllegalArgumentException if endpoints are empty, paths collide, executors match, or scheduler is shut down
     */
    public static SignalRServer create(
            List<HubEndpoint> endpoints,
            ServerOptions options,
            Executor applicationExecutor,
            ScheduledExecutorService scheduler) {
        Objects.requireNonNull(endpoints, "endpoints");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(applicationExecutor, "applicationExecutor");
        Objects.requireNonNull(scheduler, "scheduler");

        List<HubEndpoint> snapshot = List.copyOf(endpoints);
        if (snapshot.isEmpty()) {
            throw new IllegalArgumentException("At least one HubEndpoint is required");
        }
        if (applicationExecutor == scheduler) {
            throw new IllegalArgumentException("applicationExecutor and scheduler must be distinct instances");
        }
        if (scheduler.isShutdown()) {
            throw new IllegalArgumentException("scheduler must not be shut down");
        }

        List<EndpointDescriptor> descriptors = new ArrayList<>(snapshot.size());
        for (HubEndpoint endpoint : snapshot) {
            descriptors.add(endpoint.descriptor());
        }
        EndpointCatalog catalog = new EndpointCatalog(descriptors);
        ServerBackend backend = ServerBackendBridge.createBackend(
                catalog, options, applicationExecutor, scheduler, HubFailure::create);
        return new SignalRServer(backend);
    }

    /**
     * Dispatches one host-supplied HTTP or WebSocket upgrade exchange across negotiation, WebSocket,
     * Server-Sent Events, Long Polling, and live Hub session routing. For WebSocket upgrade requests,
     * synchronously chooses either {@link Exchange#start} for pre-upgrade rejection or {@link Exchange#upgrade}
     * before returning on the caller thread. After shutdown starts, the returned stage fails asynchronously
     * with {@link HubFailure.Code#DISCONNECTED}.
     *
     * @param exchange non-null host exchange
     * @return observation-only completion stage tracking exchange completion
     * @throws NullPointerException if {@code exchange} or its request snapshot is null
     */
    public CompletionStage<Void> handle(Exchange exchange) {
        Objects.requireNonNull(exchange, "exchange");
        Objects.requireNonNull(exchange.request(), "exchange.request()");
        return backend.handle(exchange);
    }

    /**
     * Returns the client messaging capability scoped to the registered endpoint path.
     *
     * @param path non-null exact registered endpoint path
     * @return client delivery handle for {@code path}
     * @throws NullPointerException if {@code path} is null
     * @throws IllegalArgumentException if {@code path} is not registered on this server
     */
    public HubClients clients(String path) {
        Objects.requireNonNull(path, "path");
        return backend.clients(path);
    }

    /**
     * Returns the group management capability scoped to the registered endpoint path.
     *
     * @param path non-null exact registered endpoint path
     * @return group manager handle for {@code path}
     * @throws NullPointerException if {@code path} is null
     * @throws IllegalArgumentException if {@code path} is not registered on this server
     */
    public HubGroups groups(String path) {
        Objects.requireNonNull(path, "path");
        return backend.groups(path);
    }

    /**
     * Initiates idempotent graceful server shutdown without shutting down borrowed executors.
     *
     * @return observation-only completion stage settling with the shared terminal shutdown outcome
     */
    public CompletionStage<Void> shutdown() {
        return backend.shutdown();
    }

    /**
     * Initiates server shutdown without waiting for completion.
     */
    @Override
    public void close() {
        backend.shutdown();
    }
}
