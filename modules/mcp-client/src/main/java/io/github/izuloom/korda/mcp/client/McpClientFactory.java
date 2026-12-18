package io.github.izuloom.korda.mcp.client;

import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.client.internal.ChildLease;
import io.github.izuloom.korda.mcp.client.internal.ClientChecks;
import io.github.izuloom.korda.mcp.client.internal.ClientTransportAdapter;
import io.github.izuloom.korda.mcp.client.internal.Deadline;
import io.github.izuloom.korda.mcp.client.internal.Partition;
import io.github.izuloom.korda.mcp.client.internal.PeerState;
import io.github.izuloom.korda.mcp.client.internal.PreflightMapper;
import io.github.izuloom.korda.mcp.client.internal.legacy.LegacyClientAdapter;
import io.github.izuloom.korda.mcp.client.internal.modern.ModernClientAdapter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

/**
 * Thread-safe factory creating isolated, authenticated {@link McpPeer} sessions.
 *
 * <p>Construction binds host collaborators without performing any I/O. Each {@link #connect} call
 * establishes an independent security partition, negotiates the exact requested {@link Profile}
 * without fallback, verifies capabilities, and releases all owned resources if setup fails.
 */
public final class McpClientFactory {
    private static final Duration MAX_CONNECT_TIMEOUT = Duration.ofSeconds(5);

    private final CredentialSource credentials;
    private final Optional<McpProcessSupervisor> processes;
    private final ToolPolicy policy;
    private final Executor executor;
    private final Clock clock;

