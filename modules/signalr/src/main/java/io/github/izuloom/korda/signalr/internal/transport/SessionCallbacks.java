package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.spi.Format;
import java.util.concurrent.CompletionStage;

/**
 * Callbacks invoked by a {@link TransportSession} back into {@link TransportEngine} for handshake acceptance,
 * intake flow control, and terminal teardown coordination.
 */
public interface SessionCallbacks {

    /**
     * Notifies the transport layer that the hub handshake succeeded on the specified physical epoch.
     *
     * @param epoch physical connection epoch on which the handshake succeeded
     * @param protocolName negotiated hub protocol name
     * @param protocolVersion negotiated hub protocol version
     * @param transferFormat active wire transfer format selected by the protocol
     * @param statefulReconnectActive {@code true} if stateful reconnect is active for this session
     */
    void onHandshakeAccepted(
            long epoch,
            String protocolName,
            int protocolVersion,
            Format transferFormat,
            boolean statefulReconnectActive);

    /**
     * Requests pausing or resuming transport inbound reading for the specified physical epoch.
     *
     * @param epoch physical connection epoch to throttle or unthrottle
     * @param paused {@code true} to suspend inbound intake, {@code false} to resume
     */
    void onIntakePaused(long epoch, boolean paused);

    /**
     * Initiates transport-side terminal handoff and returns a stage completing when final transport output or drain
     * publication finishes.
     *
     * @param handoff non-null terminal close directive
     * @return completion stage settling once the transport handoff is finalized
     */
    CompletionStage<Void> onSessionClosing(TerminalHandoff handoff);

    /**
     * Notifies the transport layer that the logical hub session has completed all lifecycle teardown.
     */
    void onSessionClosed();
}
