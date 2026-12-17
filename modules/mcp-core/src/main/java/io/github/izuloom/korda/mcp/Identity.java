package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ValueChecks;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * Host-authenticated caller identity bounding MCP directory visibility and tool authorization.
 *
 * <p>Construction validates value shape only and defensively snapshots {@code scopes} into an
 * unmodifiable set. Expiry and current authority are enforced at point of use; no wire principal
 * becomes an identity by construction alone.
 *
 * @param domain host-issued opaque authority domain matching {@code [A-Za-z0-9_-]{1,128}}
 * @param subjectRef opaque subject reference matching {@code [A-Za-z0-9_-]{1,128}}
 * @param scopes at most 64 unique scope tokens matching {@code [A-Za-z0-9:._/-]{1,128}}; may be empty
 * @param policyEpoch nonnegative host policy epoch; authority changes must advance this value
 * @param expiresAt exclusive UTC expiration instant
 */
public record Identity(
        String domain,
        String subjectRef,
        Set<String> scopes,
        long policyEpoch,
        Instant expiresAt) {

    /**
     * Validates identity fields and snapshots {@code scopes} into an immutable set.
     *
     * @throws NullPointerException if any component or scope element is null
     * @throws IllegalArgumentException if an identifier, scope token, scope count, or policy epoch is invalid
     */
    public Identity {
        ValueChecks.requireOpaqueId(domain, "domain");
        ValueChecks.requireOpaqueId(subjectRef, "subjectRef");
        Objects.requireNonNull(scopes, "scopes");
        Set<String> snapshot = Set.copyOf(scopes);
        if (snapshot.size() > ValueChecks.MAX_SCOPES) {
            throw new IllegalArgumentException("scopes must contain at most 64 unique tokens");
        }
        for (String scope : snapshot) {
            ValueChecks.requireScopeToken(scope);
        }
        if (policyEpoch < 0L) {
            throw new IllegalArgumentException("policyEpoch must be nonnegative");
        }
        Objects.requireNonNull(expiresAt, "expiresAt");
        scopes = snapshot;
    }

    /**
     * Returns only the simple type name so caller identity and scopes never appear in diagnostics.
     *
     * @return the constant string {@code "Identity"}
     */
    @Override
    public final String toString() {
        return "Identity";
    }
}
