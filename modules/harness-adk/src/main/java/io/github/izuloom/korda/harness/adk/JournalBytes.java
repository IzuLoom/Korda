package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import java.util.Arrays;

/**
 * Owned, non-serializable, redacting byte buffer carrying protected journal or trusted instruction
 * payloads of {@code 1..4194304} bytes.
 *
 * <p>The constructor takes a defensive copy of the input array. {@link #copy()} is serialized
 * against {@link #close()} and returns a fresh defensive copy or throws
 * {@link IllegalStateException} once closed. {@link #length()} preserves the original byte length
 * even after close. {@link #close()} is idempotent and zeroes the owned byte array.
 * {@link #toString()} never emits payload bytes.</p>
 */
public final class JournalBytes implements AutoCloseable {
    private final Object lock = new Object();
    private final byte[] bytes;
    private final int length;
    private boolean closed;

    /**
     * Constructs an owned {@link JournalBytes} holding a defensive copy of {@code bytes}.
     *
     * @param bytes non-null payload array whose length is within {@code [1, 4194304]}
     * @throws NullPointerException if {@code bytes} is null
     * @throws IllegalArgumentException if {@code bytes.length} is {@code 0} or exceeds {@code 4194304}
     */
    public JournalBytes(byte[] bytes) {
        AdkChecks.requireNonNull(bytes, "bytes");
        AdkChecks.requireRange(bytes.length, 1, AdkChecks.MAX_JOURNAL_BYTES, "bytes.length");
        this.bytes = Arrays.copyOf(bytes, bytes.length);
        this.length = bytes.length;
    }

    /**
     * Returns the immutable original byte length of this buffer, preserved after {@link #close()}.
     *
     * @return original payload byte length in {@code [1, 4194304]}
     */
    public int length() {
        return length;
    }

    /**
     * Returns a fresh defensive copy of the held bytes, serialized against {@link #close()}.
     *
     * @return fresh byte array copy matching the original payload
     * @throws IllegalStateException if this handle has been closed
     */
    public byte[] copy() {
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("JournalBytes is closed");
            }
            return Arrays.copyOf(bytes, length);
        }
    }

    /**
     * Returns whether this handle has been closed and its held byte array zeroed.
     *
     * @return {@code true} once {@link #close()} has completed
     */
    public boolean closed() {
        synchronized (lock) {
            return closed;
        }
    }

    /**
     * Idempotently clears the owned byte array and marks this handle closed.
     */
    @Override
    public void close() {
        synchronized (lock) {
            if (!closed) {
                Arrays.fill(bytes, (byte) 0);
                closed = true;
            }
        }
    }

    /**
     * Returns a redacted string representation that never reveals payload bytes.
     *
     * @return safe redacted summary containing only length and closed state
     */
    @Override
    public String toString() {
        return "JournalBytes[length=" + length + ", closed=" + closed() + "]";
    }
}
