package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.util.Objects;

/**
 * Unsigned base-128 length-prefix encoder for SignalR binary framing.
 */
public final class BinaryVarint {

    /** Maximum number of bytes in a valid 31-bit SignalR binary length prefix. */
    public static final int MAX_PREFIX_BYTES = 5;

    /** Maximum body length representable in a SignalR binary length prefix. */
    public static final int MAX_BODY_LENGTH = Integer.MAX_VALUE;

    /**
     * Prevents instantiation of this stateless utility class.
     */
    private BinaryVarint() {}

    /**
     * Computes the shortest unsigned base-128 prefix length in bytes for a non-negative body length.
     *
     * @param bodyLength non-negative frame body length in bytes
     * @return encoded varint length between 1 and 5 bytes inclusive
     * @throws IllegalArgumentException if {@code bodyLength} is negative
     */
    public static int encodedLength(int bodyLength) {
        if (bodyLength < 0) {
            throw new IllegalArgumentException("bodyLength must be non-negative: " + bodyLength);
        }
        if (bodyLength < (1 << 7)) {
            return 1;
        }
        if (bodyLength < (1 << 14)) {
            return 2;
        }
        if (bodyLength < (1 << 21)) {
            return 3;
        }
        if (bodyLength < (1 << 28)) {
            return 4;
        }
        return 5;
    }

    /**
     * Writes the shortest unsigned base-128 prefix for {@code bodyLength} into {@code destination} at {@code offset}.
     *
     * @param bodyLength non-negative frame body length in bytes
     * @param destination target byte array
     * @param offset starting index in {@code destination}
     * @return number of prefix bytes written (1 through 5)
     * @throws IllegalArgumentException if {@code bodyLength} is negative or {@code offset} does not fit
     */
    public static int encode(int bodyLength, byte[] destination, int offset) {
        Objects.requireNonNull(destination, "destination");
        int needed = encodedLength(bodyLength);
        if (offset < 0 || offset > destination.length - needed) {
            throw new IllegalArgumentException(
                    "Destination array too small: length=" + destination.length + ", offset=" + offset
                            + ", needed=" + needed);
        }
        int remaining = bodyLength;
        int written = 0;
        do {
            int group = remaining & 0x7F;
            remaining >>>= 7;
            if (remaining != 0) {
                group |= 0x80;
            }
            destination[offset + written] = (byte) group;
            written++;
        } while (remaining != 0);
        return written;
    }
}
