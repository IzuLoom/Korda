package io.github.izuloom.korda.signalr.internal.wire.frame;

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
        throw new UnsupportedOperationException("Not yet implemented");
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
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
