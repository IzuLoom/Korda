package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Arrays;
import java.util.Objects;

/**
 * Short-lived handshake proof bound to a connection transport identifier.
 *
 * <p>Accepts 1..16384 credential bytes, defensively copies input and output buffers, zeroes retained
 * bytes synchronously on {@link #close()}, and uses identity equality only. Concurrent reads racing
 * {@link #close()} return either an intact pre-close copy or throw {@link IllegalStateException}.
 */
public final class Evidence implements AutoCloseable {
    private final Object lock = new Object();
    private final String transportId;
    private final byte[] credential;
    private boolean closed;

    /**
     * Constructs a short-lived handshake proof bound to {@code transportId}.
     *
     * @param transportId connection transport identifier matching {@code [A-Za-z0-9_-]{1,128}}
     * @param credential credential proof bytes with length in {@code 1..16384}
     * @throws NullPointerException if {@code transportId} or {@code credential} is null
     * @throws IllegalArgumentException if {@code transportId} is invalid or {@code credential}
     *     length is outside {@code 1..16384}
     */
    public Evidence(String transportId, byte[] credential) {
        this.transportId = FieldLimits.requirePlainId(transportId, "transportId");
        Objects.requireNonNull(credential, "credential");
        if (credential.length == 0 || credential.length > FieldLimits.MAX_EVIDENCE_BYTES) {
            throw new IllegalArgumentException("credential length must be in 1..16384");
        }
        this.credential = credential.clone();
    }

    /**
     * Returns the bound transport identifier, which remains readable after {@link #close()}.
     *
     * @return validated transport identifier
     */
    public String transportId() {
        return transportId;
    }

    /**
     * Returns a freshly copied credential byte array while this proof remains open.
     *
     * <p>Callers are responsible for erasing the returned buffer once authentication completes.
     *
     * @return defensive copy of the credential bytes
     * @throws IllegalStateException if this proof has already been closed
     */
    public byte[] credential() {
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("Evidence is closed");
            }
            return credential.clone();
        }
    }

    /**
     * Synchronously zeroes the retained credential bytes and marks this proof closed.
     *
     * <p>This operation is idempotent and thread-safe with respect to {@link #credential()}.
     */
    @Override
    public void close() {
        synchronized (lock) {
            if (!closed) {
                closed = true;
                Arrays.fill(credential, (byte) 0);
            }
        }
    }

    /**
     * Returns a sanitized type-name representation omitting both transport identifier and bytes.
     *
     * @return {@code "Evidence"}
     */
    @Override
    public String toString() {
        return "Evidence";
    }
}
