package io.github.izuloom.korda.sandbox;

import io.github.izuloom.korda.workspace.TargetRef;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Snapshot of target capability observations bound to a specific {@link TargetRef}, backend, and
 * host build fingerprint.
 *
 * <p>The report validity window is strictly increasing and at most 60 seconds. An empty
 * {@code evidence} list is valid and proves no capability.
 *
 * @param target target host, runtime, and instance identity
 * @param backend opaque identifier of the sandbox backend
 * @param hostBuild opaque fingerprint of host boot, OS build, architecture, and runtime cohort
 * @param observedAt UTC millisecond instant when discovery completed
 * @param expiresAt UTC millisecond instant when the report expires (at most 60 s after observation)
 * @param evidence immutable list of capability proofs (may be empty)
 */
public record CapabilityReport(
        TargetRef target,
        String backend,
        String hostBuild,
        Instant observedAt,
        Instant expiresAt,
        List<Evidence> evidence) {

    /**
     * Validates target identity, report validity window, and defensively copies {@code evidence}.
     *
     * @throws NullPointerException if any component or evidence element is null
     * @throws IllegalArgumentException if identifiers or the report interval violate contract rules
     */
    public CapabilityReport {
        Objects.requireNonNull(target, "target");
        SandboxValidation.requireId(backend, "backend");
        SandboxValidation.requireId(hostBuild, "hostBuild");
        SandboxValidation.requireProofInterval(observedAt, expiresAt, "CapabilityReport");
        Objects.requireNonNull(evidence, "evidence");
        List<Evidence> copy = new ArrayList<>(evidence.size());
        for (Evidence ev : evidence) {
            copy.add(Objects.requireNonNull(ev, "evidence element"));
        }
        evidence = List.copyOf(copy);
    }

    /**
     * Renders this capability report in redacted form.
     *
     * @return {@code "CapabilityReport[redacted]"}
     */
    @Override
    public final String toString() {
        return "CapabilityReport[redacted]";
    }
}
