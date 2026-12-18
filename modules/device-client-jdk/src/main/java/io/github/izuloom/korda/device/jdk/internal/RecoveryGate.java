package io.github.izuloom.korda.device.jdk.internal;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptReplay;
import io.github.izuloom.korda.device.TransferOffer;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Recovery, durable receipt delivery and transfer metadata negotiation gate for
 * {@code device-client-jdk} (DEV-R04, DEV-R05, DEV-R06).
 *
 * <p>Blocks call admission until post-registration {@code Resume}/{@code Snapshot} reconciliation
 * succeeds, enforces at most one in-flight receipt wait per stream with durable offered upper
 * bounds preserved across reconnects, rejects impossible or stale acknowledgments without retiring
 * outbox rows, and verifies every echoed field on {@code TransferReady}.
 */
public final class RecoveryGate {

    /** Timeout in milliseconds for Resume/Snapshot and Receipt/Ack waits. */
    public static final long CONTROL_WAIT_TIMEOUT_MS = 5_000L;

    /** Maximum local deadline cap in milliseconds for TransferOffer waits. */
    public static final long MAX_OFFER_TIMEOUT_MS = 60_000L;

    private final ReceiptReplay replay;
    private final ScheduledExecutorService timers;
    private final Clock clock;
    private final Object stateLock = new Object();
    private final Map<String, Long> highestOfferedByStream = new HashMap<>();
    private final Map<String, Long> highestSubmittedByStream = new HashMap<>();
    private final ConcurrentHashMap<String, PendingReceipt> pendingReceipts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Waiters.Key, PendingOffer> pendingOffers = new ConcurrentHashMap<>();

    private volatile boolean recovered;
    private PendingResume activeResume;

