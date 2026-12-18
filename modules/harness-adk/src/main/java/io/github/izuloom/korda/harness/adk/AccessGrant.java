package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import java.time.Instant;
import java.util.Arrays;

/**
 * Short-lived, owned, non-serializable bearer credential grant bound to a single {@link Scope}.
 *
 * <p>Constructs a defensive copy of the supplied token array. {@link #copyToken()} returns a fresh
 * copy that the receiving adapter must clear in a {@code finally} block. {@link #close()} is
 * idempotent, thread-safe, zeroes the held character array, and causes subsequent {@link #copyToken()}
 * calls to fail with {@link IllegalStateException}. {@link #toString()} is always redacted and never
 * reveals token material.</p>
 */
public final class AccessGrant implements AutoCloseable {
    private final Object lock = new Object();
    private final char[] token;
    private final Instant expiresAt;
    private final Scope scope;
    private boolean closed;

    /**
     * Creates an owned {@link AccessGrant} holding a defensive copy of {@code token}.
     *
     * @param token non-empty bearer token characters (copied defensively; caller may clear immediately)
     * @param expiresAt UTC expiration timestamp for the credential
     * @param scope immutable authorization scope bound to this credential
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code token} is empty or contains whitespace/control chars
     */
    public AccessGrant(char[] token, Instant expiresAt, Scope scope) {
        AdkChecks.requireNonNull(token, "token");
        if (token.length == 0) {
            throw new IllegalArgumentException("token must not be empty");
        }
        for (char c : token) {
            if (c <= 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("token must not contain whitespace or control characters");
            }
        }
        this.token = Arrays.copyOf(token, token.length);
        this.expiresAt = AdkChecks.requireNonNull(expiresAt, "expiresAt");
        this.scope = AdkChecks.requireNonNull(scope, "scope");
    }

    /**
     * Returns a fresh defensive copy of the bearer token characters.
     *
     * <p>The caller owns the returned array and must clear it in a {@code finally} block.</p>
     *
     * @return a fresh non-empty copy of the bearer token
     * @throws IllegalStateException if this grant has already been closed
     */
    public char[] copyToken() {
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("AccessGrant is closed");
            }
            return Arrays.copyOf(token, token.length);
        }
    }

    /**
     * Returns the UTC instant at which this grant expires.
     *
     * @return credential expiry instant
     */
    public Instant expiresAt() {
        return expiresAt;
    }

    /**
     * Returns the immutable {@link Scope} bound to this grant.
     *
     * @return bound authorization scope
     */
    public Scope scope() {
        return scope;
    }

    /**
     * Returns whether this grant has been closed and its held token buffer cleared.
     *
     * @return {@code true} after {@link #close()} has completed
     */
    public boolean closed() {
        synchronized (lock) {
            return closed;
        }
    }

    /**
     * Idempotently clears the held token character array and marks this grant closed.
     */
    @Override
    public void close() {
        synchronized (lock) {
            if (!closed) {
                Arrays.fill(token, '\0');
                closed = true;
            }
        }
    }

    /**
     * Returns a redacted string representation that never exposes credential material.
     *
     * @return safe redacted summary
     */
    @Override
    public String toString() {
        return "AccessGrant[scope=" + scope + ", expiresAt=" + expiresAt + ", closed=" + closed() + "]";
    }
}
