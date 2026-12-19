package io.github.izuloom.korda.signalr;

import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Application lifecycle callbacks invoked on logical SignalR connection establishment and final teardown.
 */
public interface HubLifecycle {

    /**
     * Invoked once after a successful handshake before application invocations are dispatched on {@code connection}.
     *
     * @param connection logical hub connection handle
     * @return non-null completion stage completing when initialization finishes
     */
    CompletionStage<Void> connected(HubConnection connection);

    /**
     * Invoked once during terminal teardown of a logical connection whose {@link #connected(HubConnection)} callback
     * was entered.
     *
     * @param connection logical hub connection handle
     * @param reason empty for orderly closure, or the first sanitized terminal failure
     * @return non-null completion stage completing when application cleanup finishes
     */
    CompletionStage<Void> disconnected(HubConnection connection, Optional<HubFailure> reason);
}
