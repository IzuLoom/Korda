package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import java.time.Duration;

/**
 * Explicit Google Cloud Vertex AI endpoint and timeout profile bound to an adapter instance.
 *
 * <p>The adapter targets the explicit Google Cloud endpoint family only and rejects blank fields,
 * non-positive timeouts, unapproved regions, or ambient API-key fallbacks.</p>
 *
 * @param project non-blank Google Cloud project identifier
 * @param location lowercase Google Cloud region included in {@code egressPolicy.approvedRegions()}
 * @param apiVersion non-blank explicit Vertex AI API version (for example {@code v1})
 * @param credentialRef non-blank opaque credential reference resolved via {@link IdentitySource}
 * @param connectTimeout strictly positive HTTP connection timeout
 * @param requestTimeout strictly positive HTTP request timeout
 * @param egressPolicy immutable outbound host and region egress allowlist
 */
public record CloudProfile(
        String project,
        String location,
        String apiVersion,
        String credentialRef,
        Duration connectTimeout,
        Duration requestTimeout,
        EgressPolicy egressPolicy) {

    /**
     * Validates all profile fields, positive timeouts, and region allowlist membership synchronously.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any string is blank, timeouts are non-positive, or
     *     {@code location} is not approved by {@code egressPolicy}
     */
    public CloudProfile {
        AdkChecks.requireNonBlank(project, "project");
        AdkChecks.requireRegion(location, "location");
        AdkChecks.requireNonBlank(apiVersion, "apiVersion");
        AdkChecks.requireNonBlank(credentialRef, "credentialRef");
        AdkChecks.requirePositiveDuration(connectTimeout, "connectTimeout");
        AdkChecks.requirePositiveDuration(requestTimeout, "requestTimeout");
        AdkChecks.requireNonNull(egressPolicy, "egressPolicy");
        if (!egressPolicy.approvedRegions().contains(location)) {
            throw new IllegalArgumentException("location is not approved by egressPolicy: " + location);
        }
    }
}
