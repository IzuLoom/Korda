package io.github.izuloom.korda.signalr;

import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable host-verified caller identity associated with a transport exchange or logical hub connection.
 *
 * @param authenticated whether the caller was authenticated by the host
 * @param issuer non-null issuer identifier, non-empty when authenticated and empty when anonymous
 * @param tenant non-null tenant identifier, empty for single-realm or anonymous callers
 * @param subject non-null subject identifier, non-empty when authenticated and empty when anonymous
 * @param userId optional globally unique routing user identifier (1 to 256 UTF-8 bytes without control characters)
 * @param claims immutable map of non-empty claim names, unique by {@link String#equals(Object)}, to non-empty value lists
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

    private static final HubIdentity ANONYMOUS = new HubIdentity(
            false, "", "", "", Optional.empty(), Map.of(), Optional.empty());

    /**
     * Validates nullability of all components and nested claims first, deep-copies claims in iteration order, and
     * enforces SR-API anonymous and authenticated identity invariants.
     *
     * @throws NullPointerException if any component or nested claim key, list, or value is null
     * @throws IllegalArgumentException if any field violates anonymous or authenticated identity constraints
     */
    public HubIdentity {
        Objects.requireNonNull(issuer, "issuer");
        Objects.requireNonNull(tenant, "tenant");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(claims, "claims");
        Objects.requireNonNull(expiresAt, "expiresAt");

        claims = ValueChecks.copyAndValidateClaims(claims);

        if (!authenticated) {
            ValueChecks.requireScalarString(issuer, "issuer");
            ValueChecks.requireScalarString(tenant, "tenant");
            ValueChecks.requireScalarString(subject, "subject");
            if (!issuer.isEmpty() || !tenant.isEmpty() || !subject.isEmpty()
                    || userId.isPresent() || !claims.isEmpty() || expiresAt.isPresent()) {
                throw new IllegalArgumentException(
                        "Unauthenticated HubIdentity must match HubIdentity.anonymous()");
            }
        } else {
            ValueChecks.requireNonEmptyScalarString(issuer, "issuer");
            ValueChecks.requireScalarString(tenant, "tenant");
            ValueChecks.requireNonEmptyScalarString(subject, "subject");
            if (userId.isPresent()) {
                ValueChecks.requireRoutingId(userId.get(), "userId");
            }
        }
    }

    /**
     * Returns the canonical unauthenticated anonymous identity.
     *
     * @return singleton anonymous identity
     */
    public static HubIdentity anonymous() {
        return ANONYMOUS;
    }

    /**
     * Returns a redacted string representation omitting issuer, tenant, subject, userId, claims, and expiry.
     *
     * @return redacted representation
     */
    @Override
    public String toString() {
        return "HubIdentity[authenticated=" + authenticated + ", REDACTED]";
    }
}
