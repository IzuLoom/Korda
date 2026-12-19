package io.github.izuloom.korda.signalr.internal.runtime.routing;

import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubClients;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubGroups;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.internal.wire.json.JsonBodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.pack.MessagePackBodyCodec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Per-endpoint local routing directory indexing live logical connections, stable user routes,
 * exact group memberships, and endpoint-wide pending reverse-call ownership.
 *
 * <p>All index mutations are serialized under one short per-endpoint lock that is never held while
 * encoding frames, invoking session locks, running user callbacks, or performing I/O.
 */
public final class HubDirectory {

    /** Maximum distinct group memberships permitted per logical connection under SR-RUN. */
    public static final int MAX_GROUPS_PER_CONNECTION = 1_024;

    private static final Comparator<RoutedSession> BY_CONNECTION_ID =
            Comparator.comparing(RoutedSession::connectionId);

    /**
     * Test-observable snapshot of live routing and reverse-call ownership counts for one endpoint directory.
     *
     * @param connections number of registered live connections
     * @param users number of non-empty user routing buckets
     * @param groups number of non-empty group routing buckets
     * @param totalGroupMemberships total group-membership edges across all registered connections
     * @param pendingReverseCalls number of endpoint-wide pending reverse-invocation ownership entries
     */
    public record Snapshot(
            int connections,
            int users,
            int groups,
            int totalGroupMemberships,
            int pendingReverseCalls) {}

    /**
     * Outcome of attempting to reserve a caller-side park slot prior to cross-connection reverse invocation.
     */
    public sealed interface ParkReservation permits ParkReservation.Reserved, ParkReservation.Rejected {

        /**
         * Park reservation succeeded (or was not required), supplying the callback token for the target session.
         *
         * @param token non-null park token to commit on admission or unwind on rejection
         */
        record Reserved(ReverseCallParkToken token) implements ParkReservation {
            /**
             * Validates that the supplied park token is non-null.
             *
             * @param token non-null park token
             */
            public Reserved {
                Objects.requireNonNull(token, "token");
            }
        }

        /**
         * Park reservation failed before touching the target session.
         *
         * @param failure categorized server failure explaining the rejection
         */
        record Rejected(HubFailure failure) implements ParkReservation {
            /**
             * Validates that the supplied failure is non-null.
             *
             * @param failure non-null server failure
             */
            public Rejected {
                Objects.requireNonNull(failure, "failure");
            }
        }
    }

    /** Per-connection index node holding stable identity, generation state, and inverse group memberships. */
    private static final class Entry {
        private final RoutedSession session;
        private final String connectionId;
        private final Optional<String> routingUserId;
        private Set<String> groups;
        private boolean retired;

        /**
         * Creates an active directory entry for {@code session}.
         *
         * @param session registered logical session
         */
        private Entry(RoutedSession session) {
            this.session = session;
            this.connectionId = session.connectionId();
            this.routingUserId = session.routingUserId();
        }
    }

    private final String path;
    private final FailureFactory failureFactory;
    private final BodyCodec jsonCodec;
    private final BodyCodec messagePackCodec;
    private final Object lock = new Object();
    private final Map<String, Entry> connections = new HashMap<>();
    private final Map<String, Set<Entry>> users = new HashMap<>();
    private final Map<String, Set<Entry>> groups = new HashMap<>();
    private final Map<String, RoutedSession> pendingReverseCalls = new HashMap<>();
    private final AtomicLong nextServerInvocationSeq = new AtomicLong(0L);
    private final AtomicBoolean shutdown = new AtomicBoolean(false);
    private final HubClients endpointClients;
    private final HubGroups endpointGroups;

    /**
     * Constructs an endpoint-local routing directory using the standard JSON and MessagePack body codecs.
     *
     * @param path canonical exact-case endpoint path
     * @param failureFactory root-owned server failure factory
     */
    public HubDirectory(String path, FailureFactory failureFactory) {
        this(path, failureFactory, JsonBodyCodec.INSTANCE, MessagePackBodyCodec.INSTANCE);
    }

