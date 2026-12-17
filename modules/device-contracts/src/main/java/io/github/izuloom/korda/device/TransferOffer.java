package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Objects;

/**
 * Metadata-only transfer negotiation offer submitted by a connector to reserve an authorized
 * out-of-band HTTPS transfer with the host {@link TransferBroker}.
 *
 * @param requestId unique attempt identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param transferId stable transfer identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param directionOfBytes transfer byte direction relative to the connector
 * @param length total byte length in {@code 0..1099511627776} (1 TiB inclusive)
 * @param digest lowercase 64-character SHA-256 hex digest of the transfer content
 * @param expiresMs positive UTC expiry timestamp in milliseconds
 * @param grantRef opaque authorization grant reference matching {@code [A-Za-z0-9_-]{1,128}}
 */
public record TransferOffer(
        String requestId,
        String transferId,
        Direction directionOfBytes,
        long length,
        String digest,
        long expiresMs,
        String grantRef) {
    /**
     * Direction of content transfer relative to the initiating connector.
     */
    public enum Direction {
        /** Connector uploads content to the host HTTPS transfer service. */
        UPLOAD,
        /** Connector downloads content from the host HTTPS transfer service. */
        DOWNLOAD
    }

    /**
     * Validates identifiers, non-null direction, inclusive 1 TiB length bound, SHA-256 digest and
     * positive UTC expiry.
     *
     * @throws NullPointerException if any reference component is null
     * @throws IllegalArgumentException if any field violates DEV-C01 transfer limits
     */
    public TransferOffer {
        FieldLimits.requirePlainId(requestId, "requestId");
        FieldLimits.requirePlainId(transferId, "transferId");
        Objects.requireNonNull(directionOfBytes, "directionOfBytes");
        if (length < 0L || length > FieldLimits.MAX_TRANSFER_BYTES) {
            throw new IllegalArgumentException("Transfer length must be in 0..1099511627776");
        }
        FieldLimits.requireSha256Hex(digest, "digest");
        FieldLimits.requirePositiveLong(expiresMs, "expiresMs");
        FieldLimits.requirePlainId(grantRef, "grantRef");
    }

    /**
     * Returns a sanitized type-name representation omitting transfer metadata and grant reference.
     *
     * @return {@code "TransferOffer"}
     */
    @Override
    public final String toString() {
        return "TransferOffer";
    }
}
