package io.github.izuloom.korda.device;

import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Authoritative host SPI durably persisting inbound receipts and reporting contiguous committed
 * stream positions.
 *
 * <p>Implementations recheck sender and stream authorization against the actual presenting
 * {@link Lease}, deduplicate exact bytes, quarantine conflicting duplicates with
 * {@code IDEMPOTENCY_CONFLICT}, and never create receipts from cursor queries.
 */
public interface ReceiptInbox {
    /**
     * Authorizes and durably persists an inbound {@link Receipt} together with its unique stream
     * and receipt indexes, returning the committed contiguous prefix {@link Ack}.
     *
     * @param sender authenticated sender principal
     * @param delivery active lease of the presenting connection
     * @param receipt immutable receipt carrying verified SHA-256 payload digest
     * @return stage resolving to the durable contiguous {@link Ack} or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Ack> accept(Principal sender, Lease delivery, Receipt receipt);

    /**
     * Reads current authorized contiguous committed prefixes for 0..64 requested streams in
     * ascending stream-ID order, including {@code through = 0} for authorized empty streams.
     *
     * @param sender authenticated sender principal
     * @param delivery active lease of the presenting connection
     * @param requested 0..64 requested stream position hints
     * @return stage resolving to an immutable sorted list of authoritative {@link Ack} positions
     */
    CompletionStage<List<Ack>> positions(Principal sender, Lease delivery, List<Ack> requested);
}
