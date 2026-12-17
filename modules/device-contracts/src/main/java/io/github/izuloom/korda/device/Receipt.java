package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;
import io.github.izuloom.korda.device.internal.IntentDigest;

import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable durable receipt record carrying stream coordinates, stable receipt identity, revision,
 * verified SHA-256 payload digest and copied UTF-8 JSON object bytes.
 *
 * <p>Byte arrays are defensively copied on entry and access and compared by content.
 *
 * @param streamId stream identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param seq positive 1-based sequence number
 * @param receiptId stable receipt identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param revision positive receipt revision starting at 1
 * @param digest lowercase 64-character SHA-256 hex digest of exact {@code payload} bytes
 * @param payload bounded UTF-8 JSON object bytes (up to 32768 bytes)
 */
public record Receipt(
        String streamId, long seq, String receiptId, long revision, String digest, byte[] payload) {
    /**
     * Validates identifiers, positive counters, copied UTF-8 JSON payload and exact SHA-256 digest
     * match.
     *
     * @throws NullPointerException if any reference component is null
     * @throws IllegalArgumentException if any field violates DEV-C01 limits or {@code digest} does
     *     not equal the SHA-256 digest of {@code payload}
     */
    public Receipt {
        FieldLimits.requirePlainId(streamId, "streamId");
        FieldLimits.requirePositiveLong(seq, "seq");
        FieldLimits.requirePlainId(receiptId, "receiptId");
        FieldLimits.requirePositiveLong(revision, "revision");
        FieldLimits.requireSha256Hex(digest, "digest");
        payload = FieldLimits.copyAndValidateJsonPayload(payload, "payload");
        String expected = IntentDigest.sha256Hex(payload);
        if (!expected.equals(digest)) {
            throw new IllegalArgumentException("Receipt digest does not match payload SHA-256");
        }
    }

    /**
     * Returns a sanitized type-name representation omitting stream, receipt and payload data.
     *
     * @return {@code "Receipt"}
     */
    @Override
    public final String toString() {
        return "Receipt";
    }

    /**
     * Computes a hash code from all fields using content-based hashing for {@code payload}.
     *
     * @return hash code consistent with {@link #equals(Object)}
     */
    @Override
    public final int hashCode() {
        int result = Objects.hash(streamId, seq, receiptId, revision, digest);
        result = 31 * result + Arrays.hashCode(payload);
        return result;
    }

    /**
     * Compares all receipt fields using content-based equality for {@code payload}.
     *
     * @param other candidate object for equality comparison
     * @return {@code true} if {@code other} is a {@code Receipt} with identical fields and bytes
     */
    @Override
    public final boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Receipt that)) {
            return false;
        }
        return seq == that.seq
                && revision == that.revision
                && streamId.equals(that.streamId)
                && receiptId.equals(that.receiptId)
                && digest.equals(that.digest)
                && Arrays.equals(payload, that.payload);
    }

    /**
     * Returns the receipt stream identifier.
     *
     * @return validated stream identifier
     */
    @Override
    public String streamId() {
        return streamId;
    }

    /**
     * Returns the positive 1-based sequence number.
     *
     * @return positive sequence number
     */
    @Override
    public long seq() {
        return seq;
    }

    /**
     * Returns the stable receipt identifier.
     *
     * @return validated receipt identifier
     */
    @Override
    public String receiptId() {
        return receiptId;
    }

    /**
     * Returns the positive receipt revision.
     *
     * @return positive revision
     */
    @Override
    public long revision() {
        return revision;
    }

    /**
     * Returns the verified lowercase 64-character SHA-256 digest of {@code payload}.
     *
     * @return verified payload SHA-256 digest
     */
    @Override
    public String digest() {
        return digest;
    }

    /**
     * Returns a freshly copied byte array of the validated UTF-8 JSON receipt payload.
     *
     * @return defensive copy of receipt payload bytes
     */
    @Override
    public byte[] payload() {
        return payload.clone();
    }
}
