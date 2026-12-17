package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.izuloom.korda.device.fixture.InMemoryAuthority;
import io.github.izuloom.korda.device.fixture.TestClock;
import io.github.izuloom.korda.device.internal.IntentDigest;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-R06}: {@link TransferOffer} and {@link TransferBroker} reserving
 * immutable metadata for UTF-8 {@code "abc"} with {@code partBytes == 4194304}, idempotent replay
 * under fresh requestId/grantRef, changed digest {@code IDEMPOTENCY_CONFLICT}, wrong direction
 * conflict, disabled broker {@code UNSUPPORTED} after access check, and expiry enforcement.
 */
final class ControlOfferTest {
    /**
     * Exercises all DEV-R06 positive and negative transfer negotiation assertions.
     */
    @Test
    void enforcesTransferMetadataReservationIdempotencyConflictAndExpiry() {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Principal caller = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
        Lease lease = auth.claim("tenant1", ep, "n1", "c7", 30_000L).toCompletableFuture().join();

        String abcDigest = IntentDigest.sha256Hex("abc".getBytes(StandardCharsets.UTF_8));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", abcDigest);
        long expiresMs = clock.wallMs() + 10_000L;

        TransferOffer offer1 = new TransferOffer(
                "tr01", "f1", TransferOffer.Direction.UPLOAD, 3L, abcDigest, expiresMs, "gt");
        long partBytes = auth.ready(caller, lease, offer1).toCompletableFuture().join();
        assertEquals(4_194_304L, partBytes);
        assertEquals(1, auth.transferReservationCount());

        // Reissue with fresh requestId and fresh grantRef for same immutable transfer -> same single reservation
        TransferOffer offer2 = new TransferOffer(
                "tr02", "f1", TransferOffer.Direction.UPLOAD, 3L, abcDigest, expiresMs, "gt2");
        assertEquals(4_194_304L, auth.ready(caller, lease, offer2).toCompletableFuture().join());
        assertEquals(1, auth.transferReservationCount());

        // Change one digest byte -> IDEMPOTENCY_CONFLICT
        String changedDigest = "ca7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        TransferOffer badDigest = new TransferOffer(
                "tr03", "f1", TransferOffer.Direction.UPLOAD, 3L, changedDigest, expiresMs, "gt3");
        CompletionException digErr = assertThrows(CompletionException.class,
                () -> auth.ready(caller, lease, badDigest).toCompletableFuture().join());
        assertEquals("IDEMPOTENCY_CONFLICT", ((DeviceException) digErr.getCause()).problem().code());

        // Wrong direction -> IDEMPOTENCY_CONFLICT
        TransferOffer wrongDir = new TransferOffer(
                "tr04", "f1", TransferOffer.Direction.DOWNLOAD, 3L, abcDigest, expiresMs, "gt4");
        CompletionException dirErr = assertThrows(CompletionException.class,
                () -> auth.ready(caller, lease, wrongDir).toCompletableFuture().join());
        assertEquals("IDEMPOTENCY_CONFLICT", ((DeviceException) dirErr.getCause()).problem().code());
        assertEquals(1, auth.transferReservationCount());

        // Disabled broker returns UNSUPPORTED for authorized caller, ACCESS_DENIED for unauthorized/expired
        InMemoryAuthority disabled = new InMemoryAuthority(clock);
        disabled.setTransferBrokerEnabled(false);
        Lease leaseD = disabled.claim("tenant1", ep, "n1", "cd", 30_000L).toCompletableFuture().join();
        CompletionException unsup = assertThrows(CompletionException.class,
                () -> disabled.ready(caller, leaseD, offer1).toCompletableFuture().join());
        assertEquals("UNSUPPORTED", ((DeviceException) unsup.getCause()).problem().code());

        // Advance clock to expiresMs -> ACCESS_DENIED (no admission)
        clock.setWallMs(expiresMs);
        TransferOffer freshAtExpiry = new TransferOffer(
                "tr05", "f2", TransferOffer.Direction.UPLOAD, 3L, abcDigest, expiresMs, "gt5");
        CompletionException expiredErr = assertThrows(CompletionException.class,
                () -> auth.ready(caller, lease, freshAtExpiry).toCompletableFuture().join());
        assertEquals("ACCESS_DENIED", ((DeviceException) expiredErr.getCause()).problem().code());
        assertEquals(1, auth.transferReservationCount());
    }
}
