package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubClients;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubGroups;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.spi.Exchange;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Default pre-assembly {@link ServerBackend} enforcing SR-API validation, observation-only stages, idempotent
 * shutdown, and fail-closed exchange semantics when no full transport/session runtime is attached yet.
 */
public final class DefaultServerBackend implements ServerBackend {

    private final EndpointCatalog catalog;
    private final FailureFactory failureFactory;
    private final Map<String, HubClients> clientsByPath;
    private final Map<String, HubGroups> groupsByPath;
    private final AtomicReference<CompletionStage<Void>> shutdownStage = new AtomicReference<>();

    /**
     * Constructs a default backend over a validated {@link EndpointCatalog}.
     *
     * @param catalog frozen validated endpoint catalog
     * @param options validated server options
     * @param applicationExecutor borrowed application executor (never shut down)
     * @param scheduler borrowed scheduler (never shut down)
     * @param failureFactory root-owned failure factory
     */
    public DefaultServerBackend(
            EndpointCatalog catalog,
            ServerOptions options,
            Executor applicationExecutor,
            ScheduledExecutorService scheduler,
            FailureFactory failureFactory) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(applicationExecutor, "applicationExecutor");
        Objects.requireNonNull(scheduler, "scheduler");
        this.failureFactory = Objects.requireNonNull(failureFactory, "failureFactory");