    /**
     * Constructs an endpoint-local routing directory with explicit body codecs.
     *
     * @param path canonical exact-case endpoint path
     * @param failureFactory root-owned server failure factory
     * @param jsonCodec JSON Hub body codec
     * @param messagePackCodec MessagePack Hub body codec
     */
    public HubDirectory(
            String path,
            FailureFactory failureFactory,
            BodyCodec jsonCodec,
            BodyCodec messagePackCodec) {
        this.path = ValueChecks.requireEndpointPath(path);
        this.failureFactory = Objects.requireNonNull(failureFactory, "failureFactory");
        this.jsonCodec = Objects.requireNonNull(jsonCodec, "jsonCodec");
        this.messagePackCodec = Objects.requireNonNull(messagePackCodec, "messagePackCodec");
        this.endpointClients = new DirectoryClients(() -> false, () -> true, null);
        this.endpointGroups = new DirectoryGroups(() -> false);
    }

    /**
     * Returns the canonical exact-case endpoint path owned by this directory.
     *
     * @return endpoint path
     */
    public String path() {
        return path;
    }

    /**
     * Returns the endpoint-scoped {@link HubClients} facade exposed by {@code SignalRServer.clients(path)}.
     *
     * @return endpoint-level client delivery facade
     */
    public HubClients clients() {
        return endpointClients;
    }

    /**
     * Returns the endpoint-scoped {@link HubGroups} facade exposed by {@code SignalRServer.groups(path)}.
     *
     * @return endpoint-level group management facade
     */
    public HubGroups groups() {
        return endpointGroups;
    }

    /**
     * Creates a connection- or call-scoped {@link HubClients} view sharing this directory's indexes while
     * enforcing retirement fencing, lifecycle reverse-call prohibition, and optional ordinary-slot parking.
     *
     * @param isRetired returns {@code true} once the owning scoped view is retired
     * @param allowReverseInvoke returns {@code true} when reverse {@code invoke} is permitted through this view
     * @param parkReserver optional supplier reserving a caller park slot before target admission
     * @return scoped {@link HubClients} view
     */
    public HubClients scopedClients(
            BooleanSupplier isRetired,
            BooleanSupplier allowReverseInvoke,
            Supplier<CompletionStage<ParkReservation>> parkReserver) {
        Objects.requireNonNull(isRetired, "isRetired");
        Objects.requireNonNull(allowReverseInvoke, "allowReverseInvoke");
        return new DirectoryClients(isRetired, allowReverseInvoke, parkReserver);
    }

    /**
     * Creates a connection-scoped {@link HubGroups} view rejecting mutations once retired or shut down.
     *
     * @param isRetired returns {@code true} once the owning scoped view is retired
     * @return scoped {@link HubGroups} view
     */
    public HubGroups scopedGroups(BooleanSupplier isRetired) {
        Objects.requireNonNull(isRetired, "isRetired");
        return new DirectoryGroups(isRetired);
    }

    /**
     * Marks this directory as shut down so subsequent client and group operations fail with
     * {@link HubFailure.Code#DISCONNECTED}.
     */
    public void markShutdown() {
        shutdown.set(true);
    }

    /**
     * Returns whether this directory has entered shutdown.
     *
     * @return {@code true} once {@link #markShutdown()} has been invoked
     */
    public boolean isShutdown() {
        return shutdown.get();
    }

    /**
     * Registers a logical session by its connection ID and optional fixed routing user ID.
     *
     * @param session non-null logical session to publish
     * @return {@code true} if published, {@code false} if shut down or the connection ID is already registered
     */
    public boolean register(RoutedSession session) {
        Objects.requireNonNull(session, "session");
        String connectionId = ValueChecks.requireNonEmptyScalarString(session.connectionId(), "connectionId");
        Optional<String> userId = Objects.requireNonNull(session.routingUserId(), "routingUserId");
        synchronized (lock) {
            if (shutdown.get() || connections.containsKey(connectionId)) {
                return false;
            }
            Entry entry = new Entry(session);
            connections.put(connectionId, entry);
            if (userId.isPresent()) {
                users.computeIfAbsent(userId.get(), _ -> new HashSet<>()).add(entry);
            }
            return true;
        }
    }

