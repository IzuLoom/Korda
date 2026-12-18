package io.github.izuloom.korda.sandbox;

import java.time.Instant;
import java.util.Objects;

/**
 * One time-bounded host capability observation for a single {@link Feature} and canonical value.
 *
 * <p>Requires a 64-character lowercase SHA-256 {@code proofDigest} and a strictly increasing
 * whole-millisecond interval {@code observedAt < expiresAt} of at most 60 seconds.
 *
 * @param feature observed policy axis
 * @param value canonical feature value covered by this proof
 * @param assurance observed assurance level
 * @param source opaque identifier of the verifying probe or source
 * @param proofDigest 64-character lowercase hex SHA-256 digest of the underlying proof
 * @param observedAt UTC millisecond instant when the evidence was observed
 * @param expiresAt UTC millisecond instant when the evidence expires (at most 60 s after observation)
 */
public record Evidence(
        Feature feature,
        String value,
        Assurance assurance,
        String source,
        String proofDigest,
        Instant observedAt,
        Instant expiresAt) {

    /**
     * Validates feature value grammar, assurance, source ID, proof digest, and bounded time interval.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any value, digest, or time interval violates contract bounds
     */
    public Evidence {
        SandboxValidation.requireFeatureValue(feature, value);
        Objects.requireNonNull(assurance, "assurance");
        SandboxValidation.requireId(source, "source");
        SandboxValidation.requireHex64(proofDigest, "proofDigest");
        SandboxValidation.requireProofInterval(observedAt, expiresAt, "Evidence");
    }

    /**
     * Renders this evidence record in redacted form.
     *
     * @return {@code "Evidence[redacted]"}
     */
    @Override
    public final String toString() {
        return "Evidence[redacted]";
    }
}
