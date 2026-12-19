package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable owner of a complete framed SignalR wire payload exposing fresh read-only views.
 */
public final class FramedPayload {

    private final byte[] bytes;

    /**
     * Constructs a framed payload owning the provided private byte array without additional copying.
     *
     * @param ownedBytes newly allocated private byte array not aliased elsewhere
     */
    private FramedPayload(byte[] ownedBytes) {
        this.bytes = ownedBytes;
    }

    /**
     * Creates a framed payload from a defensive copy of the supplied byte array.
     *
     * @param framedBytes framed wire bytes
     * @return immutable framed payload
     */
    public static FramedPayload copyOf(byte[] framedBytes) {
        Objects.requireNonNull(framedBytes, "framedBytes");
        return new FramedPayload(framedBytes.clone());
    }

    /**
     * Wraps a freshly allocated private array produced inside this package without a redundant clone.
     *
     * @param ownedBytes unaliased framed wire bytes
     * @return immutable framed payload
     */
    static FramedPayload wrapOwned(byte[] ownedBytes) {
        return new FramedPayload(Objects.requireNonNull(ownedBytes, "ownedBytes"));
    }

    /**
     * Returns the exact length of the framed payload in bytes.
     *
     * @return framed byte length
     */
    public int length() {
        return bytes.length;
    }

    /**
     * Returns a fresh, independent read-only {@link ByteBuffer} view positioned at 0 with limit equal to length.
     *
     * @return fresh read-only byte buffer view
     */
    public ByteBuffer asReadOnlyBuffer() {
        return ByteBuffer.wrap(bytes).asReadOnlyBuffer();
    }

    /**
     * Returns a defensive copy of the framed wire bytes.
     *
     * @return cloned framed byte array
     */
    public byte[] toByteArray() {
        return bytes.clone();
    }

    /**
     * Compares framed payloads by exact byte content.
     *
     * @param other candidate object
     * @return {@code true} if both payloads contain identical bytes
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof FramedPayload payload && Arrays.equals(bytes, payload.bytes);
    }

    /**
     * Computes a content-based hash code over the framed bytes.
     *
     * @return hash code
     */
    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    /**
     * Returns a redacted diagnostic description showing only the framed byte count.
     *
     * @return redacted summary of this framed payload
     */
    @Override
    public String toString() {
        return "FramedPayload[length=" + bytes.length + "]";
    }
}
