package io.github.izuloom.korda.signalr;

/**
 * Cooperative one-shot cancellation token supporting thread-safe listener registration and lock-free notification.
 */
public interface CancellationToken {

    /**
     * Returns whether cancellation has been signalled on this token.
     *
     * @return {@code true} once cancelled
     */
    boolean isCancelled();

    /**
     * Registers a callback to run once upon cancellation, or executes it immediately on the calling thread if
     * this token is already cancelled.
     *
     * @param callback non-null cancellation callback
     * @return idempotent registration handle for removing the callback before notification
     * @throws NullPointerException if {@code callback} is null
     */
    Registration onCancel(Runnable callback);

    /**
     * Handle representing one callback registration on a {@link CancellationToken}.
     */
    interface Registration extends AutoCloseable {

        /**
         * Idempotently unregisters the associated callback if it has not already been claimed by cancellation.
         */
        @Override
        void close();
    }
}
