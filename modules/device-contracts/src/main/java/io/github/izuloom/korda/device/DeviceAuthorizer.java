package io.github.izuloom.korda.device;

import java.util.concurrent.CompletionStage;

/**
 * Authoritative host policy SPI for invocation admission, gateway-only downstream grant issuance
 * and independent cancellation authorization.
 *
 * <p>Implementations must be thread-safe and fail closed: exceptions, expiries or missing records
 * must never convert into {@link Verdict#ALLOW}.
 */
public interface DeviceAuthorizer {
    /**
     * Evaluates current policy for a verified caller, exact capability, fixed target endpoint, call
     * options and canonical 64-character lowercase SHA-256 dispatch digest.
     *
     * @param principal verified invoking principal
     * @param method exact capability descriptor
     * @param target resolved target endpoint
     * @param options invocation options carrying deadline and grant reference
     * @param digest canonical 64-character lowercase SHA-256 dispatch digest
     * @return stage resolving to a live policy {@link Decision} or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Decision> decide(
            Principal principal, Capability method, Endpoint target, CallOptions options, String digest);

    /**
     * Atomically binds an upstream invocation attempt to a fresh owner-generated downstream worker
     * attempt and attenuated grant reference while the reservation remains {@link Reservation.State#NEW}.
     *
     * <p>This operation is gateway-only; worker-only implementations must fail with
     * {@link DeviceException} carrying {@code ACCESS_DENIED}.
     *
     * @param original immutable upstream dispatch record
     * @param owner active target owner lease
     * @param reservation unconsumed {@link Reservation.State#NEW} reservation
     * @param decision allowed invoke policy decision
     * @param downstreamRequestId distinct owner-generated attempt ID for the worker hop
     * @return stage resolving to attenuated downstream {@link CallOptions} preserving idempotency
     *     key and trace ID, or failing with {@link DeviceException}
     */
    CompletionStage<CallOptions> issueDownstream(
            Dispatch original,
            Lease owner,
            Reservation reservation,
            Decision decision,
            String downstreamRequestId);

    /**
     * Evaluates independent {@code CANCEL} permission for an active invocation attempt and safe
     * cancellation reason without admitting new work or issuing alternate grants.
     *
     * @param original immutable dispatch for the enforcement hop
     * @param reason safe cancellation reason identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @return stage resolving to a cancellation {@link Decision} or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Decision> decideCancellation(Dispatch original, String reason);
}
