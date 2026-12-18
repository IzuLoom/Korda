package io.github.izuloom.korda.sandbox;

import io.github.izuloom.korda.workspace.WorkspaceLease;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Pure, deterministic, unsigned admission policy calculator for {@link SandboxSpec},
 * {@link WorkspaceLease}, and {@link CapabilityReport}.
 *
 * <p>Decisions returned by {@link #decide(SandboxSpec, WorkspaceLease, CapabilityReport, Instant)}
 * always have an empty {@link PolicyDecision#id()} and can never mint launch authority on their own.
 */
public final class Admission {

    /** Prevents instantiation of this stateless admission calculator. */
    private Admission() {}

    /**
     * Deterministically normalizes mandatory requirements and evaluates capability proofs at UTC
     * instant {@code now}, returning an unsigned {@link PolicyDecision} with empty {@code id}.
     *
     * @param spec validated sandbox specification
     * @param lease active matching workspace lease
     * @param report target capability report
     * @param now evaluation UTC millisecond instant
     * @return unsigned {@link PolicyDecision} (always {@code id().isEmpty()})
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code now} lacks millisecond precision or baseline requirements conflict
     * @throws SandboxException with code {@code STALE_DECISION} if {@code lease} does not match {@code spec.workspace()} or is expired at {@code now}
     */
    public static PolicyDecision decide(
            SandboxSpec spec,
            WorkspaceLease lease,
            CapabilityReport report,
            Instant now) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(report, "report");
        SandboxValidation.requireWholeMillis(now, "now");

        // Validate requirements/normalization first or lease staleness?
        // Spec: "A malformed value is rejected before policy computation.
        // A structurally valid but already expired lease fails STALE_DECISION even with an invalid report."
        List<Requirement> effective = NormalizedRequirements.normalize(spec, lease);

        if (!lease.ref().equals(spec.workspace()) || !now.isBefore(lease.expiresAt())) {
            throw new SandboxException("STALE_DECISION", "admission-stale-lease");
        }

        String specDigest = SandboxDigests.spec(spec);
        NormalizedRequirements.ReductionResult result =
                NormalizedRequirements.evaluate(spec, lease, report, now, effective);

        return new PolicyDecision(
                "",
                specDigest,
                lease.mappingDigest(),
                spec.policyDigest(),
                report,
                effective,
                result.gaps(),
                result.denial(),
                result.expiresAt());
    }
}
