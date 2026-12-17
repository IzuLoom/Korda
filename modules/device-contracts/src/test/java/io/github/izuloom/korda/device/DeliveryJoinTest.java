package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.EchoCodecs;
import io.github.izuloom.korda.device.fixture.InMemoryAuthority;
import io.github.izuloom.korda.device.fixture.TestClock;
import io.github.izuloom.korda.device.internal.IntentDigest;
import io.github.izuloom.korda.device.internal.ReservationRules;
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
 * Contract tests for {@code DEV-R03}: non-creating {@link DispatchJournal#observe} and
 * {@link DispatchJournal#joinDelivery} before reserve, 16-party worker join and consume race
 * yielding 1 dispatch row, 1 permit charge and 1 winner, observer polling schedule at virtual times
 * {@code 0, 100, 300, 700 ms}, and mismatched worker request/epoch/grant refusal.
 */
final class DeliveryJoinTest {
    /**
     * Executes the complete DEV-R03 non-creating read, 16-party join/consume race, virtual-time
     * observation schedule and mismatched delivery refusal checks.
     *
     * @throws Exception if concurrent barrier tasks fail
     */
    @Test
    void preventsNonCreatingAllocationAndEnforcesSingleWinnerAcross16Joins() throws Exception {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability cap = EchoCodecs.echoMethod(false, false).capability();
        Principal caller = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
        byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        String digest = IntentDigest.dispatchDigest("s1", ep, cap, input);
        CallOptions origOpts = new CallOptions("r9", "k9", clock.wallMs() + 10_000L, "t9", "g9");
        auth.registerGrant("g9", caller, ep, cap);
        Lease lease = auth.claim("tenant1", ep, "n1", "c7", 30_000L).toCompletableFuture().join();
        Dispatch origDispatch = new Dispatch(caller, ep, cap, origOpts, digest, input, 0);

        // observe and joinDelivery before reserve must fail without creating any row or quota charge
        assertThrows(CompletionException.class, () -> auth.observe(origDispatch).toCompletableFuture().join());
        assertThrows(CompletionException.class, () -> auth.joinDelivery(lease, origDispatch).toCompletableFuture().join());
        assertEquals(0, auth.totalDispatchInserts());
        assertEquals(0, auth.activeQuotaCount());

        // Reserve once and freeze one downstream worker delivery
        Decision dec = auth.decide(caller, cap, ep, origOpts, digest).toCompletableFuture().join();
        Reservation res = auth.reserve(lease, origDispatch).toCompletableFuture().join();
        assertEquals(Reservation.State.NEW, res.state());
        String workerReqId = "0000000000000000000000000000000a";
        CallOptions workerOpts = auth.issueDownstream(origDispatch, lease, res, dec, workerReqId)
                .toCompletableFuture().join();
        Dispatch downstream = new Dispatch(caller, ep, cap, workerOpts, digest, input, 1);

        // Race 16 eligible joinDelivery + consume calls -> 1 row, 1 permit, 1 consume winner
        int parties = 16;
        CyclicBarrier barrier = new CyclicBarrier(parties);
        AtomicInteger winners = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(parties);
        List<Future<Void>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < parties; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    Reservation joined = auth.joinDelivery(lease, downstream).toCompletableFuture().join();
                    if (joined.state() == Reservation.State.NEW
                            && auth.consume(joined, lease, dec).toCompletableFuture().join()) {
                        winners.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, auth.totalDispatchInserts());
        assertEquals(1, auth.activeQuotaCount());
        assertEquals(1, winners.get());
        assertEquals(1, auth.totalConsumeWinners());

        // Virtual-time duplicate observer polling at 0, 100, 300, 700 ms (commit at 301 ms)
        assertEquals(0L, ReservationRules.observeDelayMs(0));
        assertEquals(100L, ReservationRules.observeDelayMs(1));
        assertEquals(200L, ReservationRules.observeDelayMs(2));
        assertEquals(400L, ReservationRules.observeDelayMs(3));
        assertEquals(800L, ReservationRules.observeDelayMs(4));
        assertEquals(1_000L, ReservationRules.observeDelayMs(5));

        List<Reservation.State> observedStates = new ArrayList<>();
        long[] pollTimes = {0L, 100L, 300L, 700L};
        long lastT = 0L;
        DispatchResult terminal = new DispatchResult(
                Optional.of("{\"echo\":\"ok\"}".getBytes(StandardCharsets.UTF_8)), Optional.empty());
        for (long t : pollTimes) {
            if (lastT < 301L && t >= 301L) {
                clock.advanceMs(301L - lastT);
                auth.complete(res, terminal).toCompletableFuture().join();
                lastT = 301L;
            }
            clock.advanceMs(t - lastT);
            lastT = t;
            observedStates.add(auth.observe(origDispatch).toCompletableFuture().join().state());
        }
        assertEquals(
                List.of(Reservation.State.IN_FLIGHT, Reservation.State.IN_FLIGHT,
                        Reservation.State.IN_FLIGHT, Reservation.State.COMPLETE),
                observedStates);
        assertEquals(0, auth.activeQuotaCount());

        // Mismatched workerRequestId, owner epoch and grant each fail with zero creates or side effects
        Dispatch wrongReq = new Dispatch(caller, ep, cap,
                new CallOptions("wrong-req", "k9", workerOpts.deadlineMs(), "t9", workerOpts.grantRef()),
                digest, input, 1);
        Dispatch wrongGrant = new Dispatch(caller, ep, cap,
                new CallOptions(workerReqId, "k9", workerOpts.deadlineMs(), "t9", "wrong-grant"),
                digest, input, 1);
        Lease wrongEpoch = new Lease(ep, "n1", "c7", lease.epoch() + 1L, lease.expiresMs());
        assertThrows(CompletionException.class, () -> auth.joinDelivery(lease, wrongReq).toCompletableFuture().join());
        assertThrows(CompletionException.class, () -> auth.joinDelivery(lease, wrongGrant).toCompletableFuture().join());
        assertThrows(CompletionException.class, () -> auth.joinDelivery(wrongEpoch, downstream).toCompletableFuture().join());
        assertEquals(1, auth.totalDispatchInserts());
        assertTrue(auth.activeQuotaCount() == 0);
    }
}
