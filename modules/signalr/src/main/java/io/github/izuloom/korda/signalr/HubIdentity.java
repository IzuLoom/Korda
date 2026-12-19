package io.github.izuloom.korda.signalr;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Immutable host-verified caller identity associated with a transport exchange or logical hub connection.
 *
 * @param authenticated whether the caller was authenticated by the host
 * @param issuer non-null issuer identifier, non-empty when authenticated and empty when anonymous
 * @param tenant non-null tenant identifier, empty for single-realm or anonymous callers
 * @param subject non-null subject identifier, non-empty when authenticated and empty when anonymous
 * @param userId optional globally unique routing user identifier (1 to 256 UTF-8 bytes)
 * @param claims immutable map of non-empty claim names to non-empty value lists
 * @param expiresAt optional UTC expiration instant of the underlying credential
 */
public record HubIdentity(
        boolean authenticated,
        String issuer,
        String tenant,
        String subject,
        Optional<String> userId,
        Map<String, List<String>> claims,
        Optional<Instant> expiresAt) {

    /**
     * Returns the canonical unauthenticated anonymous identity.
     *
     * @return singleton anonymous identity
     */
    public static HubIdentity anonymous() {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