        LinkedHashMap<String, HubClients> clients = new LinkedHashMap<>();
        LinkedHashMap<String, HubGroups> groups = new LinkedHashMap<>();
        for (EndpointDescriptor descriptor : catalog.endpoints()) {
            clients.put(descriptor.path(), new DefaultHubClients());
            groups.put(descriptor.path(), new DefaultHubGroups());
        }
        this.clientsByPath = Collections.unmodifiableMap(clients);
        this.groupsByPath = Collections.unmodifiableMap(groups);
    }

    /**
     * Validates {@code exchange} and its request snapshot synchronously, failing closed with {@link HubFailure.Code#DISCONNECTED}
     * after shutdown or {@link HubFailure.Code#INTERNAL} when no transport runtime is attached.
     *
     * @param exchange non-null host exchange
     * @return observation-only failed stage
     */
    @Override
    public CompletionStage<Void> handle(Exchange exchange) {
        Objects.requireNonNull(exchange, "exchange");
        Objects.requireNonNull(exchange.request(), "exchange.request()");
        if (isShutdown()) {
            return failedStage(HubFailure.Code.DISCONNECTED, "Server is shutting down.");
        }
        return failedStage(HubFailure.Code.INTERNAL, "Transport runtime is not attached.");
    }

    /**
     * Returns the path-scoped {@link HubClients} capability or rejects unknown paths synchronously.
     *
     * @param path non-null exact endpoint path
     * @return clients facade for {@code path}
     */
    @Override
    public HubClients clients(String path) {
        Objects.requireNonNull(path, "path");
        HubClients handle = clientsByPath.get(path);
        if (handle == null) {
            throw new IllegalArgumentException("Unknown hub endpoint path");
        }
        return handle;
    }

    /**
     * Returns the path-scoped {@link HubGroups} capability or rejects unknown paths synchronously.
     *
     * @param path non-null exact endpoint path
     * @return groups facade for {@code path}
     */
    @Override
    public HubGroups groups(String path) {
        Objects.requireNonNull(path, "path");
        HubGroups handle = groupsByPath.get(path);
        if (handle == null) {
            throw new IllegalArgumentException("Unknown hub endpoint path");
        }
        return handle;
    }

    /**
     * Transitions idempotently to the shut-down state without closing borrowed executors, returning the same
     * observation-only completion stage on repeated calls.
     *
     * @return shared observation-only shutdown completion stage
     */
    @Override
    public CompletionStage<Void> shutdown() {
        CompletionStage<Void> existing = shutdownStage.get();
        if (existing != null) {
            return existing;
        }
        CompletionStage<Void> terminal = CompletableFuture.completedStage(null);
        if (shutdownStage.compareAndSet(null, terminal)) {
            return terminal;
        }
        return shutdownStage.get();
    }

    /**
     * Returns the immutable catalog owned by this backend.
     *
     * @return endpoint catalog
     */
    public EndpointCatalog catalog() {
        return catalog;
    }

    /**
     * Returns whether shutdown has been initiated.
     *
     * @return {@code true} once shutdown started
     */
    private boolean isShutdown() {
        return shutdownStage.get() != null;
    }

    /**
     * Creates an observation-only failed stage carrying a server-owned {@link HubFailure}.
     *
     * @param <T> stage value type
     * @param code failure category
     * @param summary sanitized single-line failure summary
     * @return observation-only failed stage
     */
    private <T> CompletionStage<T> failedStage(HubFailure.Code code, String summary) {
        return CompletableFuture.failedStage(failureFactory.create(code, summary));
    }

    /** Path-scoped {@link HubClients} implementation enforcing SR-API validation and shutdown rules. */
    private final class DefaultHubClients implements HubClients {

        /** Creates a path-scoped client delivery facade. */
        private DefaultHubClients() {}

        /**
         * Validates audience, target, and argument snapshot synchronously, completing normally for zero live
         * recipients or failing with {@link HubFailure.Code#DISCONNECTED} after shutdown.
         *
         * @param audience non-null recipient selector
         * @param target non-null non-empty client target name
         * @param arguments non-null list of non-null wire values
         * @return observation-only completion stage
         */
        @Override
        public CompletionStage<Void> send(HubAudience audience, String target, List<HubValue> arguments) {
            Objects.requireNonNull(audience, "audience");
            Objects.requireNonNull(target, "target");
            ValueChecks.copyHubValueList(arguments, "arguments");
            ValueChecks.requireNonEmptyScalarString(target, "target");
            if (isShutdown()) {
                return failedStage(HubFailure.Code.DISCONNECTED, "Server is shutting down.");
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Validates all reverse invocation preconditions synchronously before reporting shutdown, pre-cancellation,
         * or absent connection asynchronously via {@link HubFailure}.
         *
         * @param <R> expected result type
         * @param connectionId non-null non-empty connection identifier
         * @param target non-null non-empty client method name
         * @param arguments non-null list of non-null wire values
         * @param result non-null result codec
         * @param timeout non-null integral millisecond timeout in {@code [1, 86_400_000]}
         * @param cancellation non-null cancellation token
         * @return observation-only completion stage
         */
        @Override
        public <R> CompletionStage<R> invoke(
                String connectionId,
                String target,
                List<HubValue> arguments,
                HubCodec<R> result,
                Duration timeout,
                CancellationToken cancellation) {
            Objects.requireNonNull(connectionId, "connectionId");
            Objects.requireNonNull(target, "target");
            ValueChecks.copyHubValueList(arguments, "arguments");
            Objects.requireNonNull(result, "result");
            Objects.requireNonNull(timeout, "timeout");
            Objects.requireNonNull(cancellation, "cancellation");

            ValueChecks.requireNonEmptyWithoutIsoControl(connectionId, "connectionId");
            ValueChecks.requireNonEmptyScalarString(target, "target");
            ValueChecks.requireIntegralMillis(timeout, "timeout");

            if (isShutdown()) {
                return failedStage(HubFailure.Code.DISCONNECTED, "Server is shutting down.");
            }
            if (cancellation.isCancelled()) {
                return failedStage(HubFailure.Code.CANCELLED, "Invocation cancelled.");
            }
            return failedStage(HubFailure.Code.NOT_CONNECTED, "Connection is not connected.");
        }
    }

    /** Path-scoped {@link HubGroups} implementation enforcing SR-API validation and shutdown rules. */
    private final class DefaultHubGroups implements HubGroups {

        /** Creates a path-scoped group management facade. */
        private DefaultHubGroups() {}

        /**
         * Validates {@code connectionId} and {@code group} synchronously and completes normally for an absent
         * connection while live, or fails with {@link HubFailure.Code#DISCONNECTED} after shutdown.
         *
         * @param connectionId non-null non-empty logical connection identifier
         * @param group non-null routing group name
         * @return observation-only completion stage
         */
        @Override
        public CompletionStage<Void> add(String connectionId, String group) {
            Objects.requireNonNull(connectionId, "connectionId");
            Objects.requireNonNull(group, "group");
            ValueChecks.requireNonEmptyWithoutIsoControl(connectionId, "connectionId");
            ValueChecks.requireRoutingId(group, "group");
            if (isShutdown()) {
                return failedStage(HubFailure.Code.DISCONNECTED, "Server is shutting down.");
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Validates {@code connectionId} and {@code group} synchronously and completes normally for an absent
         * connection while live, or fails with {@link HubFailure.Code#DISCONNECTED} after shutdown.
         *
         * @param connectionId non-null non-empty logical connection identifier
         * @param group non-null routing group name
         * @return observation-only completion stage
         */
        @Override
        public CompletionStage<Void> remove(String connectionId, String group) {
            Objects.requireNonNull(connectionId, "connectionId");
            Objects.requireNonNull(group, "group");
            ValueChecks.requireNonEmptyWithoutIsoControl(connectionId, "connectionId");
            ValueChecks.requireRoutingId(group, "group");
            if (isShutdown()) {
                return failedStage(HubFailure.Code.DISCONNECTED, "Server is shutting down.");
            }
            return CompletableFuture.completedStage(null);
        }
    }
}