    /**
     * Creates a recovery and control gate backed by the host {@link ReceiptReplay} outbox.
     *
     * @param replay host receipt replay store
     * @param timers borrowed scheduler for 5-second control timeouts
     * @param clock host UTC clock
     */
    public RecoveryGate(ReceiptReplay replay, ScheduledExecutorService timers, Clock clock) {
        this.replay = Objects.requireNonNull(replay, "replay");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Queries {@link ReceiptReplay#pending(Endpoint)} prior to sending {@code Register}, validates
     * the 64-stream cap and distinct lexical sorting, and verifies that a {@code Resume} frame
     * carrying those positions fits within {@code maxBytes}.
     *
     * @param instance endpoint incarnation preparing to register
     * @param maxBytes profile envelope byte ceiling
     * @return stage resolving to the validated sorted stream position list
     */
    public CompletionStage<List<Ack>> loadPendingForRegister(Endpoint instance, int maxBytes) {
        Objects.requireNonNull(instance, "instance");
        CompletionStage<List<Ack>> pendingStage;
        try {
            pendingStage = replay.pending(instance);
        } catch (Throwable ex) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("RESYNC_REQUIRED", "Unable to query pending receipts", false, 0L, "local")));
        }
        if (pendingStage == null) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("RESYNC_REQUIRED", "ReceiptReplay returned null pending stage", false, 0L, "local")));
        }
        return pendingStage.handle((list, err) -> {
            if (err != null || list == null) {
                throw new DeviceException(
                        new Problem("RESYNC_REQUIRED", "Failed to read pending receipts", false, 0L, "local"));
            }
            if (list.size() > EnvelopeCodec.MAX_RESUME_STREAMS) {
                throw new DeviceException(
                        new Problem("RESYNC_REQUIRED", "Pending streams exceed 64; host repair required", false, 0L, "local"));
            }
            List<Ack> sorted = new ArrayList<>(list.size());
            for (Ack ack : list) {
                if (ack == null) {
                    throw new DeviceException(
                            new Problem("RESYNC_REQUIRED", "Null entry in pending receipts", false, 0L, "local"));
                }
                sorted.add(ack);
            }
            sorted.sort(Comparator.comparing(Ack::streamId));
            for (int i = 1; i < sorted.size(); i++) {
                if (sorted.get(i - 1).streamId().equals(sorted.get(i).streamId())) {
                    throw new DeviceException(
                            new Problem("RESYNC_REQUIRED", "Duplicate stream in pending receipts", false, 0L, "local"));
                }
            }
            if (!sorted.isEmpty()) {
                byte[] sampleResume = EnvelopeCodec.encodeResume(new EnvelopeCodec.ResumeFrame(
                        EnvelopeCodec.WIRE_VERSION,
                        "00000000000000000000000000000000",
                        1L,
                        sorted,
                        1L));
                if (sampleResume.length > maxBytes) {
                    throw new DeviceException(
                            new Problem("RESYNC_REQUIRED", "Resume frame exceeds negotiated maxBytes", false, 0L, "local"));
                }
            }
            return List.copyOf(sorted);
        });
    }

    /**
     * Returns whether recovery for the current session has completed and admission may proceed.
     *
     * @return {@code true} if recovered
     */
    public boolean isRecovered() {
        return recovered;
    }

    /**
     * Marks recovery as incomplete when entering a new transport attempt or disconnect.
     */
    public void resetForReconnect() {
        PendingResume prevResume;
        synchronized (stateLock) {
            recovered = false;
            prevResume = activeResume;
            activeResume = null;
        }
        if (prevResume != null) {
            prevResume.fail(new DeviceException(
                    new Problem("OFFLINE", "Transport disconnected during recovery", true, 1_000L, "local")));
        }
        for (Map.Entry<String, PendingReceipt> entry : new ArrayList<>(pendingReceipts.entrySet())) {
            if (pendingReceipts.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().fail(new DeviceException(
                        new Problem("UNKNOWN", "Transport lost before receipt Ack", false, 0L, "local")));
            }
        }
        for (Map.Entry<Waiters.Key, PendingOffer> entry : new ArrayList<>(pendingOffers.entrySet())) {
            if (pendingOffers.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().fail(new DeviceException(
                        new Problem("UNKNOWN", "Transport lost before TransferReady", false, 0L, "local")));
            }
        }
    }

    /**
     * Executes the post-{@code Registered} {@code Resume}/{@code Snapshot} recovery exchange if
     * {@code pendingStreams} is non-empty, or immediately marks the gate recovered if empty.
     *
     * @param lease current extended lease (required if {@code pendingStreams} is non-empty)
     * @param connectionId installed connection ID
     * @param epoch installed lease epoch
     * @param revision accepted manifest revision
     * @param pendingStreams sorted pending stream positions from {@link #loadPendingForRegister}
     * @param negotiatedMaxBytes negotiated envelope limit
     * @param writer active frame writer
     * @return stage completing once recovery succeeds
     */
    public CompletionStage<Void> reconcileAfterRegistered(
            Lease lease,
            String connectionId,
            long epoch,
            long revision,
            List<Ack> pendingStreams,
            int negotiatedMaxBytes,
            SerialWriter writer) {
        if (pendingStreams.isEmpty()) {
            synchronized (stateLock) {
                recovered = true;
            }
            return CompletableFuture.completedFuture(null);
        }
        if (lease == null) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("RESYNC_REQUIRED", "Extended Registered lease required for receipt recovery", false, 0L, "local")));
        }
        byte[] resumeBytes = EnvelopeCodec.encodeResume(new EnvelopeCodec.ResumeFrame(
                EnvelopeCodec.WIRE_VERSION, connectionId, epoch, pendingStreams, revision));
        if (resumeBytes.length > negotiatedMaxBytes) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("RESYNC_REQUIRED", "Resume frame exceeds negotiated maxBytes", false, 0L, "local")));
        }
        PendingResume pending = new PendingResume(lease, connectionId, epoch, revision, pendingStreams);
        synchronized (stateLock) {
            recovered = false;
            activeResume = pending;
        }
        ScheduledFuture<?> timeout = timers.schedule(
                () -> onResumeTimeout(pending), CONTROL_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        pending.timeout = timeout;
        CompletionStage<Void> writeStage = writer.enqueueControl(resumeBytes);
        if (writeStage == null) {
            clearActiveResume(pending);
            pending.fail(new DeviceException(
                    new Problem("BUSY", "Control queue full during recovery", true, 1_000L, "local")));
            return pending.done;
        }
        writeStage.whenComplete((ignored, err) -> {
            if (err != null) {
                clearActiveResume(pending);
                pending.fail(new DeviceException(
                        new Problem("OFFLINE", "Failed to write Resume frame", true, 1_000L, "local")));
            }
        });
        return pending.done;
    }

    /**
     * Validates an inbound {@code Snapshot} frame against the active {@code Resume} request and
     * delegates reconciliation to {@link ReceiptReplay#reconcile}.
     *
     * @param frame decoded snapshot frame
     */
    public void onSnapshot(EnvelopeCodec.SnapshotFrame frame) {
        PendingResume pending;
        synchronized (stateLock) {
            pending = activeResume;
        }
        if (pending == null) {
            return;
        }
        if (!pending.connectionId.equals(frame.connectionId())
                || pending.epoch != frame.epoch()
                || pending.revision != frame.revision()) {
            clearActiveResume(pending);
            pending.fail(new DeviceException(
                    new Problem("RESYNC_REQUIRED", "Snapshot metadata mismatch", false, 0L, "local")));
            return;
        }
        if (frame.refreshRequired()) {
            if (!frame.streams().isEmpty()) {
                clearActiveResume(pending);
                pending.fail(new DeviceException(
                        new Problem("RESYNC_REQUIRED", "Snapshot refreshRequired must carry empty streams", false, 0L, "local")));
                return;
            }
        } else {
            if (frame.streams().size() != pending.requested.size()) {
                clearActiveResume(pending);
                pending.fail(new DeviceException(
                        new Problem("RESYNC_REQUIRED", "Snapshot stream count mismatch", false, 0L, "local")));
                return;
            }
            for (int i = 0; i < frame.streams().size(); i++) {
                Ack req = pending.requested.get(i);
                Ack srv = frame.streams().get(i);
                if (!req.streamId().equals(srv.streamId())) {
                    clearActiveResume(pending);
                    pending.fail(new DeviceException(
                            new Problem("RESYNC_REQUIRED", "Snapshot stream order or membership mismatch", false, 0L, "local")));
                    return;
                }
                if (srv.through() < req.through()) {
                    clearActiveResume(pending);
                    pending.fail(new DeviceException(
                            new Problem("RESYNC_REQUIRED", "Snapshot watermark regressed below local lower bound", false, 0L, "local")));
                    return;
                }
                long upperBound;
                synchronized (stateLock) {
                    upperBound = highestOfferedByStream.getOrDefault(req.streamId(), Long.MAX_VALUE);
                }
                if (srv.through() > upperBound) {
                    clearActiveResume(pending);
                    pending.fail(new DeviceException(
                            new Problem("RESYNC_REQUIRED", "Snapshot watermark exceeds durable offered upper bound", false, 0L, "local")));
                    return;
                }
            }
        }
        clearActiveResume(pending);
        CompletionStage<Void> reconcileStage;
        try {
            reconcileStage = replay.reconcile(pending.lease, frame.streams(), frame.refreshRequired());
        } catch (Throwable ex) {
            pending.fail(toResyncException(ex));
            return;
        }
        if (reconcileStage == null) {
            pending.fail(new DeviceException(
                    new Problem("RESYNC_REQUIRED", "ReceiptReplay reconcile returned null", false, 0L, "local")));
            return;
        }
        reconcileStage.whenComplete((ignored, err) -> {
            if (err != null) {
                pending.fail(toResyncException(err));
            } else {
                synchronized (stateLock) {
                    recovered = true;
                }
                pending.done.complete(null);
            }
        });
    }

    /**
     * Prepares and transmits an immutable outbox {@link Receipt}, enforcing one outstanding wait
     * per stream, durable offered upper-bound tracking, and a 5-second timeout.
     *
     * @param receipt immutable outbox receipt
     * @param lease active extended lease
     * @param negotiatedMaxBytes negotiated envelope limit
     * @param writer active frame writer
     * @return stage resolving to the verified same-stream {@link Ack}
     */
    public CompletionStage<Ack> sendReceipt(
            Receipt receipt, Lease lease, int negotiatedMaxBytes, SerialWriter writer) {
        Objects.requireNonNull(receipt, "receipt");
        if (!recovered || lease == null) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("OFFLINE", "Connection is not recovered for receipt delivery", true, 1_000L, "local")));
        }
        byte[] frameBytes = EnvelopeCodec.encodeReceipt(new EnvelopeCodec.ReceiptFrame(
                EnvelopeCodec.WIRE_VERSION, lease.connectionId(), lease.epoch(), receipt));
        if (frameBytes.length > negotiatedMaxBytes) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("INVALID_ARGUMENT", "Receipt exceeds negotiated envelope size", false, 0L, "local")));
        }
        PendingReceipt pending = new PendingReceipt(lease.connectionId(), lease.epoch(), receipt.streamId(), receipt.seq());
        if (pendingReceipts.putIfAbsent(receipt.streamId(), pending) != null) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("BUSY", "Receipt already in flight for stream", true, 1_000L, "local")));
        }
        CompletionStage<Long> prepareStage;
        try {
            prepareStage = replay.prepare(lease, receipt);
        } catch (Throwable ex) {
            pendingReceipts.remove(receipt.streamId(), pending);
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("INTERNAL", "ReceiptReplay prepare failed", false, 0L, "local")));
        }
        if (prepareStage == null) {
            pendingReceipts.remove(receipt.streamId(), pending);
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("INTERNAL", "ReceiptReplay prepare returned null", false, 0L, "local")));
        }
        prepareStage.whenComplete((offeredBound, err) -> {
            if (err != null || offeredBound == null || offeredBound < receipt.seq()) {
                if (pendingReceipts.remove(receipt.streamId(), pending)) {
                    pending.fail(err instanceof DeviceException de
                            ? de
                            : new DeviceException(new Problem("INTERNAL", "Invalid prepared receipt upper bound", false, 0L, "local")));
                }
                return;
            }
            long cap;
            synchronized (stateLock) {
                long prevOffered = highestOfferedByStream.getOrDefault(receipt.streamId(), 0L);
                long newOffered = Math.max(prevOffered, offeredBound);
                highestOfferedByStream.put(receipt.streamId(), newOffered);
                long prevSubmitted = highestSubmittedByStream.getOrDefault(receipt.streamId(), 0L);
                long newSubmitted = Math.max(prevSubmitted, receipt.seq());
                highestSubmittedByStream.put(receipt.streamId(), newSubmitted);
                cap = Math.min(newOffered, newSubmitted);
            }
            pending.maxAdmissibleThrough = cap;
            ScheduledFuture<?> timeout = timers.schedule(
                    () -> onReceiptTimeout(pending), CONTROL_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            pending.timeout = timeout;
            CompletionStage<Void> writeStage = writer.enqueueOrdinary(frameBytes);
            if (writeStage == null) {
                if (pendingReceipts.remove(receipt.streamId(), pending)) {
                    pending.fail(new DeviceException(
                            new Problem("BUSY", "Writer ordinary capacity saturated", true, 1_000L, "local")));
                }
                return;
            }
            writeStage.whenComplete((ignored, wErr) -> {
                if (wErr != null && pendingReceipts.remove(receipt.streamId(), pending)) {
                    pending.fail(new DeviceException(
                            new Problem("UNKNOWN", "Receipt send aborted before Ack", false, 0L, "local")));
                }
            });
        });
        return pending.done.minimalCompletionStage();
    }

    /**
     * Handles an inbound {@code Ack} frame, ignoring unsolicited or stale-epoch Acks and
     * rejecting impossible high watermarks exceeding the durable offered/submitted bound.
     *
     * @param frame decoded ack frame
     * @param activeConnectionId current connection ID
     * @param activeEpoch current lease epoch
     */
    public void onAck(EnvelopeCodec.AckFrame frame, String activeConnectionId, long activeEpoch) {
        if (!Objects.equals(activeConnectionId, frame.connectionId()) || activeEpoch != frame.epoch()) {
            return;
        }
        String streamId = frame.ack().streamId();
        PendingReceipt pending = pendingReceipts.get(streamId);
        if (pending == null) {
            return;
        }
        if (!pending.connectionId.equals(frame.connectionId()) || pending.epoch != frame.epoch()) {
            return;
        }
        if (pendingReceipts.remove(streamId, pending)) {
            if (frame.ack().through() > pending.maxAdmissibleThrough) {
                pending.fail(new DeviceException(
                        new Problem("PROTOCOL", "Acknowledged position exceeds offered bound", false, 0L, "local")));
                return;
            }
            pending.complete(frame.ack());
        }
    }

    /**
     * Transmits one connector-initiated {@code TransferOffer} metadata request and awaits an
     * exact-field echoed {@code TransferReady}.
     *
     * @param offer immutable transfer offer
     * @param lease active extended lease
     * @param negotiatedMaxBytes negotiated envelope limit
     * @param writer active frame writer
     * @return stage resolving to the approved positive {@code partBytes}
     */
    public CompletionStage<Long> sendOffer(
            TransferOffer offer, Lease lease, int negotiatedMaxBytes, SerialWriter writer) {
        Objects.requireNonNull(offer, "offer");
        if (!recovered || lease == null) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("OFFLINE", "Connection is not recovered for transfer offer", true, 1_000L, "local")));
        }
        long now = clock.millis();
        long remaining = offer.expiresMs() - now;
        if (remaining <= 0L) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("DEADLINE_EXCEEDED", "Transfer offer already expired", false, 0L, "local")));
        }
        long waitMs = Math.min(remaining, MAX_OFFER_TIMEOUT_MS);
        byte[] frameBytes = EnvelopeCodec.encodeTransferOffer(new EnvelopeCodec.TransferOfferFrame(
                EnvelopeCodec.WIRE_VERSION, lease.connectionId(), lease.epoch(), "up", offer));
        if (frameBytes.length > negotiatedMaxBytes) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("INVALID_ARGUMENT", "TransferOffer exceeds negotiated envelope", false, 0L, "local")));
        }
        Waiters.Key key = new Waiters.Key(lease.connectionId(), lease.epoch(), "up", offer.requestId());
        PendingOffer pending = new PendingOffer(offer);
        if (pendingOffers.putIfAbsent(key, pending) != null) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("INVALID_ARGUMENT", "Duplicate transfer offer requestId", false, 0L, "local")));
        }
        ScheduledFuture<?> timeout = timers.schedule(
                () -> onOfferTimeout(key, pending), waitMs, TimeUnit.MILLISECONDS);
        pending.timeout = timeout;
        CompletionStage<Void> writeStage = writer.enqueueOrdinary(frameBytes);
        if (writeStage == null) {
            if (pendingOffers.remove(key, pending)) {
                pending.fail(new DeviceException(
                        new Problem("BUSY", "Writer ordinary capacity saturated", true, 1_000L, "local")));
            }
            return pending.done.minimalCompletionStage();
        }
        writeStage.whenComplete((ignored, err) -> {
            if (err != null && pendingOffers.remove(key, pending)) {
                pending.fail(new DeviceException(
                        new Problem("UNKNOWN", "TransferOffer send failed", false, 0L, "local")));
            }
        });
        return pending.done.minimalCompletionStage();
    }

    /**
     * Validates an inbound {@code TransferReady} frame against the exact original
     * {@link TransferOffer}, failing on any altered echoed field or non-positive part size.
     *
     * @param frame decoded transfer ready frame
     * @param activeConnectionId current connection ID
     * @param activeEpoch current lease epoch
     */
    public void onTransferReady(
            EnvelopeCodec.TransferReadyFrame frame, String activeConnectionId, long activeEpoch) {
        if (!Objects.equals(activeConnectionId, frame.connectionId()) || activeEpoch != frame.epoch()) {
            return;
        }
        Waiters.Key key = new Waiters.Key(
                frame.connectionId(), frame.epoch(), frame.direction(), frame.offer().requestId());
        PendingOffer pending = pendingOffers.get(key);
        if (pending == null) {
            return;
        }
        if (pendingOffers.remove(key, pending)) {
            if (!"up".equals(frame.direction())
                    || !pending.offer.equals(frame.offer())
                    || frame.partBytes() <= 0L) {
                pending.fail(new DeviceException(
                        new Problem("PROTOCOL", "TransferReady echo mismatch or invalid partBytes", false, 0L, "local")));
                return;
            }
            pending.complete(frame.partBytes());
        }
    }

    /**
     * Completes a pending {@link TransferOffer} waiter if an {@code Error} frame arrived for its
     * request ID.
     *
     * @param key correlation key
     * @param problem sanitized wire problem
     * @return {@code true} if the error matched a pending transfer offer
     */
    public boolean onTransferError(Waiters.Key key, Problem problem) {
        PendingOffer pending = pendingOffers.get(key);
        if (pending != null && pendingOffers.remove(key, pending)) {
            pending.fail(new DeviceException(problem));
            return true;
        }
        return false;
    }

    /**
     * Records a known durable offered upper bound for a stream (used in tests and restart checks).
     *
     * @param streamId stream identifier
     * @param highestOffered durable highest offered sequence number
     */
    public void recordDurableOffered(String streamId, long highestOffered) {
        Objects.requireNonNull(streamId, "streamId");
        synchronized (stateLock) {
            long prev = highestOfferedByStream.getOrDefault(streamId, 0L);
            if (highestOffered > prev) {
                highestOfferedByStream.put(streamId, highestOffered);
            }
        }
    }

    /**
     * Pure DEV-R05 contiguous prefix oracle computing the highest consecutive sequence starting at
     * 1 from a set of committed positive positions.
     *
     * @param committedPositions committed positive sequence numbers
     * @return largest {@code k >= 0} such that {@code 1..k} are all present
     */
    public static long contiguousPrefix(java.util.Set<Long> committedPositions) {
        long prefix = 0L;
        while (committedPositions.contains(prefix + 1L)) {
            prefix++;
        }
        return prefix;
    }

    /** Clears activeResume only if it still references {@code expected}. */
    private void clearActiveResume(PendingResume expected) {
        synchronized (stateLock) {
            if (activeResume == expected) {
                activeResume = null;
            }
        }
        expected.cancelTimer();
    }

    /** Fails an unresolved Resume after 5 seconds. */
    private void onResumeTimeout(PendingResume pending) {
        clearActiveResume(pending);
        pending.fail(new DeviceException(
                new Problem("DEADLINE_EXCEEDED", "Resume snapshot timed out", false, 0L, "local")));
    }

    /** Fails an unresolved Receipt after 5 seconds with UNKNOWN and no resend. */
    private void onReceiptTimeout(PendingReceipt pending) {
        if (pendingReceipts.remove(pending.streamId, pending)) {
            pending.fail(new DeviceException(
                    new Problem("UNKNOWN", "Receipt acknowledgment timed out", false, 0L, "local")));
        }
    }

    /** Fails an unresolved TransferOffer upon deadline expiry. */
    private void onOfferTimeout(Waiters.Key key, PendingOffer pending) {
        if (pendingOffers.remove(key, pending)) {
            pending.fail(new DeviceException(
                    new Problem("UNKNOWN", "TransferOffer timed out", false, 0L, "local")));
        }
    }

    /** Converts reconcile failures into a sanitized DeviceException. */
    private static DeviceException toResyncException(Throwable ex) {
        Throwable cur = ex;
        while (cur instanceof java.util.concurrent.CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        if (cur instanceof DeviceException de) {
            return de;
        }
        return new DeviceException(new Problem("RESYNC_REQUIRED", "Receipt reconciliation failed", false, 0L, "local"));
    }

    /** Tracks one pending Resume -> Snapshot exchange. */
    private static final class PendingResume {
        final Lease lease;
        final String connectionId;
        final long epoch;
        final long revision;
        final List<Ack> requested;
        final CompletableFuture<Void> done = new CompletableFuture<>();
        volatile ScheduledFuture<?> timeout;

        /** Creates a pending resume tracker. */
        PendingResume(Lease lease, String connectionId, long epoch, long revision, List<Ack> requested) {
            this.lease = lease;
            this.connectionId = connectionId;
            this.epoch = epoch;
            this.revision = revision;
            this.requested = requested;
        }

        /** Fails the recovery future and cancels its timer. */
        void fail(DeviceException ex) {
            cancelTimer();
            done.completeExceptionally(ex);
        }

        /** Cancels the timeout timer if armed. */
        void cancelTimer() {
            ScheduledFuture<?> f = timeout;
            if (f != null) {
                f.cancel(false);
            }
        }
    }

    /** Tracks one pending Receipt -> Ack wait. */
    private static final class PendingReceipt {
        final String connectionId;
        final long epoch;
        final String streamId;
        final long seq;
        final CompletableFuture<Ack> done = new CompletableFuture<>();
        volatile long maxAdmissibleThrough;
        volatile ScheduledFuture<?> timeout;

        /** Creates a pending receipt wait. */
        PendingReceipt(String connectionId, long epoch, String streamId, long seq) {
            this.connectionId = connectionId;
            this.epoch = epoch;
            this.streamId = streamId;
            this.seq = seq;
        }

        /** Resolves with a verified Ack and cancels timeout. */
        void complete(Ack ack) {
            cancelTimer();
            done.complete(ack);
        }

        /** Fails with a sanitized DeviceException and cancels timeout. */
        void fail(DeviceException ex) {
            cancelTimer();
            done.completeExceptionally(ex);
        }

        /** Cancels timeout timer if present. */
        void cancelTimer() {
            ScheduledFuture<?> f = timeout;
            if (f != null) {
                f.cancel(false);
            }
        }
    }

    /** Tracks one pending TransferOffer -> TransferReady wait. */
    private static final class PendingOffer {
        final TransferOffer offer;
        final CompletableFuture<Long> done = new CompletableFuture<>();
        volatile ScheduledFuture<?> timeout;

        /** Creates a pending transfer offer wait. */
        PendingOffer(TransferOffer offer) {
            this.offer = offer;
        }

        /** Resolves with approved partBytes and cancels timeout. */
        void complete(long partBytes) {
            cancelTimer();
            done.complete(partBytes);
        }

        /** Fails with a sanitized DeviceException and cancels timeout. */
        void fail(DeviceException ex) {
            cancelTimer();
            done.completeExceptionally(ex);
        }

        /** Cancels timeout timer if present. */
        void cancelTimer() {
            ScheduledFuture<?> f = timeout;
            if (f != null) {
                f.cancel(false);
            }
        }
    }
}
