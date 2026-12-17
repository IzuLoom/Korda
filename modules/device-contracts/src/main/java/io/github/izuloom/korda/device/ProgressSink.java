package io.github.izuloom.korda.device;

/**
 * Nonblocking sink for offering coalescible {@link Progress} notices during handler execution.
 *
 * <p>Implementations copy accepted notices without blocking on subscriber demand, reject wrong
 * stream identifiers, nonincreasing sequence numbers or undeclared progress, and never transmit
 * terminal evidence through this method.
 */
public interface ProgressSink {
    /**
     * Offers a progress notice for delivery to the single call subscriber.
     *
     * @param progress non-null progress notice with strictly increasing positive sequence
     * @return {@code true} if queued for immediate delivery, or {@code false} if coalesced or the
     *     sink is closed
     * @throws NullPointerException if {@code progress} is null
     * @throws IllegalArgumentException if {@code progress} violates stream, monotonicity or
     *     capability progress rules
     */
    boolean offer(Progress progress);
}
