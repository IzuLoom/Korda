package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.binding.EndpointCatalog;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Single-process SignalR HTTP transport engine owning route admission, negotiation, token lookup, transport epochs,
 * request serialization, flow control, deadlines, and disposal.
 */
public final class TransportEngine {

    private static final SecureRandom DEFAULT_RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();

    private final EndpointCatalog catalog;
    private final ServerOptions options;
    private final SessionFactory sessionFactory;
    private final Executor applicationExecutor;
    private final ScheduledExecutorService scheduler;
    private final FailureFactory failureFactory;
    private final LongSupplier nanoClock;
    private final Supplier<Instant> utcClock;
    private final Consumer<byte[]> randomBytes;

    private final ConcurrentHashMap<String, ConnectionSlot> connectionsByToken = new ConcurrentHashMap<>();
    private final Set<String> activePublicIds = ConcurrentHashMap.newKeySet();
    private final Set<ConnectionSlot> liveSlots = ConcurrentHashMap.newKeySet();

    private final AtomicInteger permitsInUse = new AtomicInteger(0);
    private final AtomicInteger activeReservations = new AtomicInteger(0);
    private final AtomicInteger attachedConnections = new AtomicInteger(0);
    private final AtomicInteger detachedConnections = new AtomicInteger(0);
    private final AtomicInteger drainingPolls = new AtomicInteger(0);
    private final AtomicInteger activeBodyReaders = new AtomicInteger(0);
    private final AtomicLong queuedOutboundBytes = new AtomicLong(0L);
    private final AtomicInteger scheduledTimers = new AtomicInteger(0);

    private final AtomicReference<CompletionStage<Void>> shutdownStage = new AtomicReference<>();

    /**
     * Creates a production transport engine backed by system monotonic time, UTC wall time, and CSPRNG entropy.
     *
     * @param catalog immutable registered endpoint catalog
     * @param options validated server timing and capacity options
     * @param sessionFactory factory creating logical hub sessions on initial attachment
     * @param applicationExecutor borrowed asynchronous executor for session and callback work
     * @param scheduler borrowed scheduled executor for transport deadlines
     * @param failureFactory factory constructing categorized {@link HubFailure} values
     */
    public TransportEngine(
            EndpointCatalog catalog,
            ServerOptions options,
            SessionFactory sessionFactory,
            Executor applicationExecutor,
            ScheduledExecutorService scheduler,
            FailureFactory failureFactory) {
        this(
                catalog,
                options,
                sessionFactory,
                applicationExecutor,
                scheduler,
                failureFactory,
                System::nanoTime,
                Instant::now,
                DEFAULT_RANDOM::nextBytes);
    }