    /**
     * Unpublishes {@code session} if and only if the directory still maps its connection ID to this exact
     * session instance, removing user and inverse group memberships and deleting any emptied buckets.
     *
     * @param session session to remove
     */
    public void unregister(RoutedSession session) {
        Objects.requireNonNull(session, "session");
        String connectionId = session.connectionId();
        synchronized (lock) {
            Entry existing = connections.get(connectionId);
            if (existing == null || existing.session != session) {
                return;
            }
            existing.retired = true;
            connections.remove(connectionId);
            if (existing.routingUserId.isPresent()) {
                String uid = existing.routingUserId.get();
                Set<Entry> userBucket = users.get(uid);
                if (userBucket != null) {
                    userBucket.remove(existing);
                    if (userBucket.isEmpty()) {
                        users.remove(uid);
                    }
                }
            }
            if (existing.groups != null) {
                for (String groupName : existing.groups) {
                    Set<Entry> groupBucket = groups.get(groupName);
                    if (groupBucket != null) {
                        groupBucket.remove(existing);
                        if (groupBucket.isEmpty()) {
                            groups.remove(groupName);
                        }
                    }
                }
                existing.groups.clear();
                existing.groups = null;
            }
        }
    }

    /**
     * Allocates the next endpoint-wide monotonically increasing reverse-invocation identifier ({@code "s1"},
     * {@code "s2"}, ...), checking for 64-bit counter exhaustion before incrementing.
     *
     * @return fresh server-generated reverse-invocation identifier
     * @throws HubFailure with {@link HubFailure.Code#OVERLOADED} if the counter domain is exhausted
     */
    public String nextServerInvocationId() {
        while (true) {
            long current = nextServerInvocationSeq.get();
            if (current == Long.MAX_VALUE) {
                throw failureFactory.create(
                        HubFailure.Code.OVERLOADED, "Server invocation identifier space exhausted.");
            }
            long next = current + 1L;
            if (nextServerInvocationSeq.compareAndSet(current, next)) {
                return "s" + next;
            }
        }
    }

    /**
     * Records endpoint-wide ownership of an active server-to-client reverse invocation identifier so that
     * forged completions from another connection on the same endpoint can be detected and rejected.
     *
     * @param serverInvocationId non-empty server-generated reverse-invocation identifier
     * @param targetSession target session owning this pending reverse invocation
     * @return {@code true} if registered, {@code false} if an entry already existed for that identifier
     */
    public boolean registerPendingReverseCall(String serverInvocationId, RoutedSession targetSession) {
        Objects.requireNonNull(serverInvocationId, "serverInvocationId");
        Objects.requireNonNull(targetSession, "targetSession");
        synchronized (lock) {
            return pendingReverseCalls.putIfAbsent(serverInvocationId, targetSession) == null;
        }
    }

    /**
     * Removes endpoint-wide reverse-invocation ownership if and only if it still maps to {@code targetSession}.
     *
     * @param serverInvocationId server-generated reverse-invocation identifier
     * @param targetSession owning target session
     */
    public void unregisterPendingReverseCall(String serverInvocationId, RoutedSession targetSession) {
        Objects.requireNonNull(serverInvocationId, "serverInvocationId");
        Objects.requireNonNull(targetSession, "targetSession");
        synchronized (lock) {
            RoutedSession current = pendingReverseCalls.get(serverInvocationId);
            if (current == targetSession) {
                pendingReverseCalls.remove(serverInvocationId);
            }
        }
    }

