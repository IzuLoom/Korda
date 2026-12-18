package io.github.izuloom.korda.sandbox;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Monotone cleanup proof or pending-obligation receipt for a sandbox lease.
 *
 * <p>Revisions start at 1. {@link Cleanup#CLEAN} requires an empty {@code outstanding} list,
 * whereas {@link Cleanup#CLEANUP_PENDING} requires at least one stable obligation code.
 *
 * @param sandboxId opaque sandbox lease identifier
 * @param revision positive monotone receipt revision ({@code >= 1})
 * @param disposition terminal {@link Cleanup#CLEAN} or pending {@link Cleanup#CLEANUP_PENDING}
 * @param observedAt UTC millisecond instant when cleanup evidence was recorded
 * @param outstanding immutable list of stable pending obligation codes (empty iff {@link Cleanup#CLEAN})
 * @param evidenceDigest 64-character lowercase hex SHA-256 digest of the cleanup evidence
 */
public record CleanupReceipt(
        String sandboxId,
        long revision,
        Cleanup disposition,
        Instant observedAt,
        List<String> outstanding,
        String evidenceDigest) {

    /**
     * Validates revision bounds, disposition/outstanding invariants, timestamp precision, digest
     * format, and defensively copies {@code outstanding}.
     *
     * @throws NullPointerException if any component or list element is null
     * @throws IllegalArgumentException if revision, disposition invariants, codes, or digest are invalid
     */
    public CleanupReceipt {
        SandboxValidation.requireId(sandboxId, "sandboxId");
        if (revision < 1L) {
            throw new IllegalArgumentException("cleanup receipt revision must be >= 1");
        }
        Objects.requireNonNull(disposition, "disposition");
        SandboxValidation.requireWholeMillis(observedAt, "observedAt");
        outstanding = SandboxValidation.validateAndCopyCodeList(outstanding, "outstanding");
        if (disposition == Cleanup.CLEAN && !outstanding.isEmpty()) {
            throw new IllegalArgumentException("CLEAN receipt must have no outstanding obligations");
        }
        if (disposition == Cleanup.CLEANUP_PENDING && outstanding.isEmpty()) {
            throw new IllegalArgumentException(
                    "CLEANUP_PENDING receipt must record at least one outstanding obligation");
        }
        SandboxValidation.requireHex64(evidenceDigest, "evidenceDigest");
    }

    /**
     * Renders this cleanup receipt in redacted form.
     *
     * @return {@code "CleanupReceipt[redacted]"}
     */
    @Override
    public final String toString() {
        return "CleanupReceipt[redacted]";
    }
}
