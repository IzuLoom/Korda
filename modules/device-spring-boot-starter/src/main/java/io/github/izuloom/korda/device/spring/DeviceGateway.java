package io.github.izuloom.korda.device.spring;

import io.github.izuloom.korda.device.DeviceClient;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.GatewayRelay;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Principal;
import java.time.Duration;
import java.util.concurrent.CompletionStage;

/**
 * Thread-safe host-managed DEV-C01 server gateway coordinating upgrade authentication, lease
 * registration, local/remote dispatch, multi-node relay reception, disconnection and graceful
 * drain.
 *
 * <p>Local null arguments fail synchronously with {@link NullPointerException}, invalid shapes or
 * ranges with {@link IllegalArgumentException}, and invalid lifecycle transitions with
 * {@link IllegalStateException}. Operational failures settle asynchronously with
 * {@link io.github.izuloom.korda.device.DeviceException}. Borrowed host resources remain open
 * after {@link #drain(Duration)}.
 */
public interface DeviceGateway extends DeviceClient {

    /**
     * Authenticates a pending upgrade proof, associates the resulting {@link Principal} with
     * {@code proof.transportId()} under a short-lived pending ticket, and closes and zeroes
     * {@code proof} once authentication settles. Never creates a dispatchable lease.
     *
     * @param proof short-lived handshake proof bound to a unique connection transport ID
     * @return stage resolving to the authenticated {@link Principal}
     * @throws NullPointerException if {@code proof} is null
     */
    CompletionStage<Principal> accept(Evidence proof);

    /**
     * Validates an accepted connection against the exact pending authentication ticket, verifies
     * all advertised capabilities against authorization policy, claims an authoritative lease,
     * and publishes the manifest to the catalog before completing.
     *
     * <p>If publication fails, conditionally releases only the claimed lease and disconnects.
     *
     * @param owner authenticated principal bound to {@code connectionId}
     * @param manifest capability manifest presented by the connecting instance
     * @param connectionId unique connection identifier authenticated via {@link #accept(Evidence)}
     * @return stage resolving to the claimed and published {@link Lease}
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code connectionId} is malformed
     */
    CompletionStage<Lease> register(Principal owner, Manifest manifest, String connectionId);

    /**
     * Trusted cluster-adapter entry point receiving an authenticated single-hop relayed
     * {@link Dispatch} ({@code hops == 1}) when multi-node mode is enabled.
     *
     * <p>Rejects calls when multi-node mode is disabled, when {@code hops != 1}, or when this
     * gateway node is not the current lease owner (returning {@code STALE_ROUTE} before
     * reservation). Never forwards a second hop.
     *
     * @param owner authoritative owner lease resolved for the target endpoint
     * @param request verified relayed dispatch carrying {@code hops == 1}
     * @return forward handle emitting {@code accepted()} before terminal {@code result()}
     * @throws NullPointerException if {@code owner} or {@code request} is null
     */
    GatewayRelay.Forward receiveRelay(Lease owner, Dispatch request);

    /**
     * Idempotently disconnects {@code connectionId}, sealing admission for that session,
     * reconciling pending waiters, withdrawing only the matching catalog publication, and
     * conditionally releasing only the matching lease.
     *
     * @param connectionId connection identifier to disconnect
     * @return stage completing normally once cleanup finishes
     * @throws NullPointerException if {@code connectionId} is null
     * @throws IllegalArgumentException if {@code connectionId} is malformed
     */
    CompletionStage<Void> disconnect(String connectionId);

    /**
     * Seals new gateway admissions, awaits active traffic up to {@code grace}, preserves outbox
     * and journal records, withdraws and releases active local leases, closes sockets, and returns
     * one stable shared stage across repeated invocations.
     *
     * @param grace bounded drain timeout in {@code 0..60000} whole milliseconds
     * @return shared drain completion stage
     * @throws NullPointerException if {@code grace} is null
     * @throws IllegalArgumentException if {@code grace} is outside {@code 0..60000} whole ms
     */
    CompletionStage<Void> drain(Duration grace);
}
