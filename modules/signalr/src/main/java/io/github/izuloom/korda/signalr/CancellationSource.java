package io.github.izuloom.korda.signalr;

import io.github.izuloom.korda.signalr.internal.binding.CancellationState;

/**
 * Thread-safe owner of a cooperative {@link CancellationToken}.
 */
public final class CancellationSource implements AutoCloseable {

    private final CancellationState state = new CancellationState();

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
        return state;
    }

    /**
     * Atomically transitions this source to the cancelled state and invokes registered listeners outside locks.
     *
     * @return {@code true} if this call performed the live-to-cancelled transition, {@code false} if already cancelled
     */
    public boolean cancel() {
        return state.cancel();
    }

    /**
     * Cancels this source if it is still live and releases listener references.
     */
    @Override
    public void close() {
        state.cancel();
    }
}
