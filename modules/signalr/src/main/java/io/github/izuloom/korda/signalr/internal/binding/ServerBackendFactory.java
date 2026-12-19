package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.ServerOptions;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Factory creating a {@link ServerBackend} once {@link io.github.izuloom.korda.signalr.SignalRServer#create}
 * has validated all public inputs and built the frozen {@link EndpointCatalog}.
 */
public interface ServerBackendFactory {

    /**
     * Creates a server backend from validated inputs and the root-owned {@link FailureFactory}.
     *
     * @param catalog frozen validated endpoint catalog
     * @param options validated server options
     * @param applicationExecutor borrowed application executor
     * @param scheduler borrowed distinct live scheduler
     * @param failureFactory root-owned hub failure factory
     * @return initialized server backend
     */
    ServerBackend create(
            EndpointCatalog catalog,
            ServerOptions options,
            Executor applicationExecutor,
            ScheduledExecutorService scheduler,
            FailureFactory failureFactory);
}