    /**
     * Binds host collaborators without starting threads or performing I/O.
     *
     * @param credentials host bearer credential source for HTTPS transports
     * @param processes optional host process supervisor; {@link Optional#empty()} disables
     *     {@link ChildTarget} connections
     * @param policy host visibility and authorization policy
     * @param executor host-owned executor for asynchronous callbacks and I/O orchestration
     * @param clock UTC clock used alongside monotonic timers for deadlines and expiry checks
     * @throws NullPointerException if any argument is null
     */
    public McpClientFactory(
            CredentialSource credentials,
            Optional<McpProcessSupervisor> processes,
            ToolPolicy policy,
            Executor executor,
            Clock clock) {
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.processes = Objects.requireNonNull(processes, "processes");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Validates {@code server}, opens the selected transport once, negotiates the exact requested
     * protocol profile, and yields a caller-owned {@link McpPeer} in {@code READY} state.
     *
     * <p>Every setup failure releases all owned transport and child resources before completing
     * exceptionally with {@link McpFailure}.
     *
     * @param server non-null peer specification pinning origin, profile, transport, identity, and timeout
     * @return completion stage yielding a fresh {@link McpPeer}, or failing exceptionally with
     *     {@link McpFailure}
     * @throws NullPointerException if {@code server} is null
     */
    public CompletionStage<McpPeer> connect(ServerSpec server) {
        Objects.requireNonNull(server, "server");
        String traceId = ClientChecks.randomHex128();

        Instant now = clock.instant();
        if (!server.identity().expiresAt().isAfter(now)) {
            return CompletableFuture.<McpPeer>failedFuture(new McpFailure("AUTH", traceId))
                    .minimalCompletionStage();
        }

        Deadline overallDeadline = Deadline.start(clock, server.timeout(), server.identity().expiresAt());
        if (overallDeadline.isExpired()) {
            return CompletableFuture.<McpPeer>failedFuture(new McpFailure("DEADLINE", traceId))
                    .minimalCompletionStage();
        }
        Duration setupDuration = overallDeadline.remaining();
        if (setupDuration.compareTo(MAX_CONNECT_TIMEOUT) > 0) {
            setupDuration = MAX_CONNECT_TIMEOUT;
        }
        Deadline setupDeadline = Deadline.start(clock, setupDuration, server.identity().expiresAt());

        PreflightMapper mapper;
        try {
            mapper = PreflightMapper.create(traceId);
        } catch (McpFailure failure) {
            return CompletableFuture.<McpPeer>failedFuture(failure).minimalCompletionStage();
        } catch (RuntimeException ex) {
            return CompletableFuture.<McpPeer>failedFuture(new McpFailure("UNAVAILABLE", traceId))
                    .minimalCompletionStage();
        }

        Partition partition = Partition.create(server);
        if (server.transport() instanceof ChildTarget childTarget) {
            if (processes.isEmpty()) {
                return CompletableFuture.<McpPeer>failedFuture(new McpFailure("UNAVAILABLE", traceId))
                        .minimalCompletionStage();
            }
            return connectChild(server, childTarget, partition, mapper, setupDeadline, traceId);
        } else if (server.transport() instanceof HttpTarget httpTarget) {
            return connectHttp(server, httpTarget, partition, mapper, setupDeadline, traceId);
        }
        return CompletableFuture.<McpPeer>failedFuture(new McpFailure("PROTOCOL", traceId))
                .minimalCompletionStage();
    }

    /** Connects to a supervised child target and ensures full child reaping on any setup failure. */
    private CompletionStage<McpPeer> connectChild(
            ServerSpec server,
            ChildTarget childTarget,
            Partition partition,
            PreflightMapper mapper,
            Deadline setupDeadline,
            String traceId) {
        McpProcessSupervisor supervisor = processes.orElseThrow();
        CompletableFuture<McpPeer> result = new CompletableFuture<>();
        executor.execute(() -> {
            if (setupDeadline.isExpired()) {
                result.completeExceptionally(new McpFailure("DEADLINE", traceId));
                return;
            }
            if (!server.identity().expiresAt().isAfter(clock.instant())) {
                result.completeExceptionally(new McpFailure("AUTH", traceId));
                return;
            }
            CompletionStage<Child> startStage;
            try {
                startStage = Objects.requireNonNull(
                        supervisor.start(server.identity(), childTarget.approvedSpecId(), setupDeadline.utcInstant()),
                        "supervisor.start returned null");
            } catch (McpFailure failure) {
                result.completeExceptionally(failure);
                return;
            } catch (Throwable t) {
                result.completeExceptionally(ClientChecks.classifyFailure(t, "UNAVAILABLE", traceId));
                return;
            }

            startStage.whenCompleteAsync((child, err) -> {
                if (err != null) {
                    result.completeExceptionally(ClientChecks.classifyFailure(err, "UNAVAILABLE", traceId));
                    return;
                }
                if (child == null) {
                    result.completeExceptionally(new McpFailure("UNAVAILABLE", traceId));
                    return;
                }
                ChildLease lease = new ChildLease(child, clock, executor);
                if (setupDeadline.isExpired()) {
                    cleanupAndFail(lease, null, new McpFailure("DEADLINE", traceId), result);
                    return;
                }
                openAdapterAndDiscover(server, partition, mapper, lease, null, null, setupDeadline, traceId, result);
            }, executor);
        });
        return result.minimalCompletionStage();
    }

    /** Connects to an HTTPS target after verifying initial credential resolution and expiry. */
    private CompletionStage<McpPeer> connectHttp(
            ServerSpec server,
            HttpTarget httpTarget,
            Partition partition,
            PreflightMapper mapper,
            Deadline setupDeadline,
            String traceId) {
        CompletableFuture<McpPeer> result = new CompletableFuture<>();
        executor.execute(() -> {
            if (setupDeadline.isExpired()) {
                result.completeExceptionally(new McpFailure("DEADLINE", traceId));
                return;
            }
            if (!server.identity().expiresAt().isAfter(clock.instant())) {
                result.completeExceptionally(new McpFailure("AUTH", traceId));
                return;
            }
            CompletionStage<String> tokenStage;
            try {
                tokenStage = Objects.requireNonNull(
                        credentials.bearer(server.identity(), httpTarget.endpoint(), httpTarget.credentialRef()),
                        "credentials.bearer returned null");
            } catch (McpFailure failure) {
                result.completeExceptionally(failure);
                return;
            } catch (Throwable t) {
                result.completeExceptionally(new McpFailure("AUTH", traceId));
                return;
            }

            tokenStage.whenCompleteAsync((token, err) -> {
                if (err != null) {
                    result.completeExceptionally(ClientChecks.classifyFailure(err, "AUTH", traceId));
                    return;
                }
                if (setupDeadline.isExpired()) {
                    result.completeExceptionally(new McpFailure("DEADLINE", traceId));
                    return;
                }
                if (!server.identity().expiresAt().isAfter(clock.instant())) {
                    result.completeExceptionally(new McpFailure("AUTH", traceId));
                    return;
                }
                String validatedToken;
                try {
                    validatedToken = ClientChecks.requireBearerToken(token, traceId);
                } catch (McpFailure failure) {
                    result.completeExceptionally(failure);
                    return;
                }
                openAdapterAndDiscover(
                        server, partition, mapper, null, httpTarget, validatedToken, setupDeadline, traceId, result);
            }, executor);
        });
        return result.minimalCompletionStage();
    }

    /** Opens the selected profile adapter, performs discovery or initialize, and yields a READY peer. */
    private void openAdapterAndDiscover(
            ServerSpec server,
            Partition partition,
            PreflightMapper mapper,
            ChildLease childLease,
            HttpTarget httpTarget,
            String initialToken,
            Deadline setupDeadline,
            String traceId,
            CompletableFuture<McpPeer> result) {
        ClientTransportAdapter adapter = null;
        try {
            if (server.profile() == Profile.MODERN_20260728) {
                adapter = childLease != null
                        ? ModernClientAdapter.forChild(server, childLease, mapper, clock, executor, traceId)
                        : ModernClientAdapter.forHttp(
                                server, httpTarget, credentials, initialToken, mapper, clock, executor, setupDeadline, traceId);
            } else if (server.profile() == Profile.LEGACY_20251125) {
                adapter = childLease != null
                        ? LegacyClientAdapter.forChild(server, childLease, mapper, clock, executor, setupDeadline, traceId)
                        : LegacyClientAdapter.forHttp(
                                server, httpTarget, credentials, initialToken, mapper, clock, executor, setupDeadline, traceId);
            } else {
                cleanupAndFail(childLease, null, new McpFailure("PROTOCOL", traceId), result);
                return;
            }
        } catch (McpFailure failure) {
            cleanupAndFail(childLease, adapter, failure, result);
            return;
        } catch (Throwable t) {
            cleanupAndFail(childLease, adapter, ClientChecks.classifyFailure(t, "UNAVAILABLE", traceId), result);
            return;
        }

        ClientTransportAdapter openedAdapter = adapter;
        openedAdapter.handshake(setupDeadline, traceId).whenCompleteAsync((capabilities, err) -> {
            if (err != null) {
                McpFailure failure = ClientChecks.classifyFailure(err, "PROTOCOL", traceId);
                cleanupAndFail(childLease, openedAdapter, failure, result);
                return;
            }
            if (capabilities == null || capabilities.profile() != server.profile()) {
                cleanupAndFail(childLease, openedAdapter, new McpFailure("PROTOCOL", traceId), result);
                return;
            }
            if (setupDeadline.isExpired()) {
                cleanupAndFail(childLease, openedAdapter, new McpFailure("DEADLINE", traceId), result);
                return;
            }
            if (!server.identity().expiresAt().isAfter(clock.instant())) {
                cleanupAndFail(childLease, openedAdapter, new McpFailure("AUTH", traceId), result);
                return;
            }
            PeerState peer = new PeerState(server, partition, capabilities, openedAdapter, childLease, policy, executor, clock);
            result.complete(peer);
        }, executor);
    }

    /** Closes any opened adapter and child lease before completing {@code result} exceptionally. */
    private void cleanupAndFail(
            ChildLease childLease,
            ClientTransportAdapter adapter,
            McpFailure failure,
            CompletableFuture<McpPeer> result) {
        Instant cleanupDeadline = clock.instant().plusSeconds(5);
        CompletionStage<Void> adapterClose = adapter != null
                ? adapter.closeGracefully(cleanupDeadline).exceptionally(ignored -> null)
                : CompletableFuture.completedFuture(null);
        adapterClose.whenCompleteAsync((ignored, err) -> {
            if (childLease != null) {
                childLease.stop(cleanupDeadline, failure.traceId())
                        .whenCompleteAsync((stopped, stopErr) -> result.completeExceptionally(failure), executor);
            } else {
                result.completeExceptionally(failure);
            }
        }, executor);
    }
}
