package io.github.izuloom.korda.signalr.internal.runtime.session;

import io.github.izuloom.korda.signalr.HubClients;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubGroups;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.binding.EndpointCatalog;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import io.github.izuloom.korda.signalr.internal.binding.ServerBackend;
import io.github.izuloom.korda.signalr.internal.runtime.routing.HubDirectory;
import io.github.izuloom.korda.signalr.internal.transport.SessionCallbacks;
import io.github.izuloom.korda.signalr.internal.transport.SessionFactory;
import io.github.izuloom.korda.signalr.internal.transport.TransportEndCause;
import io.github.izuloom.korda.signalr.internal.transport.TransportEngine;
import io.github.izuloom.korda.signalr.internal.transport.TransportKind;
import io.github.izuloom.korda.signalr.internal.transport.TransportOutput;
import io.github.izuloom.korda.signalr.internal.transport.TransportSession;
import io.github.izuloom.korda.signalr.internal.transport.TransportSnapshot;
import io.github.izuloom.korda.signalr.internal.wire.json.JsonBodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.pack.MessagePackBodyCodec;
import io.github.izuloom.korda.signalr.spi.Exchange;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Full runtime {@link ServerBackend} assembly wiring {@link JsonBodyCodec}, {@link MessagePackBodyCodec},
 * per-path {@link HubDirectory} instances, {@link HubSession} creation via {@link SessionFactory}, and
 * {@link TransportEngine} with idempotent shutdown and test-observable resource snapshots.
 */
public final class ServerAssembly implements ServerBackend {

    private static final SecureRandom DEFAULT_RANDOM = new SecureRandom();

    /**
     * Point-in-time test-observable server resource snapshot across transport, per-path directories,
     * and live logical hub sessions.
     *
     * @param transport transport engine resource counters
     * @param directories immutable map of endpoint path to directory routing counters
     * @param liveSessions number of active or closing logical hub sessions not yet {@code CLOSED}
     * @param totalActiveTimers summed active protocol and operation timers across live sessions
     * @param totalRetainedInboundBytes summed retained inbound bytes across live sessions
     * @param totalQueuedOutboundBytes summed queued, in-flight, and stream-reserved outbound bytes
     * @param totalPendingReverseCalls summed pending reverse requests across live sessions
     * @param totalActiveUploads summed active upload stream bindings across live sessions
     * @param totalActiveStreams summed active streaming calls across live sessions
     */
    public record Snapshot(
            TransportSnapshot transport,
            Map<String, HubDirectory.Snapshot> directories,
            int liveSessions,
            int totalActiveTimers,
            long totalRetainedInboundBytes,
            long totalQueuedOutboundBytes,
            int totalPendingReverseCalls,
            int totalActiveUploads,
            int totalActiveStreams) {}

    private final EndpointCatalog catalog;
    private final ServerOptions options;
    private final Executor applicationExecutor;
    private final ScheduledExecutorService scheduler;
    private final FailureFactory failureFactory;
    private final LongSupplier nanoClock;
    private final Map<String, HubDirectory> directoriesByPath;
    private final TransportEngine transportEngine;
    private final Set<HubSession> liveSessions = ConcurrentHashMap.newKeySet();
    private final AtomicReference<CompletionStage<Void>> shutdownStage = new AtomicReference<>();

    /**
     * Constructs a production {@link ServerAssembly} matching {@link io.github.izuloom.korda.signalr.internal.binding.ServerBackendFactory},
     * backed by system monotonic time, UTC wall time, and CSPRNG entropy.
     *
     * @param catalog frozen validated endpoint catalog
     * @param options validated server timing and capacity options
     * @param applicationExecutor borrowed asynchronous executor for application callbacks (never shut down)
     * @param scheduler borrowed scheduled executor for alarms and short drain turns (never shut down)
     * @param failureFactory root-owned hub failure factory
     */
    public ServerAssembly(
            EndpointCatalog catalog,
            ServerOptions options,
            Executor applicationExecutor,
            ScheduledExecutorService scheduler,
            FailureFactory failureFactory) {
        this(
                catalog,
                options,
                applicationExecutor,
                scheduler,
                failureFactory,
                System::nanoTime,
                Instant::now,
                DEFAULT_RANDOM::nextBytes);
    }

