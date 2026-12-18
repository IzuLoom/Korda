package io.github.izuloom.korda.device.jdk;

import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import java.util.concurrent.CompletionStage;

/**
 * Host-supplied credential source issuing short-lived, audience-bound handshake proofs for an
 * authenticated {@link Endpoint} incarnation.
 *
 * <p>The connector invokes {@link #renew(Endpoint)} before opening a WSS connection and at most
 * once for controlled credential refresh after an authentication rejection. Every returned
 * {@link Evidence} is closed and erased by the connector once the handshake settles.
 */
public interface CredentialProvider {

    /**
     * Resolves a fresh handshake proof bound to the exact configured device endpoint.
     *
     * @param instance authenticated endpoint incarnation requesting transport credentials
     * @return stage resolving to an open {@link Evidence} instance to be consumed and closed once
     */
    CompletionStage<Evidence> renew(Endpoint instance);
}
