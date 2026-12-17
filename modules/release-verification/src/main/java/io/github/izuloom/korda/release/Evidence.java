package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One terminal verification observation per producer and scenario key.
 *
 * <p>Preserves contradictory external observations (including inverted timestamps) for explicit
 * gate rejection. {@code cleanupRef} is the opaque correlation identifier in the trusted receipt
 * store. {@code findings} is bounded to at most the first 100 entries in stable capture order.
 * Instances are immutable and thread-safe, with standard component-based {@code equals},
 * {@code hashCode}, and {@code toString}.
 *
 * @param identity protected execution identity for this observation
 * @param key scenario key verified by this observation
 * @param producer producer identifier matching REL-1.1 identifier syntax
 * @param toolVersion exact runner or tool version (1 to 128 printable ASCII chars without spaces)
 * @param start actual UTC start timestamp
 * @param end actual UTC end timestamp
 * @param exit signed integer outer process or runner exit status
 * @param verdict producer-reported verdict
 * @param counts sealed execution counts and optional pacing buckets
 * @param rawSha256 lowercase 64-hex SHA-256 of the raw trace or report bytes
 * @param environmentDigest lowercase 64-hex SHA-256 of the observed environment fingerprint
 * @param cleanupRef opaque correlation identifier in the trusted cleanup receipt store
 * @param findings bounded unmodifiable list of at most 100 findings in capture order
 */
public record Evidence(
        Identity identity,
        ScenarioKey key,
        String producer,
        String toolVersion,
        Instant start,
        Instant end,
        int exit,
        Verdict verdict,
        Counts counts,
        String rawSha256,
        String environmentDigest,
        String cleanupRef,
        List<Finding> findings) {

    /**
     * Validates all components, bounds {@code findings} to 100 entries, and copies {@code findings}
     * into an unmodifiable list.
     *
     * @param identity execution identity
     * @param key scenario key
     * @param producer producer identifier
     * @param toolVersion tool version token
     * @param start UTC start instant
     * @param end UTC end instant
     * @param exit process or runner exit code
     * @param verdict reported verdict
     * @param counts sealed execution counts
     * @param rawSha256 lowercase 64-hex raw trace/report digest
     * @param environmentDigest lowercase 64-hex environment fingerprint digest
     * @param cleanupRef opaque cleanup correlation identifier
     * @param findings bounded list of at most 100 findings
     * @throws NullPointerException if any reference component or finding element is null
     * @throws IllegalArgumentException if any identifier, digest, toolVersion, or findings bound
     *     fails validation
     */
    public Evidence {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(key, "key");
        Validation.requireIdentifier(producer, "producer");
        Validation.requireToolVersion(toolVersion, "toolVersion");
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        Objects.requireNonNull(verdict, "verdict");
        Objects.requireNonNull(counts, "counts");
        Validation.requireSha256(rawSha256, "rawSha256");
        Validation.requireSha256(environmentDigest, "environmentDigest");
        Validation.requireIdentifier(cleanupRef, "cleanupRef");
        findings = Validation.copyList(findings, "findings");
        if (findings.size() > Validation.MAX_EVIDENCE_FINDINGS) {
            throw new IllegalArgumentException(
                    "Evidence findings must not exceed 100 entries: " + findings.size());
        }
    }
}
