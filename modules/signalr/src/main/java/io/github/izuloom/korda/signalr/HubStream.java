package io.github.izuloom.korda.signalr;

import java.util.concurrent.Flow;

/**
 * Handler for a server-to-client streaming SignalR hub method.
 *
 * @param <A> bound arguments type
 * @param <T> emitted stream item type
 */
public interface HubStream<A, T> {

    /**
     * Produces an ordered stream of items to transmit to the invoking client.
     *
     * @param call per-invocation context
     * @param arguments non-null decoded invocation arguments
     * @return non-null publisher emitting stream items
     */
    Flow.Publisher<T> invoke(HubCall call, A arguments);
}
