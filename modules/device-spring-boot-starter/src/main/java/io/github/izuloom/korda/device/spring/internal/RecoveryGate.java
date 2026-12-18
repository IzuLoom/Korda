package io.github.izuloom.korda.device.spring.internal;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.TransferBroker;
import io.github.izuloom.korda.device.TransferOffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * Server-side DEV-R04/R05/R06 recovery, durable receipt inbox and optional transfer negotiation
 * coordinator for {@code device-spring-boot-starter}.
 *
 * <p>Validates that the presenting authenticated session matches the current authoritative lease
 * before invoking {@link io.github.izuloom.korda.device.ReceiptInbox} or the optional
 * {@link TransferBroker}. When {@link TransferBroker} is absent, returns {@code UNSUPPORTED}
 * only after checking caller validity and lease liveness.
 */
public final class RecoveryGate {

    private final GatewayBindings bindings;

    /**
     * Creates a server-side recovery and transfer gate backed by {@code bindings}.
     *
     * @param bindings validated immutable gateway bindings
     */
    public RecoveryGate(GatewayBindings bindings) {
        this.bindings = Objects.requireNonNull(bindings, "bindings");
    }

    /**
     * Processes an inbound {@code Resume} frame by validating session lease ownership, invoking
     * {@link io.github.izuloom.korda.device.ReceiptInbox#positions}, and building a canonical
     * {@code Snapshot} frame respecting {@code negotiatedMaxBytes}.
     *
     * @param sender authenticated session principal
     * @param sessionLease active lease for the presenting session
     * @param manifestRevision registered manifest revision for this session
     * @param frame decoded resume frame
     * @param negotiatedMaxBytes negotiated envelope size ceiling
     * @return stage resolving to the encoded {@code Snapshot} bytes
     */
    public CompletionStage<byte[]> handleResume(
            Principal sender,
            Lease sessionLease,
            long manifestRevision,
            EnvelopeCodec.ResumeFrame frame,
            int negotiatedMaxBytes) {
        if (!matchesLiveLease(sender, sessionLease, frame.connectionId(), frame.epoch())
                || frame.revision() != manifestRevision) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("ACCESS_DENIED", "Resume failed lease or revision check", false, 0L, "local")));
        }
        return bindings.registry().ownerOf(sender.tenant(), sessionLease.instance())
                .thenCompose(ownerOpt -> {
                    if (ownerOpt.isEmpty() || !sameOwner(ownerOpt.get(), sessionLease)) {
                        return CompletableFuture.failedFuture(new DeviceException(
                                new Problem("STALE_ROUTE", "Session no longer owns lease", true, 1_000L, "local")));
                    }
                    return bindings.inbox().positions(sender, sessionLease, frame.streams())
                            .thenApply(positions -> buildSnapshotBytes(
                                    sessionLease, manifestRevision, frame.streams(), positions, negotiatedMaxBytes));
                });
    }

    /**
     * Processes an inbound {@code Receipt} frame by verifying authoritative lease ownership and
     * committing through {@link io.github.izuloom.korda.device.ReceiptInbox#accept} before
     * returning encoded {@code Ack} bytes.
     *
     * @param sender authenticated session principal
     * @param sessionLease active lease for the presenting session
     * @param frame decoded receipt frame
     * @return stage resolving to encoded {@code Ack} bytes
     */
    public CompletionStage<byte[]> handleReceipt(
            Principal sender, Lease sessionLease, EnvelopeCodec.ReceiptFrame frame) {
        if (!matchesLiveLease(sender, sessionLease, frame.connectionId(), frame.epoch())) {
            return CompletableFuture.failedFuture(new DeviceException(
                    new Problem("ACCESS_DENIED", "Receipt failed lease or principal check", false, 0L, "local")));
        }
        Receipt receipt = frame.receipt();
        return bindings.registry().ownerOf(sender.tenant(), sessionLease.instance())
                .thenCompose(ownerOpt -> {
                    if (ownerOpt.isEmpty() || !sameOwner(ownerOpt.get(), sessionLease)) {
                        return CompletableFuture.failedFuture(new DeviceException(
                                new Problem("STALE_ROUTE", "Session no longer owns lease", true, 1_000L, "local")));
                    }
                    return bindings.inbox().accept(sender, sessionLease, receipt)
                            .thenApply(ack -> EnvelopeCodec.encodeAck(new EnvelopeCodec.AckFrame(
                                    EnvelopeCodec.WIRE_VERSION,
                                    sessionLease.connectionId(),
                                    sessionLease.epoch(),
                                    ack)));
                });
    }

    /**
     * Processes a connector-initiated {@code TransferOffer} control frame (direction {@code up}),
     * checking session lease, expiry and optional {@link TransferBroker}, and returning either
     * encoded {@code TransferReady} or {@code Error} bytes.
     *
     * @param sender authenticated session principal
     * @param sessionLease active lease for the presenting session
     * @param frame decoded transfer offer frame
     * @return stage resolving to encoded {@code TransferReady} or {@code Error} bytes
     */
    public CompletionStage<byte[]> handleTransferOffer(
            Principal sender, Lease sessionLease, EnvelopeCodec.TransferOfferFrame frame) {
        TransferOffer offer = frame.offer();
        if (!"up".equals(frame.direction())) {
            return CompletableFuture.completedFuture(encodeTransferError(
                    sessionLease, offer.requestId(),
                    new Problem("PROTOCOL", "TransferOffer direction must be up", false, 0L, "local")));
        }
        if (!matchesLiveLease(sender, sessionLease, frame.connectionId(), frame.epoch())) {
            return CompletableFuture.completedFuture(encodeTransferError(
                    sessionLease, offer.requestId(),
                    new Problem("ACCESS_DENIED", "TransferOffer failed session validation", false, 0L, "local")));
        }
        long now = bindings.clock().millis();
        if (offer.expiresMs() <= now) {
            return CompletableFuture.completedFuture(encodeTransferError(
                    sessionLease, offer.requestId(),
                    new Problem("DEADLINE_EXCEEDED", "TransferOffer already expired", false, 0L, "local")));
        }
        return bindings.registry().ownerOf(sender.tenant(), sessionLease.instance())
                .thenCompose(ownerOpt -> {
                    if (ownerOpt.isEmpty() || !sameOwner(ownerOpt.get(), sessionLease)) {
                        return CompletableFuture.completedFuture(encodeTransferError(
                                sessionLease, offer.requestId(),
                                new Problem("STALE_ROUTE", "Session no longer owns lease", true, 1_000L, "local")));
                    }
                    Optional<TransferBroker> brokerOpt = bindings.transferBroker();
                    if (brokerOpt.isEmpty()) {
                        return CompletableFuture.completedFuture(encodeTransferError(
                                sessionLease, offer.requestId(),
                                new Problem("UNSUPPORTED", "Transfer negotiation is disabled", false, 0L, "local")));
                    }
                    return brokerOpt.get().ready(sender, sessionLease, offer).handle((partBytes, err) -> {
                        if (err != null) {
                            Throwable cause = unwrap(err);
                            Problem problem = cause instanceof DeviceException de
                                    ? de.problem()
                                    : new Problem("INTERNAL", "Transfer broker failed", false, 0L, "local");
                            return encodeTransferError(sessionLease, offer.requestId(), problem);
                        }
                        if (partBytes == null || partBytes <= 0L) {
                            return encodeTransferError(
                                    sessionLease, offer.requestId(),
                                    new Problem("INTERNAL", "Invalid transfer partBytes", false, 0L, "local"));
                        }
                        return EnvelopeCodec.encodeTransferReady(new EnvelopeCodec.TransferReadyFrame(
                                EnvelopeCodec.WIRE_VERSION,
                                sessionLease.connectionId(),
                                sessionLease.epoch(),
                                "up",
                                offer,
                                partBytes));
                    });
                });
    }

    /** Encodes Snapshot bytes, falling back to refreshRequired=true with empty streams if oversized. */
    private static byte[] buildSnapshotBytes(
            Lease lease,
            long revision,
            List<Ack> requested,
            List<Ack> observed,
            int negotiatedMaxBytes) {
        if (observed == null || observed.size() != requested.size()) {
            return EnvelopeCodec.encodeSnapshot(new EnvelopeCodec.SnapshotFrame(
                    EnvelopeCodec.WIRE_VERSION, lease.connectionId(), lease.epoch(), revision, List.of(), true));
        }
        List<Ack> sorted = new ArrayList<>(observed);
        sorted.sort(Comparator.comparing(Ack::streamId));
        for (int i = 0; i < sorted.size(); i++) {
            if (!sorted.get(i).streamId().equals(requested.get(i).streamId())) {
                return EnvelopeCodec.encodeSnapshot(new EnvelopeCodec.SnapshotFrame(
                        EnvelopeCodec.WIRE_VERSION, lease.connectionId(), lease.epoch(), revision, List.of(), true));
            }
        }
        byte[] full = EnvelopeCodec.encodeSnapshot(new EnvelopeCodec.SnapshotFrame(
                EnvelopeCodec.WIRE_VERSION, lease.connectionId(), lease.epoch(), revision, sorted, false));
        if (full.length > negotiatedMaxBytes) {
            return EnvelopeCodec.encodeSnapshot(new EnvelopeCodec.SnapshotFrame(
                    EnvelopeCodec.WIRE_VERSION, lease.connectionId(), lease.epoch(), revision, List.of(), true));
        }
        return full;
    }

    /** Encodes a correlated Error frame for a rejected TransferOffer. */
    private static byte[] encodeTransferError(Lease lease, String requestId, Problem problem) {
        return EnvelopeCodec.encodeError(new EnvelopeCodec.ErrorFrame(
                EnvelopeCodec.WIRE_VERSION,
                lease.connectionId(),
                lease.epoch(),
                "up",
                requestId,
                problem));
    }

    /** Checks that the principal and session lease are live and match frame metadata. */
    private boolean matchesLiveLease(Principal sender, Lease lease, String connId, long epoch) {
        long now = bindings.clock().millis();
        return sender != null
                && lease != null
                && sender.validUntilMs() > now
                && lease.expiresMs() > now
                && lease.connectionId().equals(connId)
                && lease.epoch() == epoch;
    }

    /** Verifies exact lease tuple match against the authoritative registry owner. */
    private boolean sameOwner(Lease authoritative, Lease observed) {
        long now = bindings.clock().millis();
        return authoritative.expiresMs() > now
                && authoritative.epoch() == observed.epoch()
                && authoritative.node().equals(observed.node())
                && authoritative.connectionId().equals(observed.connectionId());
    }

    /** Unwraps nested CompletionException wrappers. */
    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }
}
