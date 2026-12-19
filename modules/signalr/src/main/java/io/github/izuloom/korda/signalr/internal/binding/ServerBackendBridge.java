package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.ServerOptions;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;

/**
 * Internal seam connecting {@link io.github.izuloom.korda.signalr.SignalRServer} to the active
 * {@link ServerBackendFactory} without reflection or extra public API members.
 */
public final class ServerBackendBridge {

    /** Prevents instantiation of this static bridge utility. */
    private ServerBackendBridge() {}

    /**
     * Instantiates the active {@link ServerBackend} for a validated server configuration.
     *
     * @param catalog frozen validated endpoint catalog
     * @param options validated server options
     * @param applicationExecutor borrowed application executor
     * @param scheduler borrowed distinct live scheduler
     * @param failureFactory root-owned hub failure factory
     * @return constructed server backend
     */
    public static ServerBackend createBackend(
            EndpointCatalog catalog,
            ServerOptions options,
            Executor applicationExecutor,
            ScheduledExecutorService scheduler,
            FailureFactory failureFactory) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Executes {@code action} with a scoped {@link ServerBackendFactory} bound for the current thread.
     *
     * @param <T> result type of {@code action}
     * @param factory non-null backend factory to bind within {@code action}
     * @param action non-null supplier invoking {@link io.github.izuloom.korda.signalr.SignalRServer#create}
     * @return result returned by {@code action}
     */
    public static <T> T withFactory(ServerBackendFactory factory, Supplier<T> action) {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
