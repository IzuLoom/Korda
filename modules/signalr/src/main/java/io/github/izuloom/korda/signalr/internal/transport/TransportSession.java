package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.HubIdentity;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletionStage;

/**
 * Transport-facing handle to a single logical hub session created upon initial transport activation.
 */
public interface TransportSession {

    /**
     * Delivers ordered inbound wire bytes observed on the specified physical epoch.
     *
     * @param epoch physical transport epoch owning these bytes
     * @param bytes immutable read-only buffer containing inbound wire octets
     */
    void receive(long epoch, ByteBuffer bytes);

    /**
     * Publishes a validated replacement caller identity to the session on the specified epoch.
     *
     * @param epoch current physical transport epoch
     * @param identity validated immutable replacement identity
     * @return completion stage settling once the session has serialized and applied the identity update
     */
    CompletionStage<Void> refresh(long epoch, HubIdentity identity);

    /**
     * Notifies the session that an eligible stateful WebSocket epoch detached unexpectedly while awaiting replacement.
     *
     * @param epoch detached physical transport epoch
     */
    void detach(long epoch);

    /**
     * Reattaches the logical session to a replacement physical WebSocket epoch and fresh outbound writer.
     *
     * @param newEpoch newly installed monotonic physical epoch
     * @param writer fresh outbound writer for the replacement socket
     * @return completion stage settling when replay setup finishes or fails terminally
     */
    CompletionStage<Void> resume(long newEpoch, TransportOutput writer);

    /**
     * Terminally ends the logical session due to the specified transport cause.
     *
     * @param cause non-null terminal transport cause
     * @return completion stage settling once the session finishes its terminal disconnect sequence
     */
    CompletionStage<Void> end(TransportEndCause cause);
}
