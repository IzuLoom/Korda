package io.github.izuloom.korda.signalr.internal.runtime.session;

/**
 * Five-stage logical lifecycle state machine of a {@link HubSession} defined by SR-RUN.
 */
public enum SessionLifecycleState {

    /** Awaiting completion of the initial UTF-8 JSON Hub handshake request and response handoff. */
    HANDSHAKING,

    /** Handshake accepted and routes published; executing {@code HubLifecycle.connected} before method dispatch. */
    CONNECTING,

    /** Connection initialized and dispatching inbound invocations, streams, reverse calls, and controls. */
    ACTIVE,

    /** Terminal retirement claimed; routes unpublished, cancellation and final transport handoff in progress. */
    CLOSING,

    /** All transport handoffs, timers, slots, subscriptions, and lifecycle callbacks have completed. */
    CLOSED
}
