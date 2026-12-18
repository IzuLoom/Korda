package io.github.izuloom.korda.harness.adk;

import java.util.concurrent.CompletionStage;

/**
 * Trusted host-owned identity resolver supplying short-lived {@link AccessGrant} tokens for a
 * configured {@link CloudProfile#credentialRef()} and caller {@link Scope}.
 *
 * <p>The adapter invokes {@link #resolve(String, Scope)} at most once per outstanding single-flight
 * refresh key and takes ownership of every returned {@link AccessGrant}, closing it on revocation,
 * mismatch, expiry, or shutdown. Returning an absent, expired, or mismatched grant fails closed as
 * {@code DENIED}.</p>
 */
public interface IdentitySource {
    /**
     * Resolves a fresh short-lived {@link AccessGrant} for {@code credentialRef} within {@code scope}.
     *
     * @param credentialRef non-blank opaque credential reference from {@link CloudProfile}
     * @param scope immutable caller authorization scope
     * @return stage completing with an owned {@link AccessGrant}, or failing on refusal/unavailability
     */
    CompletionStage<AccessGrant> resolve(String credentialRef, Scope scope);
}
