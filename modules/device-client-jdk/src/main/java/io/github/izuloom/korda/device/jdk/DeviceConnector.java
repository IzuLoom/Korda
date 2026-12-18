package io.github.izuloom.korda.device.jdk;

import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.ReceiptReplay;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.jdk.internal.ConnectorRuntime;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Thread-safe DEV-C01 Wire v1 WebSocket device connector built on {@link HttpClient}.
 *
 * <p>Instances start {@link Connection.Status#OFFLINE} without performing I/O. Hosts supply a
 * no-redirect {@link HttpClient}, {@link CredentialProvider}, reverse-call authorities, durable
 * {@link DispatchJournal}, {@link ReceiptReplay}, borrowed scheduler, worker executor and UTC
 * clock. Exactly one {@link #register(Services)} call must precede {@link #connect(Profile)}.
 * Reconnects reuse the same logical {@link Connection} while installing fresh waiter tables.
 * {@link #drain(Duration)} and {@link #close()} share one terminal shutdown lifecycle and never
 * close borrowed host executors or HTTP clients.
 */
public final class DeviceConnector implements AutoCloseable {

    private final ConnectorRuntime runtime;

    /**
     * Creates an {@link Connection.Status#OFFLINE} connector borrowing host transport, authority,
     * persistence, scheduling and clock dependencies without starting any I/O.
     *
     * @param http host HTTP client configured with {@link HttpClient.Redirect#NEVER} and host TLS trust
     * @param credentials host credential provider issuing short-lived handshake proofs
     * @param verifier host authenticator resolving forwarded reverse-call grant references
     * @param local local authorizer deciding reverse-call admission and cancellation
     * @param journal durable dispatch journal for worker-side join, consume and complete
     * @param replay host outbox replay port for stream recovery and receipt upper bounds
     * @param timers borrowed scheduler for heartbeats, timeouts and reconnect backoff
     * @param workers borrowed worker executor for application handlers and event delivery
     * @param clock host UTC clock
     * @throws NullPointerException if any dependency is null
     * @throws IllegalArgumentException if {@code http.followRedirects()} is not {@code NEVER}
     */
    public DeviceConnector(
            HttpClient http,
            CredentialProvider credentials,
            DeviceAuthenticator verifier,
            DeviceAuthorizer local,
            DispatchJournal journal,
            ReceiptReplay replay,
            ScheduledExecutorService timers,
            Executor workers,
            Clock clock) {
        this.runtime = new ConnectorRuntime(http, credentials, verifier, local, journal, replay, timers, workers, clock);
    }

    /**
     * Registers the single {@link Services} table that will be frozen when {@link #connect(Profile)}
     * runs. Must be called exactly once before {@link #connect(Profile)} and before shutdown.
     *
     * @param services service table containing zero to 64 registered methods
     * @throws NullPointerException if {@code services} is null
     * @throws IllegalStateException if services were already registered, connect started, or closed
     */
    public void register(Services services) {
        runtime.register(services);
    }

    /**
     * Claims the single active {@link Profile}, freezes the registered {@link Services} table at
     * manifest revision 1, verifies that the {@code Register} frame fits within
     * {@code profile.maxBytes()}, and initiates authenticated WSS connection and stream recovery.
     *
     * <p>The returned stage completes only after {@code Registered} and any required
     * {@code Resume}/{@code Snapshot} reconciliation succeed. Overlapping connect attempts fail
     * immediately with {@link IllegalStateException}.
     *
     * @param profile validated WSS profile
     * @return stage resolving to the logical {@link Connection}
     * @throws NullPointerException if {@code profile} is null
     * @throws IllegalStateException if {@link #register(Services)} was not called, connect was
     *     already started, or this connector is draining or closed
     * @throws IllegalArgumentException if the frozen {@code Register} frame exceeds {@code profile.maxBytes()}
     */
    public CompletionStage<Connection> connect(Profile profile) {
        return runtime.connect(profile);
    }

    /**
     * Returns a single-subscriber {@link Flow.Publisher} emitting the current
     * {@link ConnectionEvent} first followed by ordered lifecycle transitions.
     *
     * <p>Buffers at most 64 pending events per subscriber; overflow terminates that subscription
     * with {@code RESYNC_REQUIRED} without disturbing the connection. A second subscription on
     * the same publisher or nonpositive demand signals {@code onSubscribe} followed by
     * {@link IllegalStateException} or {@link IllegalArgumentException}.
     *
     * @return single-subscriber lifecycle event publisher
     */
    public Flow.Publisher<ConnectionEvent> events() {
        return runtime.events();
    }

    /**
     * Seals new admissions, stops reconnect scheduling, awaits in-flight calls up to {@code grace},
     * preserves unacknowledged outbox receipts, closes owned transport and subscriptions, and
     * completes once disposal finishes.
     *
     * <p>Repeated {@code drain} and {@link #close()} invocations share the first started drain
     * stage. Borrowed executors, HTTP client and authorities remain open.
     *
     * @param grace bounded wait duration in {@code 0..60000} whole milliseconds
     * @return shared drain completion stage
     * @throws NullPointerException if {@code grace} is null
     * @throws IllegalArgumentException if {@code grace} is negative, exceeds 60000 ms, or has
     *     sub-millisecond fractional nanoseconds
     */
    public CompletionStage<Void> drain(Duration grace) {
        return runtime.drain(grace);
    }

    /**
     * Initiates the shared drain lifecycle with a 10-second grace ceiling and returns immediately
     * without blocking any event or transport callback.
     */
    @Override
    public void close() {
        runtime.close();
    }
}
