package io.github.izuloom.korda.device;

import java.util.concurrent.CompletionStage;

/**
 * Authoritative durable journal SPI enforcing at-most-once dispatch consumption, pre-consume
 * denial racing, worker delivery joins and idempotent terminal settlement.
 *
 * <p>Implementations must be thread-safe and serialize reservation, consumption, pre-consume denial
 * and lease ownership transitions against the same authoritative fence.
 */
public interface DispatchJournal {
    /**
     * Performs a non-creating read of a trusted worker delivery binding and its reservation using
     * exact worker identity, owner epoch, downstream grant, request, target and digest.
     *
     * <p>Never creates a reservation or consumes quota. {@link Reservation.State#NEW} indicates
     * eligibility to compete for {@link #consume(Reservation, Lease, Decision)}.
     *
     * @param owner active owner lease presenting the delivery
     * @param downstream immutable downstream worker dispatch
     * @return stage resolving to the matching {@link Reservation} or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Reservation> joinDelivery(Lease owner, Dispatch downstream);

    /**
     * Performs a reauthorized non-creating observation of an existing dispatch for duplicate
     * waiters. Returns {@link Reservation.State#IN_FLIGHT} or {@link Reservation.State#COMPLETE},
     * never {@link Reservation.State#NEW}.
     *
     * @param request original immutable dispatch
     * @return stage resolving to the observed {@link Reservation} or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Reservation> observe(Dispatch request);

    /**
     * Atomically reserves a dispatch under the active owner lease or returns an existing matching
     * pending or completed reservation. Rejects a changed digest under an existing key with
     * {@code IDEMPOTENCY_CONFLICT}.
     *
     * @param owner active owner lease admitting the dispatch
     * @param request immutable dispatch carrying verified digest and input
     * @return stage resolving to the fresh, pending or completed {@link Reservation}
     */
    CompletionStage<Reservation> reserve(Lease owner, Dispatch request);

    /**
     * Atomically verifies live grant, lease, decision and revocation state and transitions a
     * {@link Reservation.State#NEW} reservation to consumed at most once.
     *
     * @param reservation reservation previously returned by {@link #reserve} or
     *     {@link #joinDelivery}
     * @param owner active owner lease
     * @param decision live {@link Verdict#ALLOW} policy decision
     * @return stage resolving to {@code true} for the sole winning consumer, else {@code false}
     */
    CompletionStage<Boolean> consume(Reservation reservation, Lease owner, Decision decision);

    /**
     * Persists the immutable terminal {@link DispatchResult} for an already consumed reservation,
     * idempotently accepting identical results and quarantining conflicting completions.
     *
     * @param reservation consumed reservation being settled
     * @param result immutable terminal result
     * @return stage completing with {@code null} once persisted, or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Void> complete(Reservation reservation, DispatchResult result);

    /**
     * Attempts a conditional terminal pre-consume denial of a still-{@link Reservation.State#NEW}
     * reservation under the same serialized fence as {@link #consume}.
     *
     * <p>Returns {@code true} on the winning pre-consume denial or an identical already-committed
     * pre-consume denial, and {@code false} if consumption or another transition won.
     *
     * @param reservation unconsumed reservation to deny
     * @param owner active owner lease
     * @param failure safe operational failure to persist
     * @return stage resolving to {@code true} on winning or identical committed pre-consume denial,
     *     else {@code false}
     */
    CompletionStage<Boolean> rejectBeforeConsume(
            Reservation reservation, Lease owner, Problem failure);
}
