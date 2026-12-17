package io.github.izuloom.korda.harness.usage;

import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Trusted durable storage service provider interface (SPI) backing a {@link UsageLedger}.
 *
 * <p>Implementations enforce per-partition exclusive sequence CAS, duplicate-before-CAS detection
 * on {@code (partition, sourceId)}, ordered page reads in {@code (after, through]}, monotonic
 * contiguous acknowledgment CAS, and local durability flushing. The host retains ownership of
 * underlying storage connections.</p>
 */
public interface UsageStore {
    /**
     * Reads the current head watermarks and durability metadata for {@code partition}.
     *
     * @param partition non-blank opaque partition identifier
     * @return stage completing with the current {@link StoreHead}
     */
    CompletionStage<StoreHead> head(String partition);

    /**
     * Atomically appends {@code entry} at {@code expectedSeq + 1}, checking duplicate
     * {@code sourceId} before sequence compare-and-set.
     *
     * @param partition non-blank opaque partition identifier
     * @param expectedSeq expected current committed watermark
     * @param entry immutable entry with {@code seq == expectedSeq + 1}
     * @return stage completing with the {@link StoreCommit} (original commit with {@code duplicate=true}
     *     on identical replay), or failing with {@code STORE_CONFLICT}, {@code OBSERVATION_CONFLICT},
     *     {@code REVISION_CONFLICT}, or {@code STORE_UNAVAILABLE}
     */
    CompletionStage<StoreCommit> append(String partition, long expectedSeq, StoreEntry entry);

    /**
     * Reads committed entries in strictly increasing sequence order within {@code (after, through]}.
     *
     * @param partition non-blank opaque partition identifier
     * @param after exclusive lower sequence bound ({@code >= 0})
     * @param through inclusive upper sequence bound ({@code after <= through <= committed})
     * @param limit maximum number of rows to return ({@code 1..200})
     * @return stage completing with the ordered list of entries, or failing with {@code STORE_GAP}
     *     if any required sequence is missing
     */
    CompletionStage<List<StoreEntry>> read(String partition, long after, long through, int limit);

    /**
     * Atomically advances the partition's contiguous acknowledged watermark from {@code expectedAck}
     * to {@code through}.
     *
     * @param partition non-blank opaque partition identifier
     * @param expectedAck expected current acknowledged watermark
     * @param through target acknowledged watermark ({@code expectedAck <= through <= committed})
     * @return stage completing with the new acknowledged watermark
     */
    CompletionStage<Long> acknowledge(String partition, long expectedAck, long through);

    /**
     * Waits until all local writes through {@code through} are durable, independent of subscriber demand.
     *
     * @param partition non-blank opaque partition identifier
     * @param through committed sequence watermark to flush
     * @return stage completing when local durability is confirmed
     */
    CompletionStage<Void> flush(String partition, long through);
}
