package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;

/**
 * Auditor-protected pointer to a redacted raw usage capture artifact.
 *
 * <p>Access to raw evidence is authorized independently of summary views and expires according to
 * the host retention policy.</p>
 *
 * @param sdkType non-blank SDK implementation identifier
 * @param sdkVersion non-blank SDK version string
 * @param apiVersion non-blank provider API version string
 * @param captureLayer non-blank layer where the usage artifact was captured
 * @param kind capture classification ({@code WIRE_USAGE} or {@code SDK_SNAPSHOT})
 * @param objectId non-blank scoped storage object identifier
 * @param sha256 lowercase 64-character hexadecimal SHA-256 digest of the stored raw artifact
 * @param accessPolicy non-blank access policy reference governing auditor reads
 * @param expiresAt UTC expiration timestamp after which raw lookups return {@code GONE}
 */
public record RawUsageRef(
        String sdkType,
        String sdkVersion,
        String apiVersion,
        String captureLayer,
        CaptureKind kind,
        String objectId,
        String sha256,
        String accessPolicy,
        Instant expiresAt) {
    /** Validates non-blank metadata, capture kind, lowercase SHA-256 digest, and expiry timestamp. */
    public RawUsageRef {
        Validation.requireNonBlank(sdkType, "sdkType");
        Validation.requireNonBlank(sdkVersion, "sdkVersion");
        Validation.requireNonBlank(apiVersion, "apiVersion");
        Validation.requireNonBlank(captureLayer, "captureLayer");
        Validation.requireNonNull(kind, "kind");
        Validation.requireNonBlank(objectId, "objectId");
        Validation.requireSha256(sha256, "sha256");
        Validation.requireNonBlank(accessPolicy, "accessPolicy");
        Validation.requireNonNull(expiresAt, "expiresAt");
    }
}
