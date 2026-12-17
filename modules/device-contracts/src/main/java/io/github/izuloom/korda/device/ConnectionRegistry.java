package io.github.izuloom.korda.device;

import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Authoritative host SPI managing endpoint connection leases and monotonic fencing epochs.
 *
 * <p>Implementations must be thread-safe, linearizable with respect to lease transitions, and never
 * erase or reset historical epoch counters.
 */
public interface ConnectionRegistry {
    /**
     * Atomically increments the durable positive epoch counter for {@code (tenant, instance)} and
     * installs the new active owner lease.
     *
     * @param tenant tenant identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param instance endpoint incarnation claiming ownership
     * @param node owner node identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param connectionId authenticated connection identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param ttlMs positive lease TTL in milliseconds, at most {@code 30000} under Wire v1
     * @return stage resolving to the newly installed {@link Lease} or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Lease> claim(
            String tenant, Endpoint instance, String node, String connectionId, long ttlMs);

    /**
     * Extends the authoritative expiry of an active lease only if {@code observed} matches the
     * current unexpired owner tuple.
     *
     * @param tenant tenant identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param observed currently held lease snapshot
     * @param ttlMs positive renewal TTL in milliseconds, at most {@code 30000} under Wire v1
     * @return stage resolving to a renewed {@link Lease} preserving all identity fields, or failing
     *     with {@link DeviceException}
     */
    CompletionStage<Lease> renew(String tenant, Lease observed, long ttlMs);

    /**
     * Looks up the currently active unexpired owner lease for {@code (tenant, instance)}.
     *
     * <p>Returns {@link Optional#empty()} when absent or expired, and fails exceptionally with
     * {@link DeviceException} if the authority store itself is unavailable.
     *
     * @param tenant tenant identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param instance endpoint to look up
     * @return stage resolving to the active lease if present and unexpired
     */
    CompletionStage<Optional<Lease>> ownerOf(String tenant, Endpoint instance);

    /**
     * Conditionally releases ownership only if {@code observed} matches the currently active lease
     * tuple, preserving epoch history.
     *
     * @param tenant tenant identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param observed lease snapshot requesting release
     * @return stage resolving to {@code true} if that exact active lease was removed, else
     *     {@code false}
     */
    CompletionStage<Boolean> releaseIfOwner(String tenant, Lease observed);
}
