package io.github.izuloom.korda.signalr;

import java.util.concurrent.CompletionStage;

/**
 * Asynchronous handler for a unary SignalR hub method or void hub action.
 *
 * @param <A> bound arguments type
 * @param <R> result type, or {@link Void} for an action
 */
public interface HubMethod<A, R> {

    /**
     * Executes this hub method asynchronously with bound arguments.
     *
     * @param call per-invocation context
     * @param arguments non-null decoded invocation arguments
     * @return non-null completion stage yielding the method result or void completion
     */
    CompletionStage<R> invoke(HubCall call, A arguments);
}