    /**
     * Checks whether {@code invocationId} currently belongs to a pending reverse invocation owned by a
     * different connection on this endpoint.
     *
     * @param invocationId inbound completion invocation identifier
     * @param candidateSession session that received the inbound completion
     * @return {@code true} if {@code invocationId} is owned by another live reverse-call target on this endpoint
     */
    public boolean isReverseCallOwnedByAnother(String invocationId, RoutedSession candidateSession) {
        Objects.requireNonNull(invocationId, "invocationId");
        Objects.requireNonNull(candidateSession, "candidateSession");
        synchronized (lock) {
            RoutedSession owner = pendingReverseCalls.get(invocationId);
            return owner != null && owner != candidateSession;
        }
    }

    /**
     * Returns an immutable test-observable snapshot of live routing and reverse-call ownership counts.
     *
     * @return current directory snapshot
     */
    public Snapshot snapshot() {
        synchronized (lock) {
            int membershipEdges = 0;
            for (Entry entry : connections.values()) {
                if (entry.groups != null) {
                    membershipEdges += entry.groups.size();
                }
            }
            return new Snapshot(
                    connections.size(),
                    users.size(),
                    groups.size(),
                    membershipEdges,
                    pendingReverseCalls.size());
        }
    }

    /**
     * Executes an idempotent group addition for {@code connectionId}, enforcing the 1,024-group ceiling
     * while allowing duplicate memberships even at the ceiling and succeeding without mutation when absent.
     *
     * @param connectionId validated logical connection identifier
     * @param group validated exact-case routing group name
     * @return observation-only completion stage
     */
    private CompletionStage<Void> addGroupInternal(String connectionId, String group) {
        boolean overloaded = false;
        synchronized (lock) {
            Entry entry = connections.get(connectionId);
            if (entry == null || entry.retired) {
                return CompletableFuture.completedStage(null);
            }
            if (entry.groups != null && entry.groups.contains(group)) {
                return CompletableFuture.completedStage(null);
            }
            int currentCount = entry.groups == null ? 0 : entry.groups.size();
            if (currentCount >= MAX_GROUPS_PER_CONNECTION) {
                overloaded = true;
            } else {
                if (entry.groups == null) {
                    entry.groups = new HashSet<>();
                }
                entry.groups.add(group);
                groups.computeIfAbsent(group, _ -> new HashSet<>()).add(entry);
            }
        }
        if (overloaded) {
            return failedStage(HubFailure.Code.OVERLOADED, "Connection group membership limit exceeded.");
        }
        return CompletableFuture.completedStage(null);
    }

    /**
     * Executes an idempotent group removal for {@code connectionId}, deleting any emptied group bucket.
     *
     * @param connectionId validated logical connection identifier
     * @param group validated exact-case routing group name
     * @return observation-only completion stage
     */
    private CompletionStage<Void> removeGroupInternal(String connectionId, String group) {
        synchronized (lock) {
            Entry entry = connections.get(connectionId);
            if (entry == null || entry.retired || entry.groups == null) {
                return CompletableFuture.completedStage(null);
            }
            if (!entry.groups.remove(group)) {
                return CompletableFuture.completedStage(null);
            }
            if (entry.groups.isEmpty()) {
                entry.groups = null;
            }
            Set<Entry> bucket = groups.get(group);
            if (bucket != null) {
                bucket.remove(entry);
                if (bucket.isEmpty()) {
                    groups.remove(group);
                }
            }
            return CompletableFuture.completedStage(null);
        }
    }

