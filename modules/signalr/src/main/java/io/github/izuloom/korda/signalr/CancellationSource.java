package io.github.izuloom.korda.signalr;

/**
 * Thread-safe owner of a cooperative {@link CancellationToken}.
 */
public final class CancellationSource implements AutoCloseable {

    /**
     * Creates a new live cancellation source.
     */
    public CancellationSource() {}

    /**
     * Returns the {@link CancellationToken} controlled by this source.
     *
     * @return associated cancellation token
     */
    public CancellationToken token() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Atomically transitions this source to the cancelled state and invokes registered listeners outside locks.
     *
     * @return {@code true} if this call performed the live-to-cancelled transition, {@code false} if already cancelled
     */
    public boolean cancel() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Cancels this source if it is still live and releases listener references.
     */
    @Override
    public void close() {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
