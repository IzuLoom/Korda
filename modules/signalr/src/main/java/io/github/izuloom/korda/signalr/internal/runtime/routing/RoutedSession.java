package io.github.izuloom.korda.signalr.internal.runtime.routing;

import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Routing-level view of a registered logical hub session indexed by {@link HubDirectory}.
 * Implementations must execute every delivery and reverse-invocation method outside any directory lock.
 */
public interface RoutedSession {

    /**
     * Returns the immutable logical connection identifier assigned to this session.
     *
     * @return non-empty logical connection identifier
     */
    String connectionId();

    /**
     * Returns the immutable routing user identifier captured for an authenticated session,
     * or empty for anonymous sessions and authenticated sessions without a user routing key.
     *
     * @return fixed optional routing user identifier
     */
    Optional<String> routingUserId();

    /**
     * Returns the negotiated Hub wire protocol for this session.
     *
     * @return active Hub protocol
     */
    HubProtocol protocol();

    /**
     * Enqueues a pre-encoded immutable outbound Hub invocation frame onto this session's independent
     * outbound queue and replay ledger, charging this session's own byte and frame budgets.
     *
     * @param payload immutable framed invocation payload matching {@link #protocol()}
     * @return completion stage settling once accepted by transport or bounded detached replay, or failing with
     *     {@link io.github.izuloom.korda.signalr.HubFailure}
     */
    CompletionStage<Void> enqueueBroadcast(FramedPayload payload);

    /**
     * Admits and executes a single-client reverse invocation targeting this session.
     * The implementation must invoke {@link ReverseCallParkToken#onAdmitted()} or
     * {@link ReverseCallParkToken#onRejected()} outside all session locks.
     *
     * @param <R> expected decoded result type
     * @param target non-empty client target name preserving exact spelling
     * @param arguments immutable snapshot of outbound arguments
     * @param resultCodec codec decoding the peer's completion result value
     * @param timeoutMillis integral millisecond deadline in {@code [1, 86_400_000]}
     * @param cancellation caller-supplied cooperative cancellation token
     * @param parkToken caller park reservation token to commit on admission or unwind on rejection
     * @return observation-only completion stage settling with the decoded client result or failing with
     *     {@link io.github.izuloom.korda.signalr.HubFailure}
     */
    <R> CompletionStage<R> invokeClientResult(
            String target,
            List<HubValue> arguments,
            HubCodec<R> resultCodec,
            long timeoutMillis,
            CancellationToken cancellation,
            ReverseCallParkToken parkToken);
}