    /**
     * Snapshots deduplicated recipients for {@code audience}, encodes the outbound invocation at most once
     * per protocol outside all locks, fans out independently to every recipient, and selects the first
     * failure in lexicographic connection-ID order if any deliveries fail.
     *
     * @param audience validated recipient selector
     * @param target validated client target name
     * @param argsCopy immutable argument snapshot
     * @return observation-only aggregate completion stage
     */
    private CompletionStage<Void> sendInternal(
            HubAudience audience, String target, List<HubValue> argsCopy) {
        List<RoutedSession> recipients = snapshotRecipients(audience);
        if (recipients.isEmpty()) {
            return CompletableFuture.completedStage(null);
        }
        recipients.sort(BY_CONNECTION_ID);

        List<WireValue> wireArgs = new ArrayList<>(argsCopy.size());
        for (HubValue value : argsCopy) {
            wireArgs.add(WireValue.of(value));
        }
        WireMessage.Invocation invocation = new WireMessage.Invocation(
                Map.of(), Optional.empty(), target, wireArgs, List.of());

        WireEncodeResult jsonEncoded = null;
        WireEncodeResult packEncoded = null;

        int count = recipients.size();
        CompletableFuture<Void> aggregate = new CompletableFuture<>();
        Throwable[] failures = new Throwable[count];
        AtomicInteger remaining = new AtomicInteger(count);

        for (int i = 0; i < count; i++) {
            final int index = i;
            RoutedSession recipient = recipients.get(i);
            WireEncodeResult encoded;
            if (recipient.protocol() == HubProtocol.JSON) {
                if (jsonEncoded == null) {
                    jsonEncoded = WireEncoder.encode(jsonCodec, invocation);
                }
                encoded = jsonEncoded;
            } else {
                if (packEncoded == null) {
                    packEncoded = WireEncoder.encode(messagePackCodec, invocation);
                }
                encoded = packEncoded;
            }

            if (encoded instanceof WireEncodeResult.Failure) {
                failures[index] = failureFactory.create(
                        HubFailure.Code.BINDING, "Failed to encode outbound hub invocation.");
                if (remaining.decrementAndGet() == 0) {
                    settleAggregate(aggregate, failures);
                }
                continue;
            }

            FramedPayload payload = ((WireEncodeResult.Encoded) encoded).payload();
            CompletionStage<Void> delivery;
            try {
                delivery = Objects.requireNonNull(
                        recipient.enqueueBroadcast(payload), "enqueueBroadcast returned null");
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable failure) {
                failures[index] = normalizeFailure(failure);
                if (remaining.decrementAndGet() == 0) {
                    settleAggregate(aggregate, failures);
                }
                continue;
            }

            delivery.whenComplete((_, err) -> {
                if (err != null) {
                    failures[index] = normalizeFailure(err);
                }
                if (remaining.decrementAndGet() == 0) {
                    settleAggregate(aggregate, failures);
                }
            });
        }

        return aggregate.minimalCompletionStage();
    }

    /**
     * Snapshots the deduplicated recipient set matching {@code audience} minus excluded connection IDs
     * under the short directory lock.
     *
     * @param audience validated audience selector
     * @return mutable list of unique matching sessions
     */
    private List<RoutedSession> snapshotRecipients(HubAudience audience) {
        Set<String> excluded = audience.excludedConnectionIds();
        synchronized (lock) {
            if (connections.isEmpty()) {
                return List.of();
            }
            Set<Entry> matched = new LinkedHashSet<>();
            switch (audience.kind()) {
                case ALL -> matched.addAll(connections.values());
                case CONNECTIONS -> {
                    for (String id : audience.ids()) {
                        Entry entry = connections.get(id);
                        if (entry != null && !entry.retired) {
                            matched.add(entry);
                        }
                    }
                }
                case USERS -> {
                    for (String userId : audience.ids()) {
                        Set<Entry> bucket = users.get(userId);
                        if (bucket != null) {
                            matched.addAll(bucket);
                        }
                    }
                }
                case GROUPS -> {
                    for (String groupName : audience.ids()) {
                        Set<Entry> bucket = groups.get(groupName);
                        if (bucket != null) {
                            matched.addAll(bucket);
                        }
                    }
                }
            }
            if (matched.isEmpty()) {
                return List.of();
            }
            List<RoutedSession> result = new ArrayList<>(matched.size());
            for (Entry entry : matched) {
                if (!entry.retired && !excluded.contains(entry.connectionId)) {
                    result.add(entry.session);
                }
            }
            return result;
        }
    }

    /**
     * Looks up a registered live target session by exact connection ID under the short directory lock.
     *
     * @param connectionId exact logical connection identifier
     * @return matching live session, or {@code null} if absent
     */
    private RoutedSession findSession(String connectionId) {
        synchronized (lock) {
            Entry entry = connections.get(connectionId);
            return (entry == null || entry.retired) ? null : entry.session;
        }
    }

