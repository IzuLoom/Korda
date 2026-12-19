package io.github.izuloom.korda.signalr;

import java.util.Map;
import java.util.Optional;

/**
 * Per-invocation context snapshot passed to authorization checks and hub handlers.
 */
public interface HubCall {

    /**
     * Returns the logical connection receiving this invocation.
     *
     * @return logical hub connection
     */
    HubConnection connection();

    /**
     * Returns the identity snapshot captured when this invocation was authorized.
     *
     * @return authorized caller identity snapshot
     */
    HubIdentity identity();

    /**
     * Returns the client-supplied invocation identifier, or empty for a fire-and-forget notification.
     *
     * @return optional invocation identifier
     */
    Optional<String> invocationId();

    /**
     * Returns an immutable view of untrusted wire invocation headers.
     *
     * @return immutable invocation headers map
     */
    Map<String, String> headers();

    /**
     * Returns the cooperative cancellation token for this invocation.
     *
     * @return invocation cancellation token
     */
    CancellationToken cancellation();
}
