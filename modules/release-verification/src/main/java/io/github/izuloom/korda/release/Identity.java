package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;

/**
 * Immutable protected execution identity binding tag, pipeline, job, and attempt number to a
 * release, full source commit, and exact candidate, policy, and plan digests.
 *
 * <p>Attempts start at {@code 1}. Earlier attempts are retained in history rather than discarded
 * after retries. Instances are immutable and thread-safe, with standard component-based
 * {@code equals}, {@code hashCode}, and {@code toString}.
 *
 * @param releaseId stable release identifier
 * @param commit full lowercase 40- or 64-hex commit identifier
 * @param tag protected nonempty tag identifier
 * @param pipeline protected nonempty pipeline identifier
 * @param job protected nonempty job identifier
 * @param attempt positive 1-based attempt number
 * @param candidateDigest lowercase 64-hex candidate manifest digest
 * @param policyDigest lowercase 64-hex protected policy digest
 * @param planDigest lowercase 64-hex canonical plan digest
 */
public record Identity(
        String releaseId,
        String commit,
        String tag,
        String pipeline,
        String job,
        int attempt,
        String candidateDigest,
        String policyDigest,
        String planDigest) {

    /**
     * Validates all identity strings, commit hash, positive attempt number, and all three SHA-256
     * digests.
     *
     * @param releaseId stable release identifier
     * @param commit full lowercase 40- or 64-hex commit identifier
     * @param tag protected tag identifier
     * @param pipeline protected pipeline identifier
     * @param job protected job identifier
     * @param attempt 1-based attempt number
     * @param candidateDigest lowercase 64-hex candidate digest
     * @param policyDigest lowercase 64-hex policy digest
     * @param planDigest lowercase 64-hex plan digest
     * @throws NullPointerException if any string component is null
     * @throws IllegalArgumentException if any identifier, digest, commit, or attempt is invalid
     */
    public Identity {
        Validation.requireIdentifier(releaseId, "releaseId");
        Validation.requireCommit(commit, "commit");
        Validation.requireIdentifier(tag, "tag");
        Validation.requireIdentifier(pipeline, "pipeline");
        Validation.requireIdentifier(job, "job");
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt must be >= 1: " + attempt);
        }
        Validation.requireSha256(candidateDigest, "candidateDigest");
        Validation.requireSha256(policyDigest, "policyDigest");
        Validation.requireSha256(planDigest, "planDigest");
    }
}