    /**
     * Completes {@code aggregate} normally if every recipient succeeded, or exceptionally with the first
     * recorded failure in lexicographic connection-ID order.
     *
     * @param aggregate aggregate fan-out future
     * @param failures per-recipient failures ordered by lexicographic connection ID
     */
    private static void settleAggregate(CompletableFuture<Void> aggregate, Throwable[] failures) {
        for (Throwable failure : failures) {
            if (failure != null) {
                aggregate.completeExceptionally(failure);
                return;
            }
        }
        aggregate.complete(null);
    }

    /**
     * Unwraps completion wrappers and converts any unexpected throwable into a sanitized {@link HubFailure}.
     *
     * @param failure raw failure reported by a recipient stage
     * @return sanitized {@link HubFailure}
     */
    private HubFailure normalizeFailure(Throwable failure) {
        Throwable unwrapped = failure;
        while (unwrapped instanceof CompletionException ce && ce.getCause() != null) {
            unwrapped = ce.getCause();
        }
        if (unwrapped instanceof HubFailure hubFailure) {
            return hubFailure;
        }
        return failureFactory.create(HubFailure.Code.INTERNAL, "Hub delivery failed.");
    }

    /**
     * Builds an observation-only failed stage carrying a sanitized server-owned {@link HubFailure}.
     *
     * @param <T> stage value type
     * @param code failure category
     * @param summary safe single-line summary
     * @return observation-only failed completion stage
     */
    private <T> CompletionStage<T> failedStage(HubFailure.Code code, String summary) {
        return CompletableFuture.failedStage(failureFactory.create(code, summary));
    }

    /** Path- or scope-bound {@link HubClients} facade backed by this directory. */
    private final class DirectoryClients implements HubClients {

        private final BooleanSupplier isRetired;
        private final BooleanSupplier allowReverseInvoke;
        private final Supplier<CompletionStage<ParkReservation>> parkReserver;

        /**
         * Creates a client delivery view backed by the enclosing directory.
         *
         * @param isRetired retirement check for scoped views
         * @param allowReverseInvoke lifecycle gate controlling reverse invocations
         * @param parkReserver optional asynchronous caller park slot reserver
         */
        private DirectoryClients(
                BooleanSupplier isRetired,
                BooleanSupplier allowReverseInvoke,
                Supplier<CompletionStage<ParkReservation>> parkReserver) {
            this.isRetired = isRetired;
            this.allowReverseInvoke = allowReverseInvoke;
            this.parkReserver = parkReserver;
        }

