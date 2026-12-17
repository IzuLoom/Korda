package io.github.izuloom.korda.release;

import java.io.IOException;

/**
 * Trusted external consumer adapter that verifies one immutable {@link CandidateSet} for a single
 * assigned {@link ScenarioKey} and {@link Identity}.
 *
 * <p>Executes on the caller worker, records negative check results as {@link Evidence}, and throws
 * {@link IOException} when verification cannot obtain trustworthy observations. Implementations
 * must never publish or mutate the candidate.
 */
@FunctionalInterface
public interface ArtifactVerifier {

    /**
     * Verifies the supplied immutable candidate set for one assigned scenario key and identity.
     *
     * @param set sealed candidate inventory to verify without mutation
     * @param id protected execution identity for this verification job
     * @param key exact scenario key assigned to this verifier
     * @return immutable terminal {@link Evidence} observation
     * @throws IOException if trustworthy observations cannot be obtained
     */
    Evidence verify(CandidateSet set, Identity id, ScenarioKey key) throws IOException;
}
