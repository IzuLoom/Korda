package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;

/**
 * Trusted correction request appending a new authoritative revision for an existing usage fact.
 *
 * <p>Corrections never mutate prior revisions; historical watermarks continue reading earlier
 * revisions unchanged.</p>
 *
 * @param factId stable identifier of the physical usage fact being corrected
 * @param correctionId unique correction identifier (1 to 128 ASCII identifier chars)
 * @param expectedRevision expected current authoritative revision for compare-and-set validation
 * @param replacement replacement normalized token vector
 * @param proofDigest non-blank digest of the independent correction proof
 * @param correctedAt UTC timestamp when the correction was authorized
 * @param reason non-blank audit explanation for the correction
 */
public record UsageCorrection(
        UsageFactId factId,
        String correctionId,
        long expectedRevision,
        TokenVector replacement,
        String proofDigest,
        Instant correctedAt,
        String reason) {
    /** Validates non-null components, correction ID, nonnegative expected revision, and non-blank metadata. */
    public UsageCorrection {
        Validation.requireNonNull(factId, "factId");
        Validation.requireId(correctionId, "correctionId");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
        Validation.requireNonNull(replacement, "replacement");
        Validation.requireNonBlank(proofDigest, "proofDigest");
        Validation.requireNonNull(correctedAt, "correctedAt");
        Validation.requireNonBlank(reason, "reason");
    }
}
