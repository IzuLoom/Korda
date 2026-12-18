package io.github.izuloom.korda.sandbox;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable result of sandbox admission evaluation capturing input digests, observed capabilities,
 * normalized effective requirements, sorted feature gaps, optional denial code, and earliest
 * validity expiry.
 *
 * <p>An empty {@code id} denotes an unsigned diagnostic result that can never authorize
 * {@link SandboxProvider#create(SandboxSpec, PolicyDecision)}. A denied decision always carries an
 * empty {@code id}.
 *
 * @param id empty string for unsigned diagnostics, or 64 lowercase hex digits for a live ticket
 * @param specDigest 64-character lowercase hex SHA-256 digest of the unexpanded {@link SandboxSpec}
 * @param mappingDigest 64-character lowercase hex SHA-256 digest of the verified workspace mapping
 * @param policyDigest 64-character lowercase hex SHA-256 digest of the authorizing policy
 * @param report capability report used during evaluation
 * @param effective immutable list of normalized effective requirements
 * @param gaps immutable list of unmet requested features
 * @param denial optional closed-set failure code when admission is denied
 * @param expiresAt UTC millisecond instant at which this decision ceases to be valid
 */
public record PolicyDecision(
        String id,
        String specDigest,
        String mappingDigest,
        String policyDigest,
        CapabilityReport report,
        List<Requirement> effective,
        List<Feature> gaps,
        Optional<String> denial,
        Instant expiresAt) {

    /**
     * Validates digests, ticket/denial invariants, unique effective requirements, unique gaps, and
     * defensively copies collections.
     *
     * @throws NullPointerException if any component or collection element is null
     * @throws IllegalArgumentException if any digest, ID, denial code, or invariant is violated
     */
    public PolicyDecision {
        SandboxValidation.requireDecisionId(id);
        SandboxValidation.requireHex64(specDigest, "specDigest");
        SandboxValidation.requireHex64(mappingDigest, "mappingDigest");
        SandboxValidation.requireHex64(policyDigest, "policyDigest");
        Objects.requireNonNull(report, "report");
        effective = SandboxValidation.validateAndCopyUniqueRequirements(effective);
        Objects.requireNonNull(gaps, "gaps");
        EnumSet<Feature> seenGaps = EnumSet.noneOf(Feature.class);
        List<Feature> gapCopy = new ArrayList<>(gaps.size());
        for (Feature gap : gaps) {
            Objects.requireNonNull(gap, "gap");
            if (!seenGaps.add(gap)) {
                throw new IllegalArgumentException("duplicate gap feature " + gap.name());
            }
            gapCopy.add(gap);
        }
        gaps = List.copyOf(gapCopy);
        Objects.requireNonNull(denial, "denial");
        if (denial.isPresent()) {
            SandboxValidation.requireErrorCode(denial.get());
            if (!id.isEmpty()) {
                throw new IllegalArgumentException("denied decision must not carry a live ticket id");
            }
        }
        SandboxValidation.requireWholeMillis(expiresAt, "expiresAt");
    }

    /**
     * Renders this policy decision in redacted form.
     *
     * @return {@code "PolicyDecision[redacted]"}
     */
    @Override
    public final String toString() {
        return "PolicyDecision[redacted]";
    }
}
