package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.time.Instant;
import java.util.Objects;

/**
 * Host-authenticated process facts bound to one external report assignment.
 *
 * <p>{@code rawSha256} is the SHA-256 digest of the external input file bytes and is distinct from
 * any inner trace digest embedded in a {@code korda-release/1} document. Reversed intervals
 * ({@code end < start}), blank identity fields, and malformed digests are rejected synchronously
 * at construction. Instances are immutable and thread-safe, with standard component-based
 * {@code equals}, {@code hashCode}, and {@code toString}.
 *
 * @param key exact scenario key bound to this external assignment
 * @param toolVersion exact tool version (1 to 128 printable ASCII characters excluding spaces)
 * @param start authenticated UTC start instant
 * @param end authenticated UTC end instant (must not precede {@code start})
 * @param exit authenticated outer process exit status
 * @param rawSha256 lowercase 64-hex SHA-256 of the raw external input file bytes
 * @param environmentDigest lowercase 64-hex SHA-256 of the observed environment fingerprint
 * @param cleanupRef opaque cleanup correlation identifier in the trusted receipt store
 */
public record ReportFacts(
        ScenarioKey key,
        String toolVersion,
        Instant start,
        Instant end,
        int exit,
        String rawSha256,
        String environmentDigest,
        String cleanupRef) {

    /**
     * Validates all protected process facts and rejects reversed time intervals.
     *
     * @param key assigned scenario key
     * @param toolVersion exact tool version token
     * @param start UTC start instant
     * @param end UTC end instant (not before {@code start})
     * @param exit outer process exit status
     * @param rawSha256 lowercase 64-hex SHA-256 of the raw input file
     * @param environmentDigest lowercase 64-hex SHA-256 of the environment fingerprint
     * @param cleanupRef opaque cleanup correlation identifier
     * @throws NullPointerException if any reference component is null
     * @throws IllegalArgumentException if any token, digest, or time ordering is invalid
     */
    public ReportFacts {
        Objects.requireNonNull(key, "key");
        Validation.requireToolVersion(toolVersion, "toolVersion");
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        if (end.isBefore(start)) {
            throw new IllegalArgumentException("end (" + end + ") cannot precede start (" + start + ")");
        }
        Validation.requireSha256(rawSha256, "rawSha256");
        Validation.requireSha256(environmentDigest, "environmentDigest");
        Validation.requireIdentifier(cleanupRef, "cleanupRef");
    }
}
