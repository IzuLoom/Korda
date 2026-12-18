package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import java.util.Optional;
import java.util.Set;

/**
 * Immutable outbound egress allowlist restricting approved Google Cloud hostnames, regions, and
 * optional host proxy reference.
 *
 * <p>All hostnames must be valid lowercase DNS names with no scheme, port, or path. All regions
 * must be lowercase region identifiers. Both allowlists must be non-empty.</p>
 *
 * @param approvedHosts non-empty immutable set of lowercase approved DNS hostnames
 * @param approvedRegions non-empty immutable set of lowercase approved Cloud regions
 * @param proxyRef optional non-blank opaque host proxy reference
 */
public record EgressPolicy(
        Set<String> approvedHosts,
        Set<String> approvedRegions,
        Optional<String> proxyRef) {

    /**
     * Validates non-empty lowercase host and region allowlists and optional proxy reference,
     * defensively copying both sets.
     *
     * @throws NullPointerException if any component or set element is null
     * @throws IllegalArgumentException if either allowlist is empty, any hostname or region is
     *     invalid, or a present {@code proxyRef} is blank
     */
    public EgressPolicy {
        approvedHosts = AdkChecks.copySet(approvedHosts, "approvedHosts");
        if (approvedHosts.isEmpty()) {
            throw new IllegalArgumentException("approvedHosts must not be empty");
        }
        for (String host : approvedHosts) {
            AdkChecks.requireDnsHost(host, "approvedHosts element");
        }
        approvedRegions = AdkChecks.copySet(approvedRegions, "approvedRegions");
        if (approvedRegions.isEmpty()) {
            throw new IllegalArgumentException("approvedRegions must not be empty");
        }
        for (String region : approvedRegions) {
            AdkChecks.requireRegion(region, "approvedRegions element");
        }
        AdkChecks.requireOptional(proxyRef, "proxyRef");
        proxyRef.ifPresent(ref -> AdkChecks.requireNonBlank(ref, "proxyRef"));
    }
}
