package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.util.List;
import java.util.Objects;

/**
 * Immutable release gate adjudication result combining closed-set verdict, deterministically
 * ordered discrepancy findings, and the canonical SHA-256 digest of the ordered evidence array.
 *
 * <p>Records contributing to {@code evidenceDigest} are sorted by scenario {@code id},
 * {@code target}, {@code producer}, {@code job}, and numeric {@code attempt}, breaking ties by
 * canonical JSON bytes. A {@link Verdict#PASS} alone does not authorize publication without host
 * signature and cleanup verification. Instances are immutable and thread-safe, with standard
 * component-based {@code equals}, {@code hashCode}, and {@code toString}.
 *
 * @param verdict closed-set adjudication verdict ({@code FAIL > INCOMPLETE > PASS})
 * @param findings deterministically ordered unmodifiable list of discrepancy findings
 * @param evidenceDigest lowercase 64-hex SHA-256 of the canonical ordered evidence array
 */
public record Decision(Verdict verdict, List<Finding> findings, String evidenceDigest) {

    /**
     * Validates verdict, findings list, and SHA-256 evidence digest, copying {@code findings} into
     * an unmodifiable list.
     *
     * @param verdict adjudication verdict
     * @param findings ordered discrepancy findings
     * @param evidenceDigest lowercase 64-hex SHA-256 of the canonical evidence array
     * @throws NullPointerException if any argument or finding element is null
     * @throws IllegalArgumentException if {@code evidenceDigest} is not a valid 64-hex SHA-256
     */
    public Decision {
        Objects.requireNonNull(verdict, "verdict");
        findings = Validation.copyList(findings, "findings");
        Validation.requireSha256(evidenceDigest, "evidenceDigest");
    }
}