    /**
     * Creates a transport engine with explicit monotonic clock, UTC wall clock, and entropy sources for deterministic
     * testing.
     *
     * @param catalog immutable registered endpoint catalog
     * @param options validated server timing and capacity options
     * @param sessionFactory factory creating logical hub sessions on initial attachment
     * @param applicationExecutor borrowed asynchronous executor for session and callback work
     * @param scheduler borrowed scheduled executor for transport deadlines
     * @param failureFactory factory constructing categorized {@link HubFailure} values
     * @param nanoClock monotonic nanosecond clock for transport deadlines
     * @param utcClock UTC instant supplier for credential expiration checks
     * @param randomBytes random byte filler generating 128-bit connection identifiers and tokens
     */
    public TransportEngine(
            EndpointCatalog catalog,
            ServerOptions options,
            SessionFactory sessionFactory,
            Executor applicationExecutor,
            ScheduledExecutorService scheduler,
            FailureFactory failureFactory,
            LongSupplier nanoClock,
            Supplier<Instant> utcClock,
            Consumer<byte[]> randomBytes) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.options = Objects.requireNonNull(options, "options");
        this.sessionFactory = Objects.requireNonNull(sessionFactory, "sessionFactory");
        this.applicationExecutor = Objects.requireNonNull(applicationExecutor, "applicationExecutor");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.failureFactory = Objects.requireNonNull(failureFactory, "failureFactory");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.utcClock = Objects.requireNonNull(utcClock, "utcClock");
        this.randomBytes = Objects.requireNonNull(randomBytes, "randomBytes");
    }

    /**
     * Dispatches one host-validated HTTP or WebSocket exchange through admission, routing, and transport execution.
     * For WebSocket upgrade requests, synchronously invokes either {@link Exchange#start(int, java.util.Map)} or
     * {@link Exchange#upgrade(io.github.izuloom.korda.signalr.spi.SocketListener)} on the calling thread before
     * returning.
     *
     * @param exchange non-null host exchange bridge
     * @return observation-only completion stage settling when the exchange finishes
     */
    public CompletionStage<Void> handle(Exchange exchange) {
        Objects.requireNonNull(exchange, "exchange");
        TransportRequest request = Objects.requireNonNull(exchange.request(), "exchange.request()");
        if (isShuttingDown()) {
            return CompletableFuture.failedStage(
                    failureFactory.create(HubFailure.Code.DISCONNECTED, "Server is shutting down."));
        }

        RouteMatch route = resolveRoute(request.path());
        if (route == null) {
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, false);
        }

        EndpointDescriptor endpoint = route.endpoint;
        if (route.kind == RouteKind.REFRESH && !endpoint.authenticationRefresh()) {
            if ("POST".equals(request.method())) {
                return TransportConstants.writeJsonResponse(
                        exchange, 404, NegotiationCodec.encodeRefreshError("refresh_disabled"), false);
            }
            return TransportConstants.writePlainResponse(exchange, 404, TransportConstants.EMPTY_BYTES, false);
        }

        boolean isLpGet = isOrdinaryLongPollGet(route.kind, request);

        // Admission checks precede all allocations, lookups, upgrades, or reader cancellations
        CompletionStage<Void> admissionFailure = checkAdmission(exchange, endpoint, request.identity(), isLpGet);
        if (admissionFailure != null) {
            return admissionFailure;
        }

        return switch (route.kind) {
            case NEGOTIATE -> handleNegotiate(exchange, endpoint, request);
            case REFRESH -> handleRefresh(exchange, endpoint, request);
            case HUB -> handleHubRoute(exchange, endpoint, request, isLpGet);
        };
    }

    /**
     * Initiates idempotent engine shutdown, stopping new admissions and terminating all reservations, sessions, and
     * draining polls without shutting down borrowed executors.
     *
     * @return shared observation-only completion stage settling when all transport resources are released
     */
    public CompletionStage<Void> shutdown() {
        CompletionStage<Void> existing = shutdownStage.get();
        if (existing != null) {
            return existing;
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        CompletionStage<Void> observation = future.minimalCompletionStage();
        if (!shutdownStage.compareAndSet(null, observation)) {
            return shutdownStage.get();
        }

        List<ConnectionSlot> snapshot = new ArrayList<>(liveSlots);
        List<CompletableFuture<Void>> retirements = new ArrayList<>(snapshot.size());
        for (ConnectionSlot slot : snapshot) {
            retirements.add(slot.retiredFuture());
            try {
                slot.shutdownSlot();
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
            }
        }

        if (retirements.isEmpty()) {
            future.complete(null);
        } else {
            CompletableFuture.allOf(retirements.toArray(CompletableFuture[]::new))
                    .whenComplete((ignored, err) -> future.complete(null));
        }
        return observation;
    }

    /**
     * Returns a point-in-time snapshot of transport resource ownership counters for diagnostics and verification.
     *
     * @return immutable resource snapshot
     */
    public TransportSnapshot snapshot() {
        return new TransportSnapshot(
                activeReservations.get(),
                attachedConnections.get(),
                detachedConnections.get(),
                drainingPolls.get(),
                permitsInUse.get(),
                activeBodyReaders.get(),
                queuedOutboundBytes.get(),
                scheduledTimers.get());
    }

    /**
     * Returns a redacted diagnostic representation omitting endpoint paths, tokens, and caller identities.
     *
     * @return redacted diagnostic summary
     */
    @Override
    public String toString() {
        return "TransportEngine[endpoints=" + catalog.endpoints().size() + ", permits=" + permitsInUse.get() + "]";
    }

    // -------------------------------------------------------------------------
    // Route handlers
    // -------------------------------------------------------------------------

    /**
     * Handles {@code P/negotiate} requests including version parsing, capacity reservation, collision-retried token
     * generation, and rollback on failed response delivery.
     *
     * @param exchange host exchange
     * @param endpoint resolved endpoint
     * @param request immutable request snapshot
     * @return observation-only completion stage
     */
    private CompletionStage<Void> handleNegotiate(
            Exchange exchange, EndpointDescriptor endpoint, TransportRequest request) {
        if (!"POST".equals(request.method())) {
            return TransportConstants.writePlainResponse(exchange, 405, TransportConstants.EMPTY_BYTES, false);
        }

        NegotiationCodec.VersionParseResult versionResult = NegotiationCodec.parseNegotiateVersion(request);
        if (!versionResult.isValid()) {
            return TransportConstants.writeJsonResponse(exchange, 200, versionResult.errorJson(), false);
        }

        int version = versionResult.version();
        boolean useStatefulReconnect = NegotiationCodec.parseUseStatefulReconnect(request)
                && endpoint.statefulReconnect()
                && version == 1
                && request.webSocketAvailable();

        if (!tryAcquirePermit()) {
            return TransportConstants.writePlainResponse(exchange, 503, TransportConstants.EMPTY_BYTES, false);
        }

        ConnectionSlot slot = allocateAndPublishNegotiatedSlot(
                endpoint, version, useStatefulReconnect, request.identity());
        if (slot == null) {
            permitsInUse.decrementAndGet();
            return TransportConstants.writePlainResponse(exchange, 500, TransportConstants.EMPTY_BYTES, false);
        }

        slot.armReservationTimer();

        OptionalInt tokenLifetime = endpoint.authenticationRefresh()
                ? NegotiationCodec.computeTokenLifetimeSeconds(request.identity(), utcNow())
                : OptionalInt.empty();
        byte[] json = NegotiationCodec.encodeNegotiateSuccess(
                version,
                slot.connectionId(),
                version > 0 ? slot.lookupToken() : null,
                useStatefulReconnect,
                request.webSocketAvailable(),
                tokenLifetime);

        return writeNegotiateResponseWithRollback(exchange, slot, json);
    }

    /**
     * Handles enabled {@code P/refresh} requests with exact JSON error codes and plain 405 for unsupported methods.
     *
     * @param exchange host exchange
     * @param endpoint resolved endpoint
     * @param request immutable request snapshot
     * @return observation-only completion stage
     */
    private CompletionStage<Void> handleRefresh(
            Exchange exchange, EndpointDescriptor endpoint, TransportRequest request) {
        if (!"POST".equals(request.method())) {
            return TransportConstants.writePlainResponse(exchange, 405, TransportConstants.EMPTY_BYTES, false);
        }
        String token = extractRequiredId(request);
        if (token == null) {
            return TransportConstants.writeJsonResponse(
                    exchange, 400, NegotiationCodec.encodeRefreshError("missing_connection_token"), false);
        }
        ConnectionSlot slot = lookupSlot(endpoint, token);
        if (slot == null) {
            return TransportConstants.writeJsonResponse(
                    exchange, 404, NegotiationCodec.encodeRefreshError("connection_not_found"), false);
        }
        return slot.handleExplicitRefresh(exchange);
    }

    /**
     * Dispatches {@code GET}, {@code POST}, and {@code DELETE} on the registered hub route {@code P}.
     *
     * @param exchange host exchange
     * @param endpoint resolved endpoint
     * @param request immutable request snapshot
     * @param isLpGet {@code true} if this request is an ordinary Long Polling GET
     * @return observation-only completion stage
     */
    private CompletionStage<Void> handleHubRoute(
            Exchange exchange, EndpointDescriptor endpoint, TransportRequest request, boolean isLpGet) {
        String method = request.method();
        if ("GET".equals(method)) {
            boolean wantsSse = TransportConstants.acceptsEventStream(request);
            boolean wantsWs = request.webSocketUpgrade();

            if (wantsSse && wantsWs) {
                return TransportConstants.writePlainResponse(exchange, 400, TransportConstants.EMPTY_BYTES, false);
            }
            if (wantsWs) {
                return handleWebSocketGet(exchange, endpoint, request);
            }
            if (wantsSse) {
                String token = extractRequiredId(request);
                if (token == null) {
                    return TransportConstants.writePlainResponse(
                            exchange, 400, TransportConstants.BODY_CONNECTION_ID_REQUIRED, false);
                }
                ConnectionSlot slot = lookupSlot(endpoint, token);
                if (slot == null) {
                    return TransportConstants.writePlainResponse(
                            exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
                }
                return slot.handleSse(exchange);
            }
            // Ordinary Long Polling GET
            String token = extractRequiredId(request);
            if (token == null) {
                return TransportConstants.writePlainResponse(
                        exchange, 400, TransportConstants.BODY_CONNECTION_ID_REQUIRED, true);
            }
            ConnectionSlot slot = lookupSlot(endpoint, token);
            if (slot == null) {
                return TransportConstants.writePlainResponse(
                        exchange, 404, TransportConstants.BODY_NO_CONNECTION, true);
            }
            return slot.handleLongPollGet(exchange);
        }

        if ("POST".equals(method)) {
            String token = extractRequiredId(request);
            if (token == null) {
                return TransportConstants.writePlainResponse(
                        exchange, 400, TransportConstants.BODY_CONNECTION_ID_REQUIRED, false);
            }
            ConnectionSlot slot = lookupSlot(endpoint, token);
            if (slot == null) {
                return TransportConstants.writePlainResponse(
                        exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
            }
            return slot.handlePostUpload(exchange);
        }

        if ("DELETE".equals(method)) {
            String token = extractRequiredId(request);
            if (token == null) {
                return TransportConstants.writePlainResponse(
                        exchange, 400, TransportConstants.BODY_CONNECTION_ID_REQUIRED, false);
            }
            ConnectionSlot slot = lookupSlot(endpoint, token);
            if (slot == null) {
                return TransportConstants.writePlainResponse(
                        exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
            }
            return slot.handleDelete(exchange);
        }

        return TransportConstants.writePlainResponse(exchange, 405, TransportConstants.EMPTY_BYTES, isLpGet);
    }

    /**
     * Handles both direct (absent {@code id}) and negotiated ({@code id=...}) WebSocket upgrades synchronously on the
     * caller thread.
     *
     * @param exchange host WS exchange
     * @param endpoint resolved endpoint
     * @param request immutable request snapshot
     * @return observation-only completion stage
     */
    private CompletionStage<Void> handleWebSocketGet(
            Exchange exchange, EndpointDescriptor endpoint, TransportRequest request) {
        if (!request.webSocketAvailable()) {
            return TransportConstants.writePlainResponse(
                    exchange,
                    404,
                    TransportConstants.transportUnavailableBody(TransportKind.WEBSOCKETS),
                    false);
        }

        List<String> idValues = request.query().get("id");
        if (idValues == null) {
            // Direct WebSocket without negotiation
            if (!tryAcquirePermit()) {
                return TransportConstants.writePlainResponse(exchange, 503, TransportConstants.EMPTY_BYTES, false);
            }
            ConnectionSlot slot = allocateAndPublishDirectWsSlot(endpoint, request.identity());
            if (slot == null) {
                permitsInUse.decrementAndGet();
                return TransportConstants.writePlainResponse(exchange, 500, TransportConstants.EMPTY_BYTES, false);
            }
            return slot.handleDirectWebSocket(exchange);
        }

        String token = idValues.getFirst();
        if (token.isEmpty()) {
            // Explicitly empty id="" is rejected as missing to avoid unintended direct WS creation
            return TransportConstants.writePlainResponse(
                    exchange, 400, TransportConstants.BODY_CONNECTION_ID_REQUIRED, false);
        }

        ConnectionSlot slot = lookupSlot(endpoint, token);
        if (slot == null) {
            return TransportConstants.writePlainResponse(
                    exchange, 404, TransportConstants.BODY_NO_CONNECTION, false);
        }
        return slot.handleNegotiatedWebSocket(exchange);
    }

    // -------------------------------------------------------------------------
    // Admission, lookup, token generation, and capacity helpers
    // -------------------------------------------------------------------------

    /**
     * Enforces credential UTC expiration (401) and {@link io.github.izuloom.korda.signalr.HubAccess#allowConnection}
     * (403) before any slot allocation, token lookup, upgrade, or cancellation side effect.
     *
     * @param exchange host exchange
     * @param endpoint resolved endpoint
     * @param identity verified caller identity
     * @param isLpGet {@code true} to include LP no-cache headers on rejection
     * @return rejection completion stage, or {@code null} when admitted
     */
    private CompletionStage<Void> checkAdmission(
            Exchange exchange, EndpointDescriptor endpoint, HubIdentity identity, boolean isLpGet) {
        if (identity.expiresAt().isPresent() && !identity.expiresAt().get().isAfter(utcNow())) {
            return TransportConstants.writePlainResponse(exchange, 401, TransportConstants.EMPTY_BYTES, isLpGet);
        }
        boolean allowed;
        try {
            allowed = endpoint.access().allowConnection(endpoint.path(), identity);
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
            allowed = false;
        }
        if (!allowed) {
            return TransportConstants.writePlainResponse(exchange, 403, TransportConstants.EMPTY_BYTES, isLpGet);
        }
        return null;
    }

    /**
     * Resolves an exact canonical request path to a registered hub route, {@code /negotiate}, or {@code /refresh}.
     *
     * @param path canonical request path
     * @return matched route and endpoint, or {@code null} if unmapped
     */
    private RouteMatch resolveRoute(String path) {
        Optional<EndpointDescriptor> direct = catalog.findEndpoint(path);
        if (direct.isPresent()) {
            return new RouteMatch(RouteKind.HUB, direct.get());
        }
        if (path.endsWith("/negotiate")) {
            String base = path.substring(0, path.length() - "/negotiate".length());
            Optional<EndpointDescriptor> ep = catalog.findEndpoint(base);
            if (ep.isPresent()) {
                return new RouteMatch(RouteKind.NEGOTIATE, ep.get());
            }
        } else if (path.endsWith("/refresh")) {
            String base = path.substring(0, path.length() - "/refresh".length());
            Optional<EndpointDescriptor> ep = catalog.findEndpoint(base);
            if (ep.isPresent()) {
                return new RouteMatch(RouteKind.REFRESH, ep.get());
            }
        }
        return null;
    }

    /**
     * Determines whether a request on a mapped route is an ordinary Long Polling GET requiring LP no-cache headers
     * even on error responses.
     *
     * @param kind resolved route kind
     * @param request immutable request snapshot
     * @return {@code true} for ordinary LP GET
     */
    private static boolean isOrdinaryLongPollGet(RouteKind kind, TransportRequest request) {
        return kind == RouteKind.HUB
                && "GET".equals(request.method())
                && !request.webSocketUpgrade()
                && !TransportConstants.acceptsEventStream(request);
    }

    /**
     * Extracts a non-empty required {@code id} query parameter value.
     *
     * @param request immutable request snapshot
     * @return non-empty opaque token, or {@code null} if absent or empty
     */
    private static String extractRequiredId(TransportRequest request) {
        List<String> values = request.query().get("id");
        if (values == null || values.isEmpty()) {
            return null;
        }
        String value = values.getFirst();
        return value.isEmpty() ? null : value;
    }

    /**
     * Looks up a connection slot by opaque lookup token and verifies exact endpoint affinity.
     *
     * @param endpoint expected registered endpoint descriptor
     * @param token opaque lookup token
     * @return matching connection slot, or {@code null} if absent or bound to another endpoint
     */
    private ConnectionSlot lookupSlot(EndpointDescriptor endpoint, String token) {
        ConnectionSlot slot = connectionsByToken.get(token);
        if (slot == null || slot.endpoint() != endpoint) {
            return null;
        }
        return slot;
    }

    /**
     * Atomically acquires one capacity permit below the 4,096 process-wide ceiling.
     *
     * @return {@code true} if a permit was acquired, {@code false} if saturated
     */
    private boolean tryAcquirePermit() {
        while (true) {
            int current = permitsInUse.get();
            if (current >= TransportConstants.MAX_CAPACITY) {
                return false;
            }
            if (permitsInUse.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    /**
     * Generates collision-free 128-bit base64url connection identifier and (for v1) distinct private token, publishing
     * the reserved slot atomically.
     *
     * @param endpoint owning endpoint
     * @param version negotiated version (0 or 1)
     * @param useStatefulReconnect effective stateful reconnect flag
     * @param identity verified caller identity
     * @return published slot, or {@code null} if retry budget was exhausted
     */
    private ConnectionSlot allocateAndPublishNegotiatedSlot(
            EndpointDescriptor endpoint, int version, boolean useStatefulReconnect, HubIdentity identity) {
        boolean hasPrivateToken = version > 0;
        for (int attempt = 0; attempt < TransportConstants.MAX_TOKEN_RETRIES; attempt++) {
            String connectionId = generateRandomId();
            if (connectionsByToken.containsKey(connectionId) || !activePublicIds.add(connectionId)) {
                continue;
            }
            String lookupToken;
            if (hasPrivateToken) {
                lookupToken = generateDistinctToken(connectionId);
                if (lookupToken == null) {
                    activePublicIds.remove(connectionId);
                    continue;
                }
            } else {
                lookupToken = connectionId;
            }

            ConnectionSlot slot = new ConnectionSlot(
                    this,
                    endpoint,
                    connectionId,
                    lookupToken,
                    hasPrivateToken,
                    false,
                    useStatefulReconnect,
                    identity,
                    ConnectionSlot.State.RESERVED);
            if (connectionsByToken.putIfAbsent(lookupToken, slot) == null) {
                liveSlots.add(slot);
                return slot;
            }
            // Collision on lookup token: roll back state counter & public ID and retry
            onStateTransition(ConnectionSlot.State.RESERVED, ConnectionSlot.State.REMOVED);
            activePublicIds.remove(connectionId);
        }
        return null;
    }

    /**
     * Allocates and publishes a direct WebSocket slot with a fresh v0-style identifier and no private token.
     *
     * @param endpoint owning endpoint
     * @param identity verified caller identity
     * @return published slot, or {@code null} if retry budget was exhausted
     */
    private ConnectionSlot allocateAndPublishDirectWsSlot(EndpointDescriptor endpoint, HubIdentity identity) {
        for (int attempt = 0; attempt < TransportConstants.MAX_TOKEN_RETRIES; attempt++) {
            String connectionId = generateRandomId();
            if (connectionsByToken.containsKey(connectionId) || !activePublicIds.add(connectionId)) {
                continue;
            }
            ConnectionSlot slot = new ConnectionSlot(
                    this,
                    endpoint,
                    connectionId,
                    connectionId,
                    false,
                    true,
                    false,
                    identity,
                    ConnectionSlot.State.ATTACHED);
            if (connectionsByToken.putIfAbsent(connectionId, slot) == null) {
                liveSlots.add(slot);
                return slot;
            }
            onStateTransition(ConnectionSlot.State.ATTACHED, ConnectionSlot.State.REMOVED);
            activePublicIds.remove(connectionId);
        }
        return null;
    }

    /**
     * Generates a private v1 connection token guaranteed distinct from {@code connectionId} and currently active IDs.
     *
     * @param connectionId public connection identifier to avoid matching
     * @return distinct 22-character base64url token, or {@code null} if retries exhausted
     */
    private String generateDistinctToken(String connectionId) {
        for (int i = 0; i < TransportConstants.MAX_TOKEN_RETRIES; i++) {
            String candidate = generateRandomId();
            if (!candidate.equals(connectionId)
                    && !activePublicIds.contains(candidate)
                    && !connectionsByToken.containsKey(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Generates one 128-bit random identifier encoded as 22 unpadded base64url characters.
     *
     * @return 22-character base64url string
     */
    private String generateRandomId() {
        byte[] bytes = new byte[TransportConstants.TOKEN_RANDOM_BYTES];
        randomBytes.accept(bytes);
        return BASE64_URL.encodeToString(bytes);
    }

    /**
     * Writes the negotiation JSON response and rolls back the reservation if delivery fails while still unclaimed.
     *
     * @param exchange host exchange
     * @param slot reserved connection slot
     * @param json compact UTF-8 negotiation JSON
     * @return observation-only completion stage
     */
    private CompletionStage<Void> writeNegotiateResponseWithRollback(
            Exchange exchange, ConnectionSlot slot, byte[] json) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        CompletionStage<Void> startStage;
        try {
            startStage = exchange.start(200, TransportConstants.jsonHeaders(json.length, false));
        } catch (Throwable t) {
            TransportConstants.rethrowIfFatal(t);
            slot.removeIfUnclaimedReservation();
            TransportConstants.safeAbort(exchange);
            done.complete(null);
            return done.minimalCompletionStage();
        }
        startStage.whenComplete((ignored, startErr) -> {
            if (startErr != null) {
                slot.removeIfUnclaimedReservation();
                TransportConstants.safeAbort(exchange);
                done.complete(null);
                return;
            }
            CompletionStage<Void> writeStage;
            try {
                writeStage = exchange.write(java.nio.ByteBuffer.wrap(json).asReadOnlyBuffer(), true);
            } catch (Throwable t) {
                TransportConstants.rethrowIfFatal(t);
                slot.removeIfUnclaimedReservation();
                TransportConstants.safeAbort(exchange);
                done.complete(null);
                return;
            }
            writeStage.whenComplete((wIgnored, writeErr) -> {
                if (writeErr != null) {
                    slot.removeIfUnclaimedReservation();
                    TransportConstants.safeAbort(exchange);
                }
                done.complete(null);
            });
        });
        return done.minimalCompletionStage();
    }

    // -------------------------------------------------------------------------
    // Package-private hooks used by ConnectionSlot
    // -------------------------------------------------------------------------

    /**
     * Returns whether engine shutdown has started.
     *
     * @return {@code true} once shutdown started
     */
    boolean isShuttingDown() {
        return shutdownStage.get() != null;
    }

    /**
     * Returns the configured server options.
     *
     * @return server options
     */
    ServerOptions options() {
        return options;
    }

    /**
     * Returns the session factory port.
     *
     * @return session factory
     */
    SessionFactory sessionFactory() {
        return sessionFactory;
    }

    /**
     * Returns the borrowed application executor.
     *
     * @return application executor
     */
    Executor applicationExecutor() {
        return applicationExecutor;
    }

    /**
     * Returns the server-owned failure factory.
     *
     * @return failure factory
     */
    FailureFactory failureFactory() {
        return failureFactory;
    }

    /**
     * Reads current monotonic time in nanoseconds.
     *
     * @return monotonic nanosecond timestamp
     */
    long nanoNow() {
        return nanoClock.getAsLong();
    }

    /**
     * Reads current UTC wall time for credential expiration checks.
     *
     * @return current UTC instant
     */
    Instant utcNow() {
        return utcClock.get();
    }

    /**
     * Schedules a monotonic nanosecond timer tracked in {@link TransportSnapshot#scheduledTimers()} without running
     * rejection handlers inline.
     *
     * @param delayNanos delay in nanoseconds
     * @param action timer callback
     * @return cancellable timer handle, or {@code null} if scheduler rejected submission
     */
    EngineTimer tryScheduleNanos(long delayNanos, Runnable action) {
        return EngineTimer.tryScheduleNanos(scheduler, scheduledTimers, delayNanos, action);
    }

    /**
     * Schedules a millisecond timer tracked in {@link TransportSnapshot#scheduledTimers()} without running rejection
     * handlers inline.
     *
     * @param delayMillis delay in milliseconds
     * @param action timer callback
     * @return cancellable timer handle, or {@code null} if scheduler rejected submission
     */
    EngineTimer tryScheduleMillis(long delayMillis, Runnable action) {
        return EngineTimer.tryScheduleMillis(scheduler, scheduledTimers, delayMillis, action);
    }

    /**
     * Removes {@code slot} from the token lookup table without releasing its capacity permit yet.
     *
     * @param slot slot to delist from lookups
     */
    void removeLookup(ConnectionSlot slot) {
        connectionsByToken.remove(slot.lookupToken(), slot);
    }

    /**
     * Completes slot retirement by removing it from live tracking sets and releasing its single capacity permit.
     *
     * @param slot retired slot
     */
    void onSlotRetired(ConnectionSlot slot) {
        connectionsByToken.remove(slot.lookupToken(), slot);
        activePublicIds.remove(slot.connectionId());
        liveSlots.remove(slot);
        permitsInUse.decrementAndGet();
    }

    /**
     * Increments the initial state counter when a slot is constructed.
     *
     * @param state initial slot state
     */
    void onStateEnter(ConnectionSlot.State state) {
        adjustStateCounter(state, 1);
    }

    /**
     * Updates engine-wide state counters when a slot transitions from {@code previous} to {@code next}.
     *
     * @param previous prior state
     * @param next new state
     */
    void onStateTransition(ConnectionSlot.State previous, ConnectionSlot.State next) {
        adjustStateCounter(previous, -1);
        adjustStateCounter(next, 1);
    }

    /**
     * Increments the active POST body reader counter.
     */
    void incrementActiveBodyReaders() {
        activeBodyReaders.incrementAndGet();
    }

    /**
     * Decrements the active POST body reader counter.
     */
    void decrementActiveBodyReaders() {
        activeBodyReaders.decrementAndGet();
    }

    /**
     * Adjusts the engine-wide queued and in-flight outbound byte counter by {@code delta}.
     *
     * @param delta positive or negative byte delta
     */
    void addQueuedOutboundBytes(long delta) {
        if (delta != 0L) {
            queuedOutboundBytes.addAndGet(delta);
        }
    }

    /**
     * Adjusts the snapshot counter corresponding to {@code state} by {@code delta}.
     *
     * @param state slot lifecycle state
     * @param delta {@code +1} or {@code -1}
     */
    private void adjustStateCounter(ConnectionSlot.State state, int delta) {
        switch (state) {
            case RESERVED -> activeReservations.addAndGet(delta);
            case ATTACHED, BETWEEN_POLLS -> attachedConnections.addAndGet(delta);
            case DETACHED -> detachedConnections.addAndGet(delta);
            case DRAINING_LP -> drainingPolls.addAndGet(delta);
            case CLOSING, REMOVED -> {}
        }
    }

    /** Categorized mapped route kind. */
    private enum RouteKind {
        HUB,
        NEGOTIATE,
        REFRESH
    }

    /** Resolved route match pairing route kind with its immutable endpoint descriptor. */
    private record RouteMatch(RouteKind kind, EndpointDescriptor endpoint) {}
}
