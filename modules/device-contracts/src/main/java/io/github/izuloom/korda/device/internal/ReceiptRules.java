package io.github.izuloom.korda.device.internal;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptInbox;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Pure DEV-C01 receipt deduplication, contiguous watermark calculation, sparse gap ceiling,
 * position-query validation and sender Ack admissibility rules.
 */
public final class ReceiptRules {
    /** Maximum missing sequence positions buffered ahead of the contiguous prefix per stream. */
    public static final long MAX_SPARSE_GAP_POSITIONS = 1_024L;

    /** Maximum sparse buffered receipt bytes per stream (8 MiB). */
    public static final long MAX_SPARSE_BYTES = 8L * 1024L * 1024L;

    /** Maximum streams allowed in a single {@link ReceiptInbox#positions} or Resume message. */
    public static final int MAX_POSITION_STREAMS = 64;

    /** Receipt acknowledgment timeout in milliseconds (5 seconds). */
    public static final long RECEIPT_ACK_TIMEOUT_MS = 5_000L;

    /** Prevents instantiation of this stateless receipt rule utility. */
    private ReceiptRules() {}

    /**
     * Advances a nonnegative contiguous prefix {@code currentThrough} through any consecutive
     * present sequence numbers in {@code committedSequences}.
     *
     * @param currentThrough current durable contiguous committed sequence (0 if none)
     * @param committedSequences set of durably committed positive sequence numbers
     * @return updated contiguous committed prefix
     */
    public static long advanceContiguous(long currentThrough, Set<Long> committedSequences) {
        FieldLimits.requireNonNegativeLong(currentThrough, "currentThrough");
        Objects.requireNonNull(committedSequences, "committedSequences");
        long next = currentThrough;
        while (next < Long.MAX_VALUE && committedSequences.contains(next + 1L)) {
            next++;
        }
        return next;
    }

    /**
     * Checks whether two receipts at the same coordinate or receipt identity are exact immutable
     * duplicates.
     *
     * @param existing stored immutable receipt
     * @param incoming newly delivered receipt
     * @return {@code true} if stream, sequence, receiptId, revision, digest and payload bytes all
     *     match exactly
     */
    public static boolean isExactDuplicate(Receipt existing, Receipt incoming) {
        Objects.requireNonNull(existing, "existing");
        Objects.requireNonNull(incoming, "incoming");
        return existing.seq() == incoming.seq()
                && existing.revision() == incoming.revision()
                && existing.streamId().equals(incoming.streamId())
                && existing.receiptId().equals(incoming.receiptId())
                && existing.digest().equals(incoming.digest())
                && Arrays.equals(existing.payload(), incoming.payload());
    }

    /**
     * Checks whether admitting a sparse receipt at {@code seq} with {@code payloadBytes} respects the
     * DEV-C01 1024-position gap ceiling and 8 MiB sparse byte ceiling.
     *
     * @param contiguousThrough current durable contiguous prefix
     * @param seq incoming positive sequence number
     * @param existingSparseBytes currently buffered sparse payload bytes above {@code contiguousThrough}
     * @param payloadBytes incoming receipt payload size in bytes
     * @return {@code true} if within both sparse bounds
     */
    public static boolean withinSparseBounds(
            long contiguousThrough, long seq, long existingSparseBytes, int payloadBytes) {
        if (seq <= contiguousThrough + 1L) {
            return true;
        }
        long missingBefore = seq - contiguousThrough - 1L;
        if (missingBefore > MAX_SPARSE_GAP_POSITIONS) {
            return false;
        }
        return existingSparseBytes + payloadBytes <= MAX_SPARSE_BYTES;
    }

    /**
     * Evaluates whether a received {@link Ack} is admissible against the sender's durable confirmed
     * lower bound and durable offered upper bound.
     *
     * <p>Stale ({@code through <= confirmedThrough}) or impossibly high
     * ({@code through > highestOffered}) acknowledgments must be ignored without retiring outbox
     * rows.
     *
     * @param confirmedThrough last durably confirmed contiguous sequence on this stream
     * @param highestOffered durable highest offered sequence submitted to transport on this stream
     * @param observedThrough received acknowledgment watermark
     * @return {@code true} only if {@code confirmedThrough < observedThrough <= highestOffered}
     */
    public static boolean isAdmissibleAck(long confirmedThrough, long highestOffered, long observedThrough) {
        return observedThrough > confirmedThrough && observedThrough <= highestOffered;
    }

    /**
     * Validates the requested stream list passed to {@link ReceiptInbox#positions}: non-null, no
     * null elements, at most 64 entries and distinct stream IDs.
     *
     * @param requested requested stream position hints
     * @throws NullPointerException if {@code requested} or any element is null
     * @throws IllegalArgumentException if {@code requested} exceeds 64 entries or duplicates a
     *     stream ID
     */
    public static void validateRequestedPositions(List<Ack> requested) {
        Objects.requireNonNull(requested, "requested");
        if (requested.size() > MAX_POSITION_STREAMS) {
            throw new IllegalArgumentException("Requested positions cannot exceed 64 streams");
        }
        Set<String> seen = new HashSet<>(requested.size());
        for (Ack ack : requested) {
            Objects.requireNonNull(ack, "requested element");
            if (!seen.add(ack.streamId())) {
                throw new IllegalArgumentException("Duplicate streamId in requested positions");
            }
        }
    }
}
