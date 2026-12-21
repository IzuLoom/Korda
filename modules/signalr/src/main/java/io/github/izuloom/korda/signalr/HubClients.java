package io.github.izuloom.korda.signalr;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Trusted server capability for sending fire-and-forget invocations and reverse RPC requests to connected clients.
 */
public interface HubClients {

    /**
     * Sends a fire-and-forget client invocation to every recipient selected by {@code audience}.
     *
     * @param audience non-null recipient selector
     * @param target non-null, non-empty client method name
     * @param arguments non-null list of non-null wire argument values
     * @return observation-only completion stage settling when local admission finishes for all selected recipients
     * @throws NullPointerException if any argument or list entry is null
     * @throws IllegalArgumentException if {@code target} is empty or contains invalid characters
     */
    CompletionStage<Void> send(HubAudience audience, String target, List<HubValue> arguments);

    /**
     * Requests a single typed result from one live client connection.
     *
     * @param <R> expected decoded result type
     * @param connectionId non-null, non-empty target connection identifier
     * @param target non-null, non-empty client method name
     * @param arguments non-null list of non-null wire argument values
     * @param result non-null codec decoding the client response value
     * @param timeout non-null deadline duration, integral 1 to 86,400,000 ms
     * @param cancellation non-null cancellation token for abandoning the waiter
     * @return observation-only completion stage yielding the decoded client result or failing with {@link HubFailure}
     * @throws NullPointerException if any argument or list entry is null
     * @throws IllegalArgumentException if {@code connectionId}, {@code target}, or {@code timeout} is invalid
     */
    <R> CompletionStage<R> invoke(
            String connectionId,
            String target,
            List<HubValue> arguments,
            HubCodec<R> result,
            Duration timeout,
            CancellationToken cancellation);
}
