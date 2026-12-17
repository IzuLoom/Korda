package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.EchoCodecs;
import io.github.izuloom.korda.device.fixture.InMemoryAuthority;
import io.github.izuloom.korda.device.fixture.TestClock;
import io.github.izuloom.korda.device.internal.IntentDigest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-D05} and {@code DEV-W05}: epoch 7 vs epoch 8 takeover barrier
 * races, stale renew/withdraw/consume/release rejection, exact lease expiry, authority outage and
 * {@link Long#MAX_VALUE} epoch counter exhaustion.
 */
final class DevD05Test {
    /**
     * Orders claim of epoch 8 ahead of barrier-held epoch 7 renew, withdraw, consume and release,
     * confirming lease 8 remains intact and zero epoch-7 mutations succeed. Then reverses the barrier
     * so consume commits before claim 8 and verifies that committed in-flight fact survives.
     *
     * @throws Exception if concurrent barrier tasks fail
     */
    @Test
    void fencesStaleEpoch7OperationsAgainstEpoch8Takeover() throws Exception {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability cap = EchoCodecs.echoMethod(false, false).capability();
        Principal owner = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
        CallOptions opts = new CallOptions("r9", "k9", clock.wallMs() + 20_000L, "t9", "g9");
        auth.registerGrant("g9", owner, ep, cap);
        auth.setEpochCounter("tenant1", ep, 6L);

        Lease lease7 = auth.claim("tenant1", ep, "n1", "c7", 30_000L).toCompletableFuture().join();
        assertEquals(7L, lease7.epoch());
        auth.publish(owner, lease7, new Manifest(ep, List.of(cap), 1L)).toCompletableFuture().join();
        Decision dec7 = auth.decide(owner, cap, ep, opts,
                IntentDigest.dispatchDigest("s1", ep, cap, "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8)))
                .toCompletableFuture().join();
        Dispatch d7 = new Dispatch(owner, ep, cap, opts,
                IntentDigest.dispatchDigest("s1", ep, cap, "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8)),
                "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8), 0);
        Reservation res7 = auth.reserve(lease7, d7).toCompletableFuture().join();

        CountDownLatch claim8Committed = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Future<Throwable> staleRenew = pool.submit(() -> {
                claim8Committed.await();
                return assertThrows(CompletionException.class,
                        () -> auth.renew("tenant1", lease7, 30_000L).toCompletableFuture().join()).getCause();
            });
            Future<Boolean> staleWithdraw = pool.submit(() -> {
                claim8Committed.await();
                return auth.withdraw("tenant1", lease7).toCompletableFuture().join();
            });
            Future<Boolean> staleConsume = pool.submit(() -> {
                claim8Committed.await();
                return auth.consume(res7, lease7, dec7).toCompletableFuture().join();
            });
            Future<Boolean> staleRelease = pool.submit(() -> {
                claim8Committed.await();
                return auth.releaseIfOwner("tenant1", lease7).toCompletableFuture().join();
            });

            // Commit epoch 8 first, then unblock all stale epoch-7 operations.
            Lease lease8 = auth.claim("tenant1", ep, "n2", "c8", 30_000L).toCompletableFuture().join();
            assertEquals(8L, lease8.epoch());
            auth.publish(owner, lease8, new Manifest(ep, List.of(cap), 1L)).toCompletableFuture().join();
            claim8Committed.countDown();

            assertEquals("STALE_ROUTE", ((DeviceException) staleRenew.get()).problem().code());
            assertFalse(staleWithdraw.get());
            assertFalse(staleConsume.get());
            assertFalse(staleRelease.get());
            assertEquals(Optional.of(lease8), auth.ownerOf("tenant1", ep).toCompletableFuture().join());
            assertEquals(0, auth.totalConsumeWinners());
        } finally {
            pool.shutdownNow();
        }

        // Reverse barrier: consume committed before takeover survives as an in-flight fact.
        TestClock clock2 = new TestClock();
        InMemoryAuthority auth2 = new InMemoryAuthority(clock2);
        Principal owner2 = new Principal("tenant1", "s1", clock2.wallMs() + 60_000L, 0L);
        CallOptions opts2 = new CallOptions("r10", "k10", clock2.wallMs() + 20_000L, "t10", "g10");
        auth2.registerGrant("g10", owner2, ep, cap);
        auth2.setEpochCounter("tenant1", ep, 6L);
        Lease l7 = auth2.claim("tenant1", ep, "n1", "c7", 30_000L).toCompletableFuture().join();
        byte[] payload = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        String dig = IntentDigest.dispatchDigest("s1", ep, cap, payload);
        Decision dec = auth2.decide(owner2, cap, ep, opts2, dig).toCompletableFuture().join();
        Dispatch d = new Dispatch(owner2, ep, cap, opts2, dig, payload, 0);
        Reservation r = auth2.reserve(l7, d).toCompletableFuture().join();
        assertTrue(auth2.consume(r, l7, dec).toCompletableFuture().join());
        Lease l8 = auth2.claim("tenant1", ep, "n2", "c8", 30_000L).toCompletableFuture().join();
        assertEquals(8L, l8.epoch());
        Reservation observed = auth2.observe(d).toCompletableFuture().join();
        assertEquals(Reservation.State.IN_FLIGHT, observed.state());
        assertEquals(7L, observed.epoch());
    }

    /**
     * Verifies exact lease expiry boundary, authority outage behavior (returning exceptional stage
     * from {@link ConnectionRegistry#ownerOf}) and {@link Long#MAX_VALUE} epoch counter exhaustion.
     */
    @Test
    void handlesExactLeaseExpiryAuthorityOutageAndMaxLongEpochExhaustion() {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");

        // Invalid TTLs rejected synchronously
        assertThrows(IllegalArgumentException.class, () -> auth.claim("tenant1", ep, "n1", "c1", 0L));
        assertThrows(IllegalArgumentException.class, () -> auth.claim("tenant1", ep, "n1", "c1", 30_001L));

        Lease lease = auth.claim("tenant1", ep, "n1", "c1", 30_000L).toCompletableFuture().join();
        assertEquals(Optional.of(lease), auth.ownerOf("tenant1", ep).toCompletableFuture().join());

        // Exact expiry makes lease invisible and non-renewable
        clock.advanceMs(30_000L);
        assertEquals(Optional.empty(), auth.ownerOf("tenant1", ep).toCompletableFuture().join());
        CompletionException renewErr = assertThrows(CompletionException.class,
                () -> auth.renew("tenant1", lease, 10_000L).toCompletableFuture().join());
        assertEquals("STALE_ROUTE", ((DeviceException) renewErr.getCause()).problem().code());

        // Authority outage surfaces exceptional stage instead of empty Optional
        auth.setAuthorityUnavailable(true);
        CompletionException outage = assertThrows(CompletionException.class,
                () -> auth.ownerOf("tenant1", ep).toCompletableFuture().join());
        assertEquals("BUSY", ((DeviceException) outage.getCause()).problem().code());
        auth.setAuthorityUnavailable(false);

        // Max signed long counter blocks new claim
        auth.setEpochCounter("tenant1", ep, Long.MAX_VALUE);
        CompletionException exhausted = assertThrows(CompletionException.class,
                () -> auth.claim("tenant1", ep, "n1", "c2", 10_000L).toCompletableFuture().join());
        assertEquals("INTERNAL", ((DeviceException) exhausted.getCause()).problem().code());
    }
}
