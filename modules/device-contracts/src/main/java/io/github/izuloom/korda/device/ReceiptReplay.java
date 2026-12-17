package io.github.izuloom.korda.device;

import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Connector-host SPI owning durable outbound receipt positions, offered sequence watermarks and
 * authorized snapshot reconciliation.
 *
 * <p>A host without receipt capability returns an empty pending list, rejects
 * {@link #prepare(Lease, Receipt)} with {@code UNSUPPORTED}, and accepts only an empty non-refresh
 * reconciliation observation.
 */
public interface ReceiptReplay {
    /**
     * Returns an immutable sorted list of active stream IDs and last confirmed contiguous positions
     * for {@code instance} after any host-side snapshot refresh required to fit the frame budget.
     *
     * @param instance connector endpoint incarnation
     * @return stage resolving to an immutable sorted list of {@link Ack} positions
     */
    CompletionStage<List<Ack>> pending(Endpoint instance);

    /**
     * Verifies the immutable pending sender row before transport transmission and durably records
     * the highest offered sequence upper bound on that stream.
     *
     * @param delivery active connection lease for the send attempt
     * @param receipt immutable receipt being offered
     * @return stage resolving to the durable highest offered sequence number on that stream
     */
    CompletionStage<Long> prepare(Lease delivery, Receipt receipt);

    /**
     * Validates observed remote contiguous prefixes against local durable evidence and refreshes via
     * the authorized host path when {@code refreshRequired} is {@code true}.
     *
     * @param delivery active connection lease
     * @param observed observed remote stream positions
     * @param refreshRequired whether an out-of-band authorized host snapshot refresh is required
     * @return stage completing with {@code null} once reconciled, or failing with
     *     {@link DeviceException} (such as {@code RESYNC_REQUIRED})
     */
    CompletionStage<Void> reconcile(Lease delivery, List<Ack> observed, boolean refreshRequired);
}
