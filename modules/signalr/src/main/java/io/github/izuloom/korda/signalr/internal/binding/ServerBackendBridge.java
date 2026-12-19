package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.runtime.session.ServerAssembly;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Supplier;

/**
 * Internal seam connecting {@link io.github.izuloom.korda.signalr.SignalRServer} to the active
 * {@link ServerBackendFactory} via a thread-scoped JDK 27 {@link ScopedValue} without reflection or global mutation.
 */
public final class ServerBackendBridge {

    private static final ScopedValue<ServerBackendFactory> SCOPED_FACTORY = ScopedValue.newInstance();
    private static final ServerBackendFactory DEFAULT_FACTORY = ServerAssembly::new;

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
        ServerBackendFactory factory = SCOPED_FACTORY.isBound() ? SCOPED_FACTORY.get() : DEFAULT_FACTORY;
        return Objects.requireNonNull(
                factory.create(catalog, options, applicationExecutor, scheduler, failureFactory),
                "ServerBackendFactory returned null");
    }

    /**
     * Executes {@code action} with a scoped {@link ServerBackendFactory} bound for the current execution scope.
     *
     * @param <T> result type of {@code action}
     * @param factory non-null backend factory to bind within {@code action}
     * @param action non-null supplier invoking {@link io.github.izuloom.korda.signalr.SignalRServer#create}
     * @return result returned by {@code action}
     */
    public static <T> T withFactory(ServerBackendFactory factory, Supplier<T> action) {
        Objects.requireNonNull(factory, "factory");
        Objects.requireNonNull(action, "action");
        return ScopedValue.where(SCOPED_FACTORY, factory).call(action::get);
    }
}
