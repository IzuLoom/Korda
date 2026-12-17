package io.github.izuloom.korda.device;

/**
 * Thread-safe monotonic cancellation flag exposed to an executing {@link ServiceHandler}.
 *
 * <p>Starts {@code false} at admission and transitions to {@code true} at most once following an
 * authorized cancellation decision. This flag never implies physical termination by itself.
 */
public interface Cancellation {
    /**
     * Returns whether an authorized cancellation has been signalled for this invocation.
     *
     * @return {@code true} once authorized cancellation has been requested, otherwise {@code false}
     */
    boolean requested();
}
