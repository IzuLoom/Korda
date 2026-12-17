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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-D08} and {@code DEV-W03}: 64-party barrier concurrent reserve and
 * consume yielding exactly 1 insert and 1 consume winner, {@code IDEMPOTENCY_CONFLICT} on changed
 * digest, idempotent completion vs conflict quarantine, post-consume crash yielding {@code UNKNOWN}
 * with zero automatic re-entry, revoked replay denial without body, and storage fault controls.
 */
final class DevD08Test {
    /**
     * Runs 64 simultaneous equal-key reserve + consume participants behind a barrier, verifying
     * exactly 1 durable insert and 1 winning consume, idempotent terminal completion, conflict
     * quarantine, revoked replay denial and crash-after-consume {@code UNKNOWN} fencing.
     *
     * @throws Exception if concurrent tasks fail unexpectedly
     */
    @Test
    void enforcesSingleConsumeWinnerAcross64ConcurrentParticipantsAndQuarantinesConflicts() throws Exception {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability cap = EchoCodecs.echoMethod(false, false).capability();
        Principal caller = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
        byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        String digest = IntentDigest.dispatchDigest("s1", ep, cap, input);
        CallOptions opts = new CallOptions("r9", "k9", clock.wallMs() + 20_000L, "t9", "g9");
        auth.registerGrant("g9", caller, ep, cap);
        Lease lease = auth.claim("tenant1", ep, "n1", "c7", 30_000L).toCompletableFuture().join();
        Decision decision = auth.decide(caller, cap, ep, opts, digest).toCompletableFuture().join();
        Dispatch dispatch = new Dispatch(caller, ep, cap, opts, digest, input, 0);

        int parties = 64;
        CyclicBarrier barrier = new CyclicBarrier(parties);
        AtomicInteger newReservations = new AtomicInteger();
        AtomicInteger consumeWinners = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(parties);
        List<Future<Reservation>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < parties; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    Reservation res = auth.reserve(lease, dispatch).toCompletableFuture().join();
                    if (res.state() == Reservation.State.NEW) {
                        newReservations.incrementAndGet();
                    }
                    if (auth.consume(res, lease, decision).toCompletableFuture().join()) {
                        consumeWinners.incrementAndGet();
                    }
                    return res;
                }));
            }
            Reservation sample = null;
            for (Future<Reservation> f : futures) {
                sample = f.get();
            }
            final Reservation settledSample = sample;
            assertEquals(1, auth.totalDispatchInserts());
            assertEquals(1, newReservations.get());
            assertEquals(1, consumeWinners.get());
            assertEquals(1, auth.totalConsumeWinners());
            assertEquals(1, auth.activeQuotaCount());

            // Changed byte under same key -> IDEMPOTENCY_CONFLICT
            byte[] mutated = "{\"text\":\"no\"}".getBytes(StandardCharsets.UTF_8);
            String mutDigest = IntentDigest.dispatchDigest("s1", ep, cap, mutated);
            Dispatch conflicting = new Dispatch(caller, ep, cap, opts, mutDigest, mutated, 0);
            CompletionException conflict = assertThrows(CompletionException.class,
                    () -> auth.reserve(lease, conflicting).toCompletableFuture().join());
            assertEquals("IDEMPOTENCY_CONFLICT", ((DeviceException) conflict.getCause()).problem().code());

            // Complete twice with equal bytes -> idempotent, releases quota once
            DispatchResult ok = new DispatchResult(
                    Optional.of("{\"echo\":\"ok\"}".getBytes(StandardCharsets.UTF_8)), Optional.empty());
            auth.complete(settledSample, ok).toCompletableFuture().join();
            auth.complete(settledSample, ok).toCompletableFuture().join();
            assertEquals(0, auth.activeQuotaCount());

            // Duplicate observe returns COMPLETE with stored result
            Reservation completed = auth.observe(dispatch).toCompletableFuture().join();
            assertEquals(Reservation.State.COMPLETE, completed.state());
            assertEquals(ok, completed.previous().orElseThrow());

            // Conflicting completion quarantines the identity
            DispatchResult bad = new DispatchResult(
                    Optional.of("{\"echo\":\"changed\"}".getBytes(StandardCharsets.UTF_8)), Optional.empty());
            CompletionException quarErr = assertThrows(CompletionException.class,
                    () -> auth.complete(settledSample, bad).toCompletableFuture().join());
            assertEquals("IDEMPOTENCY_CONFLICT", ((DeviceException) quarErr.getCause()).problem().code());
            assertTrue(auth.isDispatchQuarantined(settledSample.key()));

            // Revoked replay denies without leaking body
            auth.revoke(caller).toCompletableFuture().join();
            CompletionException revErr = assertThrows(CompletionException.class,
                    () -> auth.observe(dispatch).toCompletableFuture().join());
            assertEquals("ACCESS_DENIED", ((DeviceException) revErr.getCause()).problem().code());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Verifies post-consume crash leaves {@code UNKNOWN} with zero automatic re-entry and exercises
     * full storage, serialization rollback and ambiguous commit faults separately.
     */
    @Test
    void fencesUnresolvedCrashAsUnknownAndExercisesStorageFaults() {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability cap = EchoCodecs.echoMethod(false, false).capability();
        Principal caller = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
        byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        String digest = IntentDigest.dispatchDigest("s1", ep, cap, input);
        CallOptions opts = new CallOptions("r1", "k-crash", clock.wallMs() + 20_000L, "t1", "g1");
        auth.registerGrant("g1", caller, ep, cap);
        Lease lease = auth.claim("tenant1", ep, "n1", "c1", 30_000L).toCompletableFuture().join();
        Decision dec = auth.decide(caller, cap, ep, opts, digest).toCompletableFuture().join();
        Dispatch dispatch = new Dispatch(caller, ep, cap, opts, digest, input, 0);

        Reservation res = auth.reserve(lease, dispatch).toCompletableFuture().join();
        assertTrue(auth.consume(res, lease, dec).toCompletableFuture().join());
        auth.simulateCrashAfterConsume(res.key());

        CompletionException unk = assertThrows(CompletionException.class,
                () -> auth.reserve(lease, dispatch).toCompletableFuture().join());
        assertEquals("UNKNOWN", ((DeviceException) unk.getCause()).problem().code());
        assertFalse(auth.consume(res, lease, dec).toCompletableFuture().join());
        assertEquals(1, auth.totalConsumeWinners());

        // Fault 1: Full storage rejects before reservation with BUSY
        CallOptions opts2 = new CallOptions("r2", "k-full", clock.wallMs() + 20_000L, "t2", "g1");
        Dispatch d2 = new Dispatch(caller, ep, cap, opts2, digest, input, 0);
        auth.setStorageFaults(true, false, false);
        CompletionException fullErr = assertThrows(CompletionException.class,
                () -> auth.reserve(lease, d2).toCompletableFuture().join());
        assertEquals("BUSY", ((DeviceException) fullErr.getCause()).problem().code());
        assertEquals(1, auth.totalDispatchInserts());

        // Fault 2: Serialization rollback surfaces retryable BUSY without inserting row
        auth.setStorageFaults(false, true, false);
        CompletionException rbErr = assertThrows(CompletionException.class,
                () -> auth.reserve(lease, d2).toCompletableFuture().join());
        assertEquals("BUSY", ((DeviceException) rbErr.getCause()).problem().code());
        assertEquals(1, auth.totalDispatchInserts());

        // Fault 3: Ambiguous commit surfaces UNKNOWN yet readback via observe proves row exists
        auth.setStorageFaults(false, false, true);
        CompletionException ambErr = assertThrows(CompletionException.class,
                () -> auth.reserve(lease, d2).toCompletableFuture().join());
        assertEquals("UNKNOWN", ((DeviceException) ambErr.getCause()).problem().code());
        auth.setStorageFaults(false, false, false);
        Reservation readback = auth.observe(d2).toCompletableFuture().join();
        assertEquals(Reservation.State.IN_FLIGHT, readback.state());
    }
}