    /**
     * Constructs a {@link ServerAssembly} with injectable monotonic clock, UTC clock, and entropy source
     * for deterministic testing.
     *
     * @param catalog frozen validated endpoint catalog
     * @param options validated server timing and capacity options
     * @param applicationExecutor borrowed asynchronous executor (never shut down)
     * @param scheduler borrowed scheduled executor (never shut down)
     * @param failureFactory root-owned hub failure factory
     * @param nanoClock monotonic nanosecond clock supplier
     * @param utcClock UTC wall-clock supplier for credential expiration
     * @param randomBytes random byte filler for connection identifiers and tokens
     */
    public ServerAssembly(
            EndpointCatalog catalog,
            ServerOptions options,
            Executor applicationExecutor,
            ScheduledExecutorService scheduler,
            FailureFactory failureFactory,
            LongSupplier nanoClock,
            Supplier<Instant> utcClock,
            Consumer<byte[]> randomBytes) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.options = Objects.requireNonNull(options, "options");
        this.applicationExecutor = Objects.requireNonNull(applicationExecutor, "applicationExecutor");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.failureFactory = Objects.requireNonNull(failureFactory, "failureFactory");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        Objects.requireNonNull(utcClock, "utcClock");
        Objects.requireNonNull(randomBytes, "randomBytes");

        LinkedHashMap<String, HubDirectory> dirs = new LinkedHashMap<>();
        for (EndpointDescriptor descriptor : catalog.endpoints()) {
            dirs.put(
                    descriptor.path(),
                    new HubDirectory(
                            descriptor.path(),
                            failureFactory,
                            JsonBodyCodec.INSTANCE,
                            MessagePackBodyCodec.INSTANCE));
        }
        this.directoriesByPath = Collections.unmodifiableMap(dirs);

