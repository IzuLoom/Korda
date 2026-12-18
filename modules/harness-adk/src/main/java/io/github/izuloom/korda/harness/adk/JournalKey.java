package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.SessionId;

/**
 * Immutable durable session identity mapping one namespace, application, opaque user reference,
 * and ADK session reference to one isolated HNS {@link SessionId} and {@link BranchId}.
 *
 * <p>{@code sessionRef} must match {@code [A-Za-z0-9_-]{1,128}} with no slashes.</p>
 *
 * @param namespace non-blank NFC tenant/authority namespace
 * @param app non-blank NFC application identifier matching the root agent name
 * @param userRef non-blank NFC opaque user reference resolved by the trusted host
 * @param sessionRef strict ADK session identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param sessionId immutable HNS session identifier bound to this key
 * @param branchId immutable HNS branch identifier bound to this key
 */
public record JournalKey(
        String namespace,
        String app,
        String userRef,
        String sessionRef,
        SessionId sessionId,
        BranchId branchId) {

    /**
     * Validates all identity fields and strict {@code sessionRef} grammar synchronously.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any string is blank/non-NFC or {@code sessionRef}
     *     violates {@code [A-Za-z0-9_-]{1,128}}
     */
    public JournalKey {
        AdkChecks.requireIdentifier(namespace, "namespace");
        AdkChecks.requireIdentifier(app, "app");
        AdkChecks.requireIdentifier(userRef, "userRef");
        AdkChecks.requireSafeId(sessionRef, "sessionRef");
        AdkChecks.requireNonNull(sessionId, "sessionId");
        AdkChecks.requireNonNull(branchId, "branchId");
    }
}
