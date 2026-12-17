package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-D16}: {@link GatewayRelay.Forward},
 * {@link DeviceAuthorizer#issueDownstream}, {@link DeviceAuthorizer#decideCancellation},
 * 1000-run {@link DispatchJournal#rejectBeforeConsume} vs {@link DispatchJournal#consume} barrier
 * race, {@code accepted()} ordering before {@code result()}, pre-reservation failure parity and
 * post-acceptance {@code UNKNOWN} observation loss.
 */
final class DevD16Test {
    /**
     * Exercises all four {@link GatewayRelay.Forward} methods, downstream 32-hex worker attempt
     * issuance with attenuated deadline, worker-only issuance denial, negative mismatch rejections,
     * delayed acceptance ordering and post-accept link drop {@code UNKNOWN}.
     */
    @Test
    void verifiesRelayForwardLifecycleDownstreamIssuanceAndCallbackOrdering() {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        InMemoryAuthority.InMemoryGatewayRelay relay = new InMemoryAuthority.InMemoryGatewayRelay(auth);
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability echoProgCancel = EchoCodecs.echoMethod(true, true).capability();
        Principal caller = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
        byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        String digest = IntentDigest.dispatchDigest("s1", ep, echoProgCancel, input);
        CallOptions opts = new CallOptions("r9", "k9", clock.wallMs() + 10_000L, "t9", "g9");
        auth.registerGrant("g9", caller, ep, echoProgCancel);
        auth.setEpochCounter("tenant1", ep, 6L);
        Lease lease7 = auth.claim("tenant1", ep, "n1", "c7", 30_000L).toCompletableFuture().join();
        assertEquals(7L, lease7.epoch());

        // Forward with delayed acceptance: deliver result BEFORE acceptance, still observe accepted() first
        relay.setDelayAcceptCallback(true);
        Dispatch hop1 = new Dispatch(caller, ep, echoProgCancel, opts, digest, input, 1);
        GatewayRelay.Forward fwd = relay.forward(lease7, hop1);
        InMemoryAuthority.InMemoryGatewayRelay.RelayForwardHandle handle =
                (InMemoryAuthority.InMemoryGatewayRelay.RelayForwardHandle) fwd;

        String workerId = handle.workerRequestId();
        assertTrue(workerId.matches("[0-9a-f]{32}"));
        CallOptions downstream = auth.issueDownstream(
                hop1, lease7, handle.reservation(), handle.decision(), workerId).toCompletableFuture().join();
        assertEquals(workerId, downstream.requestId());
        assertEquals("k9", downstream.idempotencyKey());
        assertEquals("t9", downstream.traceId());
        assertNotEquals("g9", downstream.grantRef());
        assertTrue(downstream.deadlineMs() <= opts.deadlineMs());

        // Duplicate issuance for same reservation rejected
        CompletionException dupIssue = assertThrows(CompletionException.class, () -> auth.issueDownstream(
                hop1, lease7, handle.reservation(), handle.decision(), "0".repeat(31) + "b")
                .toCompletableFuture().join());
        assertEquals("ACCESS_DENIED", ((DeviceException) dupIssue.getCause()).problem().code());

        // Subscribe to progress and verify attempt-scoped stream ID rewrite + independent stream preserved
        List<Progress> progressSeen = new ArrayList<>();
        fwd.progress().subscribe(new Flow.Subscriber<>() {
            /** Requests unbounded progress items. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(10L);
            }

            /** Records received progress item. */
            @Override
            public void onNext(Progress item) {
                progressSeen.add(item);
            }

            /** Fails on unexpected error. */
            @Override
            public void onError(Throwable throwable) {
                throw new AssertionError(throwable);
            }

            /** Ignores normal completion. */
            @Override
            public void onComplete() {}
        });
        handle.deliverWorkerProgress(new Progress(workerId, 1L, "{\"p\":1}".getBytes(StandardCharsets.UTF_8)));
        handle.deliverWorkerProgress(new Progress("batch9", 2L, "{\"p\":2}".getBytes(StandardCharsets.UTF_8)));
        assertEquals(2, progressSeen.size());
        assertEquals("r9", progressSeen.get(0).streamId());
        assertEquals("batch9", progressSeen.get(1).streamId());

        // Independent cancellation shares one stage
        CancelAck c1 = fwd.cancel("stop_req").toCompletableFuture().join();
        CancelAck c2 = fwd.cancel("stop_req").toCompletableFuture().join();
        assertEquals("r9", c1.requestId());
        assertEquals(c1, c2);
        assertEquals(1, handle.cancelAttemptCount());

        // Verify event ordering: accepted() settles strictly before result() even when result arrives early
        List<String> order = new ArrayList<>();
        fwd.accepted().thenRun(() -> order.add("ACCEPTED"));
        fwd.result().thenAccept(r -> order.add("RESULT"));
        DispatchResult terminal = new DispatchResult(
                Optional.of("{\"echo\":\"ok\"}".getBytes(StandardCharsets.UTF_8)), Optional.empty());
        handle.completeResult(terminal);
        assertTrue(order.isEmpty());
        handle.markAccepted();
        assertEquals(List.of("ACCEPTED", "RESULT"), order);
        assertEquals(terminal, fwd.result().toCompletableFuture().join());

        // Worker-only authorizer fails issueDownstream with ACCESS_DENIED
        InMemoryAuthority workerOnly = new InMemoryAuthority(clock);
        workerOnly.setWorkerOnlyAuthorizer(true);
        CompletionException woErr = assertThrows(CompletionException.class, () -> workerOnly.issueDownstream(
                hop1, lease7, handle.reservation(), handle.decision(), "1".repeat(32))
                .toCompletableFuture().join());
        assertEquals("ACCESS_DENIED", ((DeviceException) woErr.getCause()).problem().code());

        // Pre-reservation refusal fails BOTH accepted() and result() with the same code
        Dispatch badHop = new Dispatch(caller, ep, echoProgCancel,
                new CallOptions("r-bad", "k-bad", clock.wallMs() + 10_000L, "t-bad", "g9"), digest, input, 0);
        GatewayRelay.Forward rejected = relay.forward(lease7, badHop);
        String accCode = ((DeviceException) assertThrows(CompletionException.class,
                () -> rejected.accepted().toCompletableFuture().join()).getCause()).problem().code();
        String resCode = ((DeviceException) assertThrows(CompletionException.class,
                () -> rejected.result().toCompletableFuture().join()).getCause()).problem().code();
        assertEquals("STALE_ROUTE", accCode);
        assertEquals(accCode, resCode);

        // Post-accept link drop surfaces UNKNOWN on result()
        relay.setDelayAcceptCallback(false);
        relay.setLinkDropAfterAccept(true);
        CallOptions dropOpts = new CallOptions("r-drop", "k-drop", clock.wallMs() + 10_000L, "t-drop", "g9");
        Dispatch dropHop = new Dispatch(caller, ep, echoProgCancel, dropOpts, digest, input, 1);
        GatewayRelay.Forward dropped = relay.forward(lease7, dropHop);
        dropped.accepted().toCompletableFuture().join();
        CompletionException dropErr = assertThrows(CompletionException.class,
                () -> dropped.result().toCompletableFuture().join());
        assertEquals("UNKNOWN", ((DeviceException) dropErr.getCause()).problem().code());
    }

    /**
     * Races {@link DispatchJournal#rejectBeforeConsume} against {@link DispatchJournal#consume}
     * behind a barrier across 1000 fresh reservations, asserting mutual exclusion, single quota
     * release, and exact-denial-only idempotent replay.
     *
     * @throws Exception if concurrent barrier tasks fail unexpectedly
     */
    @Test
    void racesRejectBeforeConsumeAgainstConsume1000TimesWithExactMutualExclusion() throws Exception {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability cap = EchoCodecs.echoMethod(false, false).capability();
        Principal caller = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
        byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        String digest = IntentDigest.dispatchDigest("s1", ep, cap, input);
        auth.registerGrant("g-race", caller, ep, cap);
        Lease lease = auth.claim("tenant1", ep, "n1", "c-race", 30_000L).toCompletableFuture().join();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 1_000; i++) {
                CallOptions opts = new CallOptions("r-" + i, "k-" + i, clock.wallMs() + 20_000L, "t-" + i, "g-race");
                Decision dec = auth.decide(caller, cap, ep, opts, digest).toCompletableFuture().join();
                Dispatch dispatch = new Dispatch(caller, ep, cap, opts, digest, input, 0);
                Reservation res = auth.reserve(lease, dispatch).toCompletableFuture().join();
                Problem denial = new Problem("ACCESS_DENIED", "Denied pre-consume", false, 0L, opts.traceId());
                Problem differentDenial = new Problem("UNSUPPORTED", "Different", false, 0L, opts.traceId());

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Boolean> consumeFut = pool.submit(() -> {
                    barrier.await();
                    return auth.consume(res, lease, dec).toCompletableFuture().join();
                });
                Future<Boolean> rejectFut = pool.submit(() -> {
                    barrier.await();
                    return auth.rejectBeforeConsume(res, lease, denial).toCompletableFuture().join();
                });
                boolean consumed = consumeFut.get();
                boolean rejected = rejectFut.get();
                assertTrue(consumed ^ rejected, "Exactly one of consume or rejectBeforeConsume must win");
                if (consumed) {
                    assertFalse(auth.rejectBeforeConsume(res, lease, denial).toCompletableFuture().join());
                    auth.complete(res, new DispatchResult(
                            Optional.of("{\"echo\":\"ok\"}".getBytes(StandardCharsets.UTF_8)), Optional.empty()))
                            .toCompletableFuture().join();
                } else {
                    // Exact winning denial replays true; a different denial returns false
                    assertTrue(auth.rejectBeforeConsume(res, lease, denial).toCompletableFuture().join());
                    assertFalse(auth.rejectBeforeConsume(res, lease, differentDenial).toCompletableFuture().join());
                    assertFalse(auth.consume(res, lease, dec).toCompletableFuture().join());
                }
                assertEquals(0, auth.activeQuotaCount());
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
