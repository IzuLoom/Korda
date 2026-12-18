package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

/**
 * Immutable cryptographic fingerprint of a policy-evaluated request payload.
 *
 * <p>Binds the lowercase SHA-256 hex digest of the canonical input tuple to an explicit
 * {@code policyVersion} and caller {@code requestId}.</p>
 *
 * @param sha256 lowercase 64-character SHA-256 hex digest of the canonical input tuple
 * @param policyVersion non-blank immutable policy or root-agent version identifier
 * @param requestId non-blank caller request correlation identifier
 */
public record InputDigest(String sha256, String policyVersion, String requestId) {

    /**
     * Validates SHA-256 hex format and non-blank policy version and request identifier synchronously.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if {@code sha256} is not 64 lowercase hex characters or
     *     {@code policyVersion}/{@code requestId} is blank
     */
    public InputDigest {
        AdkChecks.requireSha256(sha256, "sha256");
        AdkChecks.requireNonBlank(policyVersion, "policyVersion");
        AdkChecks.requireNonBlank(requestId, "requestId");
    }
}
