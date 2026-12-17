package io.github.izuloom.korda.skills;

/**
 * Host-supplied authorization and provenance policy evaluated before every catalog operation and
 * again before exposing verified bytes.
 *
 * <p>Implementations authenticate external provenance, validate compatibility, scope, operation,
 * and current grants. A {@code false} return value or any thrown exception denies the operation.
 * Package instructions, descriptions, and {@code allowed-tools} metadata must never grant access.
 */
public interface TrustPolicy {
    /**
     * Determines whether the authenticated caller scope is permitted to execute {@code operation}
     * against the pinned {@code manifest}.
     *
     * <p>This method may be invoked concurrently from catalog worker threads and must be
     * thread-safe. Returning {@code false} or throwing any exception denies the operation.
     *
     * @param manifest externally pinned skill manifest
     * @param scope authenticated caller scope
     * @param operation catalog operation being authorized
     * @return {@code true} only if external provenance, compatibility, and live grants permit the
     *     operation
     */
    boolean permits(Manifest manifest, Scope scope, SkillOperation operation);
}
