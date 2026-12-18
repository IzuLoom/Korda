package io.github.izuloom.korda.device.jdk;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.DeviceClient;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.TransferOffer;
import java.util.concurrent.CompletionStage;

/**
 * Logical DEV-C01 device connection surviving authenticated reconnects under a single
 * {@link DeviceConnector}.
 *
 * <p>Only {@link Status#ONLINE} admits inherited {@link DeviceClient#call} requests, durable
 * receipt deliveries via {@link #sendReceipt(Receipt)}, and transfer metadata negotiations via
 * {@link #offer(TransferOffer)}. {@link Status#OFFLINE} and {@link Status#SUSPECT} fail new
 * calls without dispatch, and {@link Status#DRAINING} or {@link Status#CLOSED} reject new work.
 * Connection shutdown is owned exclusively by {@link DeviceConnector}.
 */
public interface Connection extends DeviceClient {

    /**
     * Ordered lifecycle states of a DEV-C01 connector session.
     */
    public enum Status {
        /** Disconnected and not currently attempting a transport handshake. */
        OFFLINE,
        /** Opening a WSS connection to the configured profile URI. */
        CONNECTING,
        /** Authenticating handshake credentials with the gateway authority. */
        AUTHENTICATING,
        /** Registering capabilities and completing durable stream recovery. */
        REGISTERING,
        /** Authenticated, registered, recovered and admitting logical traffic. */
        ONLINE,
        /** Missed business heartbeat renewal window; new admissions are suspended. */
        SUSPECT,
        /** Admissions sealed while draining in-flight work prior to shutdown. */
        DRAINING,
        /** Permanently closed; restart requires constructing a fresh connector. */
        CLOSED
    }

    /**
     * Returns the last installed positive lease epoch, or {@code 0} before initial registration.
     *
     * <p>The returned fence is an observation only and never constitutes an authorization grant.
     *
     * @return last installed lease epoch, nonnegative
     */
    long leaseEpoch();

    /**
     * Returns the instantaneous DEV-C01 connection lifecycle state.
     *
     * @return current connection status
     */
    Status status();

    /**
     * Transmits an existing immutable outbox receipt under current delivery authorization and
     * awaits a verified same-stream contiguous acknowledgment.
     *
     * <p>Only one receipt wait per stream is admitted at a time; a concurrent call on the same
     * stream fails with {@code BUSY}. A lower verified position leaves the outbox row pending, an
     * impossible high position is rejected with {@code PROTOCOL}, and a missing reply after five
     * seconds completes exceptionally with {@code UNKNOWN} without automatic resend.
     *
     * @param receipt immutable durable outbox receipt to transmit
     * @return stage resolving to the verified same-stream {@link Ack}
     * @throws NullPointerException if {@code receipt} is null
     */
    CompletionStage<Ack> sendReceipt(Receipt receipt);

    /**
     * Sends a single connector-initiated {@code TransferOffer} metadata control message, validates
     * every echoed field in {@code TransferReady}, and returns the approved part size in bytes.
     *
     * <p>This operation never starts an HTTPS data transfer or retries after a lost reply.
     *
     * @param offer immutable transfer metadata offer bound to a host-issued grant
     * @return stage resolving to the approved positive part size in bytes
     * @throws NullPointerException if {@code offer} is null
     */
    CompletionStage<Long> offer(TransferOffer offer);
}
