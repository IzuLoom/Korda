package io.github.izuloom.korda.signalr;

/**
 * Logical SignalR hub connection handle exposed to lifecycle callbacks and hub invocations.
 */
public interface HubConnection {

    /**
     * Returns the registered endpoint path owning this logical connection.
     *
     * @return exact endpoint path
     */
    String path();

    /**
     * Returns the server-assigned logical connection identifier.
     *
     * @return non-empty logical connection identifier
     */
    String connectionId();

    /**
     * Returns the current verified identity attached to this logical connection.
     *
     * @return current caller identity
     */
    HubIdentity identity();

    /**
     * Returns the cancellation token signalled once upon terminal connection teardown.
     *
     * @return connection abort token
     */
    CancellationToken aborted();

    /**
     * Returns the client messaging handle scoped to this connection's endpoint and call context.
     *
     * @return client delivery handle
     */
    HubClients clients();

    /**
     * Returns the group management handle scoped to this connection's endpoint.
     *
     * @return group manager handle
     */
    HubGroups groups();

    /**
     * Initiates idempotent terminal closure of this logical connection.
     */
    void abort();
}