        SessionFactory sessionFactory = this::openSession;
        this.transportEngine = new TransportEngine(
                catalog,
                options,
                sessionFactory,
                applicationExecutor,
                scheduler,
                failureFactory,
                nanoClock,
                utcClock,
                randomBytes);
    }

    /**
     * Dispatches one host-validated exchange to {@link TransportEngine}, failing closed with
     * {@link HubFailure.Code#DISCONNECTED} once shutdown has started.
     *
     * @param exchange non-null host exchange
     * @return observation-only completion stage settling when the exchange finishes
     */
    @Override
    public CompletionStage<Void> handle(Exchange exchange) {
        Objects.requireNonNull(exchange, "exchange");
        Objects.requireNonNull(exchange.request(), "exchange.request()");
        if (shutdownStage.get() != null) {
            return CompletableFuture.failedStage(
                    failureFactory.create(HubFailure.Code.DISCONNECTED, "Server is shutting down."));
        }
        return transportEngine.handle(exchange);
    }

    /**
     * Returns the endpoint-scoped {@link HubClients} facade for {@code path}.
     *
     * @param path exact registered endpoint path
     * @return client delivery handle
     * @throws NullPointerException if {@code path} is null
     * @throws IllegalArgumentException if {@code path} is unregistered
     */
    @Override
    public HubClients clients(String path) {
        return requireDirectory(path).clients();
    }

    /**
     * Returns the endpoint-scoped {@link HubGroups} facade for {@code path}.
     *
     * @param path exact registered endpoint path
     * @return group management handle
     * @throws NullPointerException if {@code path} is null
     * @throws IllegalArgumentException if {@code path} is unregistered
     */
    @Override
    public HubGroups groups(String path) {
        return requireDirectory(path).groups();
    }

    /**
     * Initiates idempotent graceful shutdown across all endpoint directories, {@link TransportEngine},
     * and all live {@link HubSession} instances, joining every session teardown outcome without shutting
     * down the borrowed application executor or scheduler.
     *
     * @return shared observation-only shutdown completion stage
     */
    @Override
    public CompletionStage<Void> shutdown() {
        CompletionStage<Void> existing = shutdownStage.get();
        if (existing != null) {
            return existing;
        }
        CompletableFuture<Void> created = new CompletableFuture<>();
        CompletionStage<Void> observationOnly = created.minimalCompletionStage();
        if (!shutdownStage.compareAndSet(null, observationOnly)) {
            return shutdownStage.get();
        }

        for (HubDirectory dir : directoriesByPath.values()) {
            dir.markShutdown();
        }

        List<CompletableFuture<Void>> stages = new ArrayList<>();
        AtomicBoolean anyTeardownFailure = new AtomicBoolean(false);

        CompletionStage<Void> transportShutdown;
        try {
            transportShutdown = Objects.requireNonNull(transportEngine.shutdown(), "transportEngine.shutdown returned null");
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable err) {
            anyTeardownFailure.set(true);
            transportShutdown = CompletableFuture.completedStage(null);
        }
        stages.add(observeOutcome(transportShutdown, anyTeardownFailure));

        for (HubSession session : new ArrayList<>(liveSessions)) {
            CompletionStage<Void> sessionEnd = session.end(TransportEndCause.SERVER_SHUTDOWN);
            stages.add(observeOutcome(sessionEnd, anyTeardownFailure));
        }

        CompletableFuture.allOf(stages.toArray(CompletableFuture[]::new)).whenComplete((_, _) -> {
            if (anyTeardownFailure.get()) {
                created.completeExceptionally(
                        failureFactory.create(
                                HubFailure.Code.INTERNAL, "Server shutdown observed one or more teardown failures."));
            } else {
                created.complete(null);
            }
        });

        return observationOnly;
    }

    /**
     * Returns an immutable test-observable resource snapshot across transport, directories, and sessions.
     *
     * @return server resource snapshot
     */
    public Snapshot snapshot() {
        LinkedHashMap<String, HubDirectory.Snapshot> dirSnapshots = new LinkedHashMap<>();
        for (Map.Entry<String, HubDirectory> entry : directoriesByPath.entrySet()) {
            dirSnapshots.put(entry.getKey(), entry.getValue().snapshot());
        }
        int timers = 0;
        long inboundBytes = 0L;
        long outboundBytes = 0L;
        int reverseCalls = 0;
        int uploads = 0;
        int streams = 0;
        int sessionCount = 0;
        for (HubSession session : liveSessions) {
            SessionSnapshot snap = session.snapshot();
            if (snap.state() != SessionLifecycleState.CLOSED) {
                sessionCount++;
                timers += snap.activeTimers();
                inboundBytes += snap.retainedInboundBytes();
                outboundBytes += snap.queuedOutboundBytes();
                reverseCalls += snap.pendingReverseCalls();
                uploads += snap.activeUploadStreams();
                streams += snap.activeStreamingCalls();
            }
        }
        return new Snapshot(
                transportEngine.snapshot(),
                Collections.unmodifiableMap(dirSnapshots),
                sessionCount,
                timers,
                inboundBytes,
                outboundBytes,
                reverseCalls,
                uploads,
                streams);
    }

    /**
     * Returns the immutable endpoint catalog bound to this server assembly.
     *
     * @return endpoint catalog
     */
    public EndpointCatalog catalog() {
        return catalog;
    }

    /**
     * Returns the per-path {@link HubDirectory} for {@code path} for internal runtime and test verification.
     *
     * @param path exact registered endpoint path
     * @return matching hub directory
     */
    public HubDirectory directory(String path) {
        return requireDirectory(path);
    }

    /**
     * Implements {@link SessionFactory#open} by instantiating and tracking a new {@link HubSession}.
     *
     * @param endpoint immutable registered endpoint descriptor
     * @param initialIdentity host-verified initial caller identity
     * @param connectionId server-generated public connection identifier
     * @param initialEpoch initial physical transport epoch
     * @param transportKind permanently bound transport kind
     * @param statefulReconnectNegotiated whether negotiation enabled stateful reconnect
     * @param initialWriter initial outbound transport writer
     * @param callbacks transport callbacks owned by the engine
     * @return newly created logical {@link HubSession}
     */
    TransportSession openSession(
            EndpointDescriptor endpoint,
            HubIdentity initialIdentity,
            String connectionId,
            long initialEpoch,
            TransportKind transportKind,
            boolean statefulReconnectNegotiated,
            TransportOutput initialWriter,
            SessionCallbacks callbacks) {
        HubDirectory directory = requireDirectory(endpoint.path());
        HubSession[] holder = new HubSession[1];
        HubSession session = new HubSession(
                endpoint,
                directory,
                options,
                initialIdentity,
                connectionId,
                initialEpoch,
                transportKind,
                statefulReconnectNegotiated,
                initialWriter,
                callbacks,
                JsonBodyCodec.INSTANCE,
                MessagePackBodyCodec.INSTANCE,
                applicationExecutor,
                scheduler,
                failureFactory,
                nanoClock,
                () -> {
                    if (holder[0] != null) {
                        liveSessions.remove(holder[0]);
                    }
                });
        holder[0] = session;
        liveSessions.add(session);
        if (shutdownStage.get() != null) {
            session.end(TransportEndCause.SERVER_SHUTDOWN);
        }
        return session;
    }

    /**
     * Looks up the {@link HubDirectory} registered at {@code path}, throwing {@link IllegalArgumentException}
     * if unregistered.
     *
     * @param path non-null exact endpoint path
     * @return registered directory
     */
    private HubDirectory requireDirectory(String path) {
        Objects.requireNonNull(path, "path");
        HubDirectory dir = directoriesByPath.get(path);
        if (dir == null) {
            throw new IllegalArgumentException("Unknown hub endpoint path");
        }
        return dir;
    }

    /**
     * Converts an arbitrary completion stage into a future that always completes normally while recording
     * any exceptional outcome into {@code failureFlag}.
     *
     * @param stage stage to observe
     * @param failureFlag flag set to {@code true} if {@code stage} fails
     * @return non-failing observation future
     */
    private static CompletableFuture<Void> observeOutcome(
            CompletionStage<Void> stage, AtomicBoolean failureFlag) {
        CompletableFuture<Void> marker = new CompletableFuture<>();
        stage.whenComplete((_, err) -> {
            if (err != null) {
                failureFlag.set(true);
            }
            marker.complete(null);
        });
        return marker;
    }
}
