package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;

/**
 * Sealed final accounting record for one output channel, tracking total observed bytes, retained
 * prefix bytes, truncation and EOF flags, and independent SHA-256 digests.
 *
 * @param observed total observed byte count ({@code >= retained >= 0})
 * @param retained retained readable prefix byte count ({@code 0 <= retained <= observed})
 * @param truncated {@code true} if any suffix was omitted or EOF could not be proven
 * @param eof {@code true} if genuine stream EOF (or known never-started empty stream) was confirmed
 * @param observedDigest lowercase SHA-256 hex digest of all observed bytes
 * @param retainedDigest lowercase SHA-256 hex digest of the retained prefix bytes
 */
public record ChannelEnd(
        long observed,
        long retained,
        boolean truncated,
        boolean eof,
        String observedDigest,
        String retainedDigest) {
    /**
     * Validates nonnegativity, {@code retained <= observed}, mandatory truncation when observed
     * exceeds retained, and 64-character lowercase SHA-256 hex digests.
     *
     * @throws NullPointerException if either digest is null
     * @throws IllegalArgumentException if lengths, truncation flag, or digest syntax violate invariants
     */
    public ChannelEnd {
        if (retained < 0L || observed < retained) {
            throw new IllegalArgumentException("require 0 <= retained <= observed");
        }
        if (observed > retained && !truncated) {
            throw new IllegalArgumentException("truncated must be true when observed > retained");
        }
        Validation.requireHex64(observedDigest, "observedDigest");
        Validation.requireHex64(retainedDigest, "retainedDigest");
    }

    /**
     * Renders this channel end record in redacted form.
     *
     * @return {@code "ChannelEnd[redacted]"}
     */
    @Override
    public final String toString() {
        return "ChannelEnd[redacted]";
    }
}