        /**
         * Validates all arguments synchronously, rejects shutdown or retired views with
         * {@link HubFailure.Code#DISCONNECTED}, and dispatches fan-out outside directory locks.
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
            List<HubValue> argsCopy = ValueChecks.copyHubValueList(arguments, "arguments");
            ValueChecks.requireNonEmptyScalarString(target, "target");

            if (shutdown.get() || isRetired.getAsBoolean()) {
                return failedStage(HubFailure.Code.DISCONNECTED, "Hub connection or server is disconnected.");
            }
            return sendInternal(audience, target, argsCopy);
        }

        /**
         * Validates all reverse-call inputs synchronously, enforces retirement, lifecycle eligibility,
         * pre-cancellation, target presence, and optional caller park reservation before handing off
         * to the target session outside directory locks.
         *
         * @param <R> expected decoded result type
         * @param connectionId non-null non-empty destination connection ID
         * @param target non-null non-empty client target name
         * @param arguments non-null list of non-null wire values
         * @param result non-null result codec
         * @param timeout non-null integral millisecond timeout in {@code [1, 86_400_000]}
         * @param cancellation non-null cooperative cancellation token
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
            List<HubValue> argsCopy = ValueChecks.copyHubValueList(arguments, "arguments");
            Objects.requireNonNull(result, "result");
            Objects.requireNonNull(timeout, "timeout");
            Objects.requireNonNull(cancellation, "cancellation");

            ValueChecks.requireNonEmptyScalarString(connectionId, "connectionId");
            ValueChecks.requireNonEmptyScalarString(target, "target");
            long timeoutMillis = ValueChecks.requireIntegralMillis(timeout, "timeout");

            if (shutdown.get() || isRetired.getAsBoolean()) {
                return failedStage(HubFailure.Code.DISCONNECTED, "Hub connection or server is disconnected.");
            }
            if (!allowReverseInvoke.getAsBoolean()) {
                return failedStage(HubFailure.Code.NOT_CONNECTED, "Reverse invocation is not permitted before connection activation.");
            }
            if (cancellation.isCancelled()) {
                return failedStage(HubFailure.Code.CANCELLED, "Invocation cancelled.");
            }
            RoutedSession targetSession = findSession(connectionId);
            if (targetSession == null) {
                return failedStage(HubFailure.Code.NOT_CONNECTED, "Connection is not connected.");
            }

            if (parkReserver != null) {
                CompletableFuture<R> resultFuture = new CompletableFuture<>();
                parkReserver.get().whenComplete((reservation, err) -> {
                    if (err != null) {
                        resultFuture.completeExceptionally(normalizeFailure(err));
                        return;
                    }
                    if (reservation instanceof ParkReservation.Rejected rejected) {
                        resultFuture.completeExceptionally(rejected.failure());
                        return;
                    }
                    ReverseCallParkToken parkToken = ((ParkReservation.Reserved) reservation).token();
                    targetSession
                            .invokeClientResult(target, argsCopy, result, timeoutMillis, cancellation, parkToken)
                            .whenComplete((val, invokeErr) -> {
                                if (invokeErr != null) {
                                    resultFuture.completeExceptionally(normalizeFailure(invokeErr));
                                } else {
                                    resultFuture.complete(val);
                                }
                            });
                });
                return resultFuture.minimalCompletionStage();
            }

            return targetSession.invokeClientResult(
                    target, argsCopy, result, timeoutMillis, cancellation, ReverseCallParkToken.NO_OP);
        }
    }

    /** Path- or scope-bound {@link HubGroups} facade backed by this directory. */
    private final class DirectoryGroups implements HubGroups {

        private final BooleanSupplier isRetired;

        /**
         * Creates a group management view backed by the enclosing directory.
         *
         * @param isRetired retirement check for scoped views
         */
        private DirectoryGroups(BooleanSupplier isRetired) {
            this.isRetired = isRetired;
        }

        /**
         * Validates {@code connectionId} and {@code group} synchronously and adds membership if live.
         *
         * @param connectionId non-null non-empty logical connection ID
         * @param group non-null routing group name
         * @return observation-only completion stage
         */
        @Override
        public CompletionStage<Void> add(String connectionId, String group) {
            Objects.requireNonNull(connectionId, "connectionId");
            Objects.requireNonNull(group, "group");
            ValueChecks.requireNonEmptyScalarString(connectionId, "connectionId");
            ValueChecks.requireRoutingId(group, "group");

            if (shutdown.get() || isRetired.getAsBoolean()) {
                return failedStage(HubFailure.Code.DISCONNECTED, "Hub connection or server is disconnected.");
            }
            return addGroupInternal(connectionId, group);
        }

        /**
         * Validates {@code connectionId} and {@code group} synchronously and removes membership if live.
         *
         * @param connectionId non-null non-empty logical connection ID
         * @param group non-null routing group name
         * @return observation-only completion stage
         */
        @Override
        public CompletionStage<Void> remove(String connectionId, String group) {
            Objects.requireNonNull(connectionId, "connectionId");
            Objects.requireNonNull(group, "group");
            ValueChecks.requireNonEmptyScalarString(connectionId, "connectionId");
            ValueChecks.requireRoutingId(group, "group");

            if (shutdown.get() || isRetired.getAsBoolean()) {
                return failedStage(HubFailure.Code.DISCONNECTED, "Hub connection or server is disconnected.");
            }
            return removeGroupInternal(connectionId, group);
        }
    }
}
