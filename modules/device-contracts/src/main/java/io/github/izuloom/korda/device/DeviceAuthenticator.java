package io.github.izuloom.korda.device;

import java.util.concurrent.CompletionStage;

/**
 * Authoritative host SPI verifying transport handshake proof, resolving scoped grant references and
 * advancing principal revocation fences.
 *
 * <p>Implementations must be thread-safe, borrow {@link Evidence} only until the returned stage
 * settles, and fail missing or mismatched credentials with {@link DeviceException} carrying
 * {@code ACCESS_DENIED}.
 */
public interface DeviceAuthenticator {
    /**
     * Authenticates short-lived transport handshake proof, verifying issuer, audience, validity and
     * current revocation state.
     *
     * @param evidence caller-owned handshake proof borrowed until the returned stage settles
     * @return stage resolving to the verified {@link Principal} or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Principal> authenticate(Evidence evidence);

    /**
     * Resolves an opaque host grant reference for the exact target endpoint and capability prior to
     * contextual policy authorization.
     *
     * @param grantRef opaque grant reference matching {@code [A-Za-z0-9_-]{1,128}}
     * @param target resolved target endpoint
     * @param method exact capability descriptor
     * @return stage resolving to the verified {@link Principal} bound to the grant or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Principal> resolve(String grantRef, Endpoint target, Capability method);

    /**
     * Atomically advances the principal's revocation fence and invalidates matching leases and
     * catalog watchers. Repeated revocation of the same revision has a single effect.
     *
     * @param principal principal to revoke
     * @return stage completing with {@code null} once revocation is durable, or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Void> revoke(Principal principal);
}
